package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.raglab.domain.DocumentChunk;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Tests Metadata-only overlap removal without model or Mockito dependencies. */
class DocumentMetadataSampleBuilderTest {

    private final DocumentMetadataExtractor extractor = new DocumentMetadataExtractor(null, null);

    @Test
    void singleChunkAndZeroOverlapKeepTheLegacyModelInputExactly() {
        DocumentProcessingResult single = document("Policy title\nSection: Scope\nA unique sentence.");
        assertThat(extractor.buildMetadataSamples(single, true).windows())
                .isEqualTo(extractor.buildMetadataSamples(single, false).windows());

        String source = "标题 Atlas\nSection: Scope\n正文 includes Unicode 数据 and unique keywords.";
        DocumentProcessingResult splitWithoutOverlap = split(source, source.length() / 2, 0);
        DocumentMetadataExtractor.MetadataSampleSet oldSamples = extractor.buildMetadataSamples(
                splitWithoutOverlap, false);
        DocumentMetadataExtractor.MetadataSampleSet newSamples = extractor.buildMetadataSamples(
                splitWithoutOverlap, true);
        assertThat(newSamples.windows()).isEqualTo(oldSamples.windows());
        assertThat(newSamples.overlapCharactersRemoved()).isZero();
        assertThat(newSamples.overlapDeduplicationApplied()).isTrue();
    }

    @Test
    void removesOnlyVerifiedOverlapAndRetainsUnicodeSectionsAndShortFinalChunk() {
        String source = "设备说明 Atlas\nSection: Runtime\nAtlas uses Quartz Index and 湖泊处理器. Unicode: 领域🙂。"
                + " 后续章节包含唯一术语和实体，确保末尾短片段也被完整保留。";
        DocumentProcessingResult document = overlapping(source, 32, 8);
        DocumentMetadataExtractor.MetadataSampleSet oldSamples = extractor.buildMetadataSamples(document, false);
        DocumentMetadataExtractor.MetadataSampleSet newSamples = extractor.buildMetadataSamples(document, true);

        assertThat(newSamples.windows()).hasSize(1);
        assertThat(stripHeaders(newSamples.windows())).isEqualTo(source);
        assertThat(stripHeaders(oldSamples.windows())).isEqualTo(document.chunks().stream()
                .map(DocumentChunk::content).collect(java.util.stream.Collectors.joining()));
        assertThat(document.chunks().get(document.chunks().size() - 1).content().length()).isLessThan(32);
        assertThat(newSamples.overlapCharactersRemoved()).isEqualTo(8 * (document.chunks().size() - 1));
        assertThat(oldSamples.legacySampleCharacters() - newSamples.sampleCharacters())
                .isEqualTo(newSamples.overlapCharactersRemoved());
        assertThat(newSamples.fallbackReason()).isEqualTo("NONE");
    }

    @Test
    void removesEightHundredRepeatedCharactersFromNineChunkUploadShape() {
        String source = "文档标题 Atlas\n" + "唯一术语与章节内容。".repeat(400);
        source = (source + "x".repeat(5_545 - source.length())).substring(0, 5_545);
        List<DocumentChunk> chunks = new ArrayList<>();
        for (int index = 0; index < 8; index++) {
            int start = index == 0 ? 0 : 600 + (index - 1) * 600;
            int end = start + 700;
            chunks.add(new DocumentChunk(index, start, end, end - start, source.substring(start, end)));
        }
        chunks.add(new DocumentChunk(8, 4_800, source.length(), source.length() - 4_800,
                source.substring(4_800)));
        DocumentProcessingResult document = new DocumentProcessingResult("policy.txt", "TEXT", source.length(),
                chunks.size(), 800, 100, chunks);

        DocumentMetadataExtractor.MetadataSampleSet legacy = extractor.buildMetadataSamples(document, false);
        DocumentMetadataExtractor.MetadataSampleSet deduplicated = extractor.buildMetadataSamples(document, true);

        assertThat(chunks.stream().mapToInt(chunk -> chunk.content().length()).sum()).isEqualTo(6_345);
        assertThat(stripHeaders(deduplicated.windows())).isEqualTo(source);
        assertThat(deduplicated.overlapCharactersRemoved()).isEqualTo(800);
        assertThat(legacy.legacySampleCharacters() - deduplicated.sampleCharacters()).isEqualTo(800);
    }

    @Test
    void preservesFullCoverageAndWindowHeadersForLongMultiWindowDocuments() {
        String source = "文档标题 Atlas\nSection: 第一章\n" + "甲".repeat(12_000)
                + "\nSection: 第二章\n" + "乙🙂ABC".repeat(3_000);
        DocumentProcessingResult document = overlapping(source, 8_000, 100);
        DocumentMetadataExtractor.MetadataSampleSet oldSamples = extractor.buildMetadataSamples(document, false);
        DocumentMetadataExtractor.MetadataSampleSet newSamples = extractor.buildMetadataSamples(document, true);

        assertThat(oldSamples.windows()).hasSizeGreaterThan(1);
        assertThat(newSamples.windows()).hasSizeGreaterThan(1);
        assertThat(stripHeaders(newSamples.windows())).isEqualTo(source);
        assertThat(newSamples.overlapCharactersRemoved()).isEqualTo(100 * (document.chunks().size() - 1));
        assertThat(newSamples.windows()).anySatisfy(window -> assertThat(window).contains("文档标题 Atlas"));
        assertThat(stripHeaders(newSamples.windows())).contains("Section: 第一章", "Section: 第二章");
        int sourceOffset = 0;
        for (String window : newSamples.windows()) {
            java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("^\\n?\\[Chunk (\\d+)]\\n")
                    .matcher(window);
            assertThat(matcher.find()).isTrue();
            int markedChunk = Integer.parseInt(matcher.group(1));
            assertThat(markedChunk).isEqualTo(chunkAtUniqueOffset(document, sourceOffset));
            String windowText = matcher.replaceFirst("");
            assertThat(window.length()).isLessThanOrEqualTo(12_000);
            sourceOffset += windowText.length();
        }
        assertThat(sourceOffset).isEqualTo(source.length());
        assertThat(newSamples.sampleCharacters()).isLessThan(oldSamples.legacySampleCharacters());
    }

