package com.example.raglab.application;

import com.example.raglab.domain.DocumentChunk;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** 在文档入库或更新时生成与具体用户问题无关的文档级检索摘要。 */
@Service
public class DocumentSummaryGenerator {
    private static final Logger logger = LoggerFactory.getLogger(DocumentSummaryGenerator.class);
    private static final int DEFAULT_INPUT_WINDOW_CHARACTERS = 10_000;
    private static final int DEFAULT_OUTPUT_TOKENS = 1_200;
    private static final int DEFAULT_OUTPUT_CHARACTERS = 5_000;
    private static final int DEFAULT_REFERENCE_CHARACTERS = 500;

    private final ModelSelectionResolver models;
    private final ChatCompletionClient completion;
    private final int inputWindowCharacters;
    private final int outputTokens;
    private final int outputCharacters;
    private final int referenceCharacters;

    public DocumentSummaryGenerator(ModelSelectionResolver models, ChatCompletionClient completion) {
        this(models, completion, DEFAULT_INPUT_WINDOW_CHARACTERS, DEFAULT_OUTPUT_TOKENS,
                DEFAULT_OUTPUT_CHARACTERS, DEFAULT_REFERENCE_CHARACTERS);
    }

    @Autowired
    public DocumentSummaryGenerator(ModelSelectionResolver models, ChatCompletionClient completion,
            @Value("${rag.document-summary.input-window-characters:10000}") int inputWindowCharacters,
            @Value("${rag.document-summary.output-tokens:1200}") int outputTokens,
            @Value("${rag.document-summary.max-output-characters:5000}") int outputCharacters,
            @Value("${rag.document-summary.reference-characters:500}") int referenceCharacters) {
        this.models = models;
        this.completion = completion;
        this.inputWindowCharacters = Math.max(1_000, inputWindowCharacters);
        this.outputTokens = Math.max(128, outputTokens);
        this.outputCharacters = Math.max(500, outputCharacters);
        this.referenceCharacters = Math.max(100, referenceCharacters);
    }

    /** 兼容仅需要摘要文本的调用方。 */
    public String summarize(DocumentProcessingResult document) {
        return generate(document).summary();
    }

    /** Metadata 与摘要独立生成；此重载保留原有调用方式，不把 Metadata 拼进摘要。 */
    public String summarize(DocumentProcessingResult document, DocumentMetadata ignoredMetadata) {
        return generate(document).summary();
    }

    /** 生成带有明确覆盖状态的全文摘要。 */
    public SummaryGenerationResult generate(DocumentProcessingResult document) {
        long taskStartedNanos = System.nanoTime();
        long windowsStartedNanos = System.nanoTime();
        List<SummaryWindow> windows = windows(document);
        long windowPreparationMs = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - windowsStartedNanos);
        logger.info("Document summary windows prepared: analysisId={}, task=SUMMARY, windowCount={}, "
                        + "sourceCharacters={}, windowPreparationMs={}", MDC.get("analysisId"), windows.size(),
                document.characterCount(), windowPreparationMs);
        if (windows.isEmpty()) throw new IllegalArgumentException("Document has no searchable content");
        long modelResolutionStarted = System.nanoTime();
        Optional<ResolvedModel> selected;
        try {
            selected = resolveModel(document.fileName(), windows.size());
        } catch (RuntimeException exception) {
            logger.warn("Document summary model resolution failed: analysisId={}, task=SUMMARY, "
                            + "failureStage=MODEL_RESOLUTION, reasonCode={}", MDC.get("analysisId"),
                    exception.getClass().getSimpleName());
            return fallback(windows, 0, "Summary model resolution failed");
        }
        if (selected.isEmpty()) {
            logger.info("Document summary model is not configured; using explicitly marked source fallback: "
                            + "analysisId={}, task=SUMMARY, windowCount={}", MDC.get("analysisId"), windows.size());
            return fallback(windows, windows.size(), "No document summary model is configured");
        }

