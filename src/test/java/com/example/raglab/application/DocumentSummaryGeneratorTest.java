package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.raglab.domain.DocumentChunk;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class DocumentSummaryGeneratorTest {
    private final ModelSelectionResolver models = mock(ModelSelectionResolver.class);
    private final ChatCompletionClient completion = mock(ChatCompletionClient.class);
    private final DocumentSummaryGenerator generator = new DocumentSummaryGenerator(models, completion);

    @Test
    void sendsAllShortDocumentTextAndKeepsSummaryIndependentFromMetadata() {
        ResolvedModel model = model();
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.summarizeDocumentWithStatus(eq(model), anyString(), anyInt(), anyInt(), eq(false)))
                .thenReturn(new ChatCompletionClient.SummaryText("李二龙的简历记录其 Java 工作经历和支付系统项目经验。", false));
        DocumentMetadata metadata = new DocumentMetadata("Engineering profile", List.of("backend"),
                List.of("Java"), Map.of(), List.of());

        String summary = generator.summarize(document(), metadata);

        assertThat(summary).contains("李二龙", "支付系统").doesNotContain("Engineering profile");
        verify(completion).summarizeDocumentWithStatus(eq(model), org.mockito.ArgumentMatchers.contains("参与支付系统开发"),
                anyInt(), anyInt(), eq(false));
    }

    @Test
    void summarizesAllWindowsAndMarksFullCoverageForLongDocuments() {
        ResolvedModel model = model();
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.summarizeDocumentWithStatus(eq(model), anyString(), anyInt(), anyInt(), eq(false)))
                .thenAnswer(invocation -> new ChatCompletionClient.SummaryText(
                        "段落摘要" + invocation.getArgument(1, String.class).length(), false));
        when(completion.summarizeDocumentWithStatus(eq(model), anyString(), anyInt(), anyInt(), eq(true)))
                .thenReturn(new ChatCompletionClient.SummaryText("全文摘要覆盖开头、中间和结尾章节。", false));
        String source = "开头主题。" + "正文内容和规则。".repeat(1600) + "结尾特别条件。";
        DocumentProcessingResult longDocument = new DocumentProcessingResult("policy.txt", "TEXT",
                source.length(), 1, 20000, 0,
                List.of(new DocumentChunk(0, 0, source.length(), source.length(), source)));

        SummaryGenerationResult result = generator.generate(longDocument);

        assertThat(result.summary()).contains("开头", "结尾");
        assertThat(result.status()).isEqualTo("GENERATED");
        assertThat(result.coverage()).isEqualTo("FULL");
        assertThat(result.totalWindows()).isGreaterThan(1);
        verify(completion).summarizeDocumentWithStatus(eq(model), org.mockito.ArgumentMatchers.contains("结尾特别条件"),
                anyInt(), anyInt(), eq(false));
    }

    @Test
    void labelsSourceFallbackPartialWhenNoModelIsConfigured() {
        SummaryGenerationResult result = generator.generate(document());

        assertThat(result.summary()).contains("李二龙", "支付系统");
        assertThat(result.status()).isEqualTo("FALLBACK");
        assertThat(result.coverage()).isEqualTo("PARTIAL");
    }

    @Test
    void doesNotRetryFailedSummaryBeforeMarkedFallback() {
        ResolvedModel model = model();
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.summarizeDocumentWithStatus(eq(model), anyString(), anyInt(), anyInt(), eq(false)))
                .thenThrow(new ChatCompletionException("provider timeout"));

        SummaryGenerationResult result = generator.generate(document());

        assertThat(result.status()).isEqualTo("FALLBACK");
        verify(completion, org.mockito.Mockito.times(1)).summarizeDocumentWithStatus(
                eq(model), anyString(), anyInt(), anyInt(), eq(false));
    }

    @Test
    void usesAnswerModelWhenDedicatedSummaryModelIsNotConfigured() {
        ResolvedModel answerModel = new ResolvedModel(ModelPurpose.ANSWER,
                ModelProvider.CLOUDFLARE, "answer-model", "secret", "account", null);
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.empty());
        when(models.resolve(ModelPurpose.ANSWER)).thenReturn(Optional.of(answerModel));
        when(completion.summarizeDocumentWithStatus(eq(answerModel), anyString(), anyInt(), anyInt(), eq(false)))
                .thenReturn(new ChatCompletionClient.SummaryText("Payment instructions and important limits.", false));

        SummaryGenerationResult result = generator.generate(document());

        assertThat(result.summary()).contains("Payment instructions");
        assertThat(result.status()).isEqualTo("GENERATED");
        verify(completion).summarizeDocumentWithStatus(eq(answerModel), anyString(), anyInt(), anyInt(), eq(false));
    }

    @Test
    void retainsNonEmptyTruncatedSummaryAndMarksCoveragePartial() {
        ResolvedModel model = model();
        when(models.resolve(ModelPurpose.DOCUMENT_SUMMARY)).thenReturn(Optional.of(model));
        when(completion.summarizeDocumentWithStatus(eq(model), anyString(), anyInt(), anyInt(), eq(false)))
                .thenReturn(new ChatCompletionClient.SummaryText("Source supported summary ending mid", true));

        SummaryGenerationResult result = generator.generate(document());

        assertThat(result.summary()).isEqualTo("Source supported summary ending mid");
        assertThat(result.status()).isEqualTo("PARTIAL");
        assertThat(result.coverage()).isEqualTo("PARTIAL");
    }

    private ResolvedModel model() {
        ResolvedModel model = new ResolvedModel(ModelPurpose.DOCUMENT_SUMMARY,
                ModelProvider.CLOUDFLARE, "summary-model", "secret", "account", null);
        return model;
    }

    private DocumentProcessingResult document() {
        String first = "李二龙是一名 Java 工程师";
        String second = "参与支付系统开发";
        return new DocumentProcessingResult("resume.txt", "TEXT", first.length() + second.length(),
                2, 800, 100, List.of(
                        new DocumentChunk(0, 0, first.length(), first.length(), first),
                        new DocumentChunk(1, first.length(), first.length() + second.length(),
                                second.length(), second)));
    }
}