    @Test
    void safelyFallsBackForGapsOutOfOrderChunksAndMismatchedOverlap() {
        DocumentProcessingResult gap = new DocumentProcessingResult("policy.txt", "TEXT", 8, 2, 800, 100,
                List.of(new DocumentChunk(0, 0, 3, 3, "abc"),
                        new DocumentChunk(1, 4, 8, 4, "efgh")));
        assertFallback(gap, "OFFSET_GAP");

        DocumentProcessingResult overlapMismatch = new DocumentProcessingResult("policy.txt", "TEXT", 7, 2, 800, 100,
                List.of(new DocumentChunk(0, 0, 5, 5, "abcde"),
                        new DocumentChunk(1, 3, 7, 4, "XYfg")));
        assertFallback(overlapMismatch, "OVERLAP_CONTENT_MISMATCH");

        DocumentProcessingResult outOfOrder = new DocumentProcessingResult("policy.txt", "TEXT", 6, 2, 800, 100,
                List.of(new DocumentChunk(1, 0, 3, 3, "abc"),
                        new DocumentChunk(0, 3, 6, 3, "def")));
        assertFallback(outOfOrder, "CHUNK_ORDER_INVALID");
    }

    @Test
    void acceptsEmptyChunkAtCurrentBoundaryWithoutDroppingText() {
        DocumentProcessingResult document = new DocumentProcessingResult("policy.txt", "TEXT", 6, 3, 800, 100,
                List.of(new DocumentChunk(0, 0, 3, 3, "abc"),
                        new DocumentChunk(1, 3, 3, 0, ""),
                        new DocumentChunk(2, 3, 6, 3, "def")));
        DocumentMetadataExtractor.MetadataSampleSet result = extractor.buildMetadataSamples(document, true);
        assertThat(stripHeaders(result.windows())).isEqualTo("abcdef");
        assertThat(result.overlapDeduplicationApplied()).isTrue();
    }

    private void assertFallback(DocumentProcessingResult document, String reason) {
        DocumentMetadataExtractor.MetadataSampleSet legacy = extractor.buildMetadataSamples(document, false);
        DocumentMetadataExtractor.MetadataSampleSet enabled = extractor.buildMetadataSamples(document, true);
        assertThat(enabled.windows()).isEqualTo(legacy.windows());
        assertThat(enabled.overlapDeduplicationApplied()).isFalse();
        assertThat(enabled.overlapCharactersRemoved()).isZero();
        assertThat(enabled.fallbackReason()).isEqualTo(reason);
    }

    private String stripHeaders(List<String> windows) {
        return windows.stream().map(window -> window.replaceAll("\\n?\\[Chunk \\d+\\]\\n", ""))
                .collect(java.util.stream.Collectors.joining());
    }

    private int chunkAtUniqueOffset(DocumentProcessingResult document, int sourceOffset) {
        int previousEnd = 0;
        for (DocumentChunk chunk : document.chunks()) {
            int uniqueStart = Math.max(previousEnd, chunk.startOffset());
            if (sourceOffset >= uniqueStart && sourceOffset < chunk.endOffset()) return chunk.index();
            previousEnd = Math.max(previousEnd, chunk.endOffset());
        }
        throw new AssertionError("No source chunk covers offset " + sourceOffset);
    }

    private DocumentProcessingResult document(String content) {
        return new DocumentProcessingResult("policy.txt", "TEXT", content.length(), 1, 800, 100,
                List.of(new DocumentChunk(0, 0, content.length(), content.length(), content)));
    }

    private DocumentProcessingResult split(String content, int split, int overlap) {
        int secondStart = split - overlap;
        List<DocumentChunk> chunks = List.of(
                new DocumentChunk(0, 0, split, split, content.substring(0, split)),
                new DocumentChunk(1, secondStart, content.length(), content.length() - secondStart,
                        content.substring(secondStart)));
        return new DocumentProcessingResult("policy.txt", "TEXT", content.length(), chunks.size(), 800, overlap, chunks);
    }

    private DocumentProcessingResult overlapping(String content, int chunkSize, int overlap) {
        List<DocumentChunk> chunks = new ArrayList<>();
        int start = 0;
        int index = 0;
        while (start < content.length()) {
            int end = Math.min(content.length(), start + chunkSize);
            String part = content.substring(start, end);
            chunks.add(new DocumentChunk(index++, start, end, part.length(), part));
            if (end == content.length()) break;
            start = end - overlap;
        }
        return new DocumentProcessingResult("policy.txt", "TEXT", content.length(), chunks.size(), chunkSize,
                overlap, chunks);
    }
}