        ResolvedModel model = selected.get();
        logger.info("Document summary model resolution completed: analysisId={}, task=SUMMARY, selectedPurpose={}, "
                        + "provider={}, modelId={}, resolutionMs={}",
                MDC.get("analysisId"), model.usageType(), model.provider(), model.modelId(),
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - modelResolutionStarted));
        int successfulWindows = 0;
        int modelCallCount = 0;
        boolean truncatedOutput = false;
        List<String> intermediateSummaries = new ArrayList<>();
        for (int index = 0; index < windows.size(); index++) {
            SummaryWindow window = windows.get(index);
            try {
                modelCallCount++;
                ChatCompletionClient.SummaryText generated = summarizeWindow(model, window.text(),
                        targetCharacters(window.text().length(), windows.size()), false,
                        document.fileName(), index, windows.size());
                String summary = clean(generated.text());
                if (summary.isBlank()) throw new ChatCompletionException("Document summary returned blank text");
                truncatedOutput |= generated.truncated();
                intermediateSummaries.add(sectionLabel(index, window) + summary);
                successfulWindows++;
            } catch (RuntimeException exception) {
                logger.warn("Document summary window failed: analysisId={}, task=SUMMARY, windowIndex={}, windowCount={}, "
                                + "sectionCount={}, reasonCode={}", MDC.get("analysisId"), index,
                        windows.size(), window.sections().size(), exception.getClass().getSimpleName());
            }
        }
        if (intermediateSummaries.isEmpty()) return fallback(windows, successfulWindows,
                "All document summary windows failed");

        String summary;
        boolean synthesisSucceeded = true;
        try {
            String synthesisInput = String.join("\n\n", intermediateSummaries);
            if (windows.size() == 1) {
                summary = intermediateSummaries.get(0).substring(sectionLabel(0, windows.get(0)).length());
            } else {
                modelCallCount++;
                ChatCompletionClient.SummaryText generated = summarizeWindow(model, synthesisInput,
                        targetCharacters(document.characterCount(), windows.size()), true,
                        document.fileName(), -1, windows.size());
                summary = generated.text();
                truncatedOutput |= generated.truncated();
            }
        } catch (RuntimeException exception) {
            synthesisSucceeded = false;
            logger.warn("Document summary synthesis failed: analysisId={}, task=SUMMARY, successfulWindowCount={}, "
                            + "windowCount={}, reasonCode={}", MDC.get("analysisId"), successfulWindows,
                    windows.size(), exception.getClass().getSimpleName());
            summary = String.join("\n", intermediateSummaries);
        }
        summary = clean(summary);
        boolean complete = successfulWindows == windows.size() && synthesisSucceeded && !truncatedOutput;
        String status = complete ? "GENERATED" : "PARTIAL";
        String coverage = complete ? "FULL" : "PARTIAL";
        String boundedSummary = sentenceBounded(summary, outputCharacters);
        boolean truncated = boundedSummary.length() < summary.length();
        if (truncated) {
            summary = boundedSummary;
            status = "PARTIAL";
            coverage = "PARTIAL";
        }
        logger.info("Document summary task completed: analysisId={}, task=SUMMARY, status={}, coverage={}, "
                        + "processedWindows={}, totalWindows={}, modelCallCount={}, summaryCharacters={}, "
                        + "truncated={}, taskMs={}", MDC.get("analysisId"), status, coverage,
                successfulWindows, windows.size(), modelCallCount, summary.length(), truncated,
                java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - taskStartedNanos));
        return new SummaryGenerationResult(summary, status, coverage, successfulWindows, windows.size());
    }

    private Optional<ResolvedModel> resolveModel(String fileName, int windowCount) {
        List<ModelPurpose> purposes = List.of(ModelPurpose.DOCUMENT_SUMMARY,
                ModelPurpose.ANSWER, ModelPurpose.CHAT);
        for (int index = 0; index < purposes.size(); index++) {
            ModelPurpose purpose = purposes.get(index);
            Optional<ResolvedModel> resolved = models.resolve(purpose);
            if (resolved.isPresent()) {
                ResolvedModel model = resolved.get();
                logger.info("Document summary model selected: analysisId={}, task=SUMMARY, windowCount={}, "
                                + "requestedPurpose={}, selectedPurpose={}, fallbackUsed={}, provider={}, modelId={}",
                        MDC.get("analysisId"), windowCount, ModelPurpose.DOCUMENT_SUMMARY, model.usageType(), index > 0,
                        model.provider(), model.modelId());
                return resolved;
            }
            logger.info("Document summary model purpose unavailable: analysisId={}, task=SUMMARY, purpose={}, "
                            + "fallbackAvailable={}", MDC.get("analysisId"), purpose, index + 1 < purposes.size());
        }
        logger.warn("No enabled model assignment resolved for document summary: analysisId={}, task=SUMMARY, "
                + "checkedPurposes={}", MDC.get("analysisId"), purposes);
        return Optional.empty();
    }

    /** 每个摘要窗口只请求一次；失败后由上层记录并使用标记过的降级结果。 */
    private ChatCompletionClient.SummaryText summarizeWindow(ResolvedModel model, String text, int targetCharacters,
            boolean synthesis, String fileName, int windowIndex, int windowCount) {
        try {
            ChatCompletionClient.SummaryText summary = completion.summarizeDocumentWithStatus(
                    model, text, outputTokens, targetCharacters, synthesis);
            if (summary == null || clean(summary.text()).isBlank())
                throw new ChatCompletionException("Document summary model returned blank text");
            return summary;
        } catch (RuntimeException exception) {
            logger.warn("Document summary window request failed without retry: analysisId={}, task=SUMMARY, "
                            + "windowIndex={}, windowCount={}, synthesis={}, reasonCode={}",
                    MDC.get("analysisId"), windowIndex, windowCount, synthesis,
                    exception.getClass().getSimpleName());
            throw exception;
        }
    }

    private int targetCharacters(int sourceCharacters, int windowCount) {
        int adaptive = Math.max(referenceCharacters, referenceCharacters + Math.max(0, windowCount - 1) * 120);
        if (sourceCharacters < referenceCharacters)
            adaptive = Math.max(80, (int) Math.ceil(sourceCharacters * 0.75));
        return Math.min(outputCharacters, adaptive);
    }

    private List<SummaryWindow> windows(DocumentProcessingResult document) {
        List<DocumentChunk> chunks = document.chunks().stream()
                .sorted(Comparator.comparingInt(DocumentChunk::startOffset)).toList();
        List<SummaryWindow> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        Set<String> currentSections = new LinkedHashSet<>();
        int previousEnd = 0;
        for (DocumentChunk chunk : chunks) {
            int skip = Math.max(0, Math.min(chunk.content().length(), previousEnd - chunk.startOffset()));
            String remaining = chunk.content().substring(skip);
            previousEnd = Math.max(previousEnd, chunk.endOffset());
            List<String> sections = chunk.sourceReferences().stream()
                    .map(com.example.raglab.domain.SourceReference::sectionTitle)
                    .filter(java.util.Objects::nonNull).map(String::trim).filter(value -> !value.isEmpty())
                    .distinct().toList();
            String sectionText = String.join(" / ", sections);
            int offset = 0;
            while (offset < remaining.length()) {
                String header = !sectionText.isBlank() && !currentSections.contains(sectionText)
                        ? "\n[Section: " + sectionText + "]\n" : "";
                if (current.length() + header.length() >= inputWindowCharacters) {
                    flush(result, current, currentSections);
                    header = !sectionText.isBlank() ? "[Section: " + sectionText + "]\n" : "";
                }
                int available = inputWindowCharacters - current.length() - header.length();
                if (available <= 0) {
                    flush(result, current, currentSections);
                    continue;
                }
                int take = Math.min(available, remaining.length() - offset);
                if (offset + take < remaining.length()) take = preferredBoundary(remaining, offset, take);
                if (!header.isEmpty()) {
                    current.append(header);
                    if (!sectionText.isBlank()) currentSections.add(sectionText);
                }
                current.append(remaining, offset, offset + take);
                offset += take;
                if (current.length() >= inputWindowCharacters) flush(result, current, currentSections);
            }
        }
        flush(result, current, currentSections);
        return List.copyOf(result);
    }

    private int preferredBoundary(String text, int offset, int maximum) {
        int minimum = Math.max(1, maximum * 2 / 3);
        for (int index = maximum; index >= minimum; index--) {
            char character = text.charAt(offset + index - 1);
            if (character == '\n' || character == '。' || character == '！' || character == '？'
                    || character == '.' || character == '!' || character == '?') return index;
        }
        return maximum;
    }

    private void flush(List<SummaryWindow> result, StringBuilder current, Set<String> sections) {
        if (!current.isEmpty()) result.add(new SummaryWindow(current.toString(), List.copyOf(sections)));
        current.setLength(0);
        sections.clear();
    }

    private String sectionLabel(int index, SummaryWindow window) {
        return window.sections().isEmpty() ? "[Segment " + (index + 1) + "] "
                : "[Section " + String.join(" / ", window.sections()) + "] ";
    }

    private SummaryGenerationResult fallback(List<SummaryWindow> windows, int successfulWindows, String reason) {
        StringBuilder summary = new StringBuilder();
        for (SummaryWindow window : windows) {
            String text = window.text().replaceAll("(?m)^\\[Section: [^\\]]+\\]\\s*", "").strip();
            String firstSentence = firstMeaningfulSentences(text, 2);
            if (!firstSentence.isBlank()) {
                if (!summary.isEmpty()) summary.append(' ');
                summary.append(firstSentence);
            }
            if (summary.length() >= outputCharacters) break;
        }
        String value = sentenceBounded(summary.toString(), outputCharacters);
        String status = value.isBlank() ? "FAILED" : "FALLBACK";
        logger.warn("Document summary used source fallback: status={}, coverage=PARTIAL, summaryCharacters={}, "
                        + "successfulWindows={}, totalWindows={}, reason={}", status, value.length(),
                successfulWindows, windows.size(), reason);
        return new SummaryGenerationResult(value, status, "PARTIAL", successfulWindows, windows.size());
    }

    private String firstMeaningfulSentences(String text, int maximumSentences) {
        String normalized = text.replaceAll("\\s+", " ").trim();
        if (normalized.length() <= 40) return normalized;
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("[^。！？.!?]+[。！？.!?]?").matcher(normalized);
        StringBuilder result = new StringBuilder();
        int count = 0;
        while (matcher.find() && count < maximumSentences) {
            String sentence = matcher.group().trim();
            if (sentence.length() < 8) continue;
            if (!result.isEmpty()) result.append(' ');
            result.append(sentence);
            count++;
        }
        return result.isEmpty() ? normalized.substring(0, Math.min(normalized.length(), 160)) : result.toString();
    }

    private String clean(String summary) {
        if (summary == null) return "";
        return summary.trim().replaceAll("^```(?:text|markdown)?\\s*", "")
                .replaceAll("\\s*```$", "").trim();
    }

    private String sentenceBounded(String summary, int maximumCharacters) {
        if (summary.length() <= maximumCharacters) return summary;
        for (int index = maximumCharacters - 1; index >= 0; index--) {
            char character = summary.charAt(index);
            if (character == '。' || character == '！' || character == '？' || character == '.'
                    || character == '!' || character == '?') {
                return summary.substring(0, index + 1).trim();
            }
        }
        // 找不到完整句子边界时宁可保留长摘要，也不从句中间截断。
        return summary;
    }

    private record SummaryWindow(String text, List<String> sections) {}
}
