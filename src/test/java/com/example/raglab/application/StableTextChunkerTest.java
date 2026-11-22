package com.example.raglab.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.raglab.domain.ChunkingOptions;
import org.junit.jupiter.api.Test;

class StableTextChunkerTest {

    private final StableTextChunker chunker = new StableTextChunker();

    /** Verifies that natural paragraph boundaries are preferred over hard limits. */
    @Test
    void shouldSplitAtParagraphBoundary() {
        String text = "A".repeat(60) + "\n\n" + "B".repeat(60);

        var chunks = chunker.chunk(text, new ChunkingOptions(100, 0));

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).content()).isEqualTo("A".repeat(60));
        assertThat(chunks.get(1).content()).isEqualTo("B".repeat(60));
        assertThat(chunks.get(1).startOffset()).isEqualTo(62);
    }

    /** Verifies that overlap remains traceable through exact source offsets. */
    @Test
    void shouldCreateDeterministicOverlap() {
        String text = "0123456789".repeat(25);

        var firstRun = chunker.chunk(text, new ChunkingOptions(100, 20));
        var secondRun = chunker.chunk(text, new ChunkingOptions(100, 20));

        assertThat(firstRun).isEqualTo(secondRun);
        assertThat(firstRun).hasSize(3);
        assertThat(firstRun.get(1).startOffset()).isEqualTo(80);
        assertThat(firstRun.get(1).content()).isEqualTo(text.substring(80, 180));
    }

    @Test
    void shouldStopAfterShortDocumentEndingInNewlineWithDefaultOptions() {
        String text = "A".repeat(120) + "\n";

        var chunks = chunker.chunk(text, new ChunkingOptions(800, 100));

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).startOffset()).isZero();
        assertThat(chunks.get(0).endOffset()).isEqualTo(120);
        assertThat(chunks.get(0).characterCount()).isEqualTo(120);
        assertThat(chunks.get(0).content()).hasSize(120);
    }

    @Test
    void shouldStopAtExactChunkSizeWhenTrailingWhitespaceIsTrimmed() {
        String text = "B".repeat(98) + " \n";

        var chunks = chunker.chunk(text, new ChunkingOptions(100, 20));

        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).startOffset()).isZero();
        assertThat(chunks.get(0).endOffset()).isEqualTo(98);
        assertThat(chunks.get(0).content()).isEqualTo("B".repeat(98));
    }

    @Test
    void shouldCoverJustOverLimitTextWithExpectedOverlap() {
        String text = "0123456789".repeat(10) + "X";

        var chunks = chunker.chunk(text, new ChunkingOptions(100, 20));

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).startOffset()).isZero();
        assertThat(chunks.get(0).endOffset()).isEqualTo(100);
        assertThat(chunks.get(0).content()).isEqualTo(text.substring(0, 100));
        assertThat(chunks.get(1).startOffset()).isEqualTo(80);
        assertThat(chunks.get(1).endOffset()).isEqualTo(text.length());
        assertThat(chunks.get(1).content()).isEqualTo(text.substring(80));
        assertThat(chunks.get(0).endOffset() - chunks.get(1).startOffset()).isEqualTo(20);
    }

    @Test
    void shouldCoverLongTextWithOverlapZeroAndWithHighOverlap() {
        String text = "0123456789".repeat(25);

        var withoutOverlap = chunker.chunk(text, new ChunkingOptions(100, 0));

        assertThat(withoutOverlap).hasSize(3);
        assertThat(withoutOverlap.get(0).startOffset()).isZero();
        assertThat(withoutOverlap.get(0).endOffset()).isEqualTo(100);
        assertThat(withoutOverlap.get(1).startOffset()).isEqualTo(100);
        assertThat(withoutOverlap.get(1).endOffset()).isEqualTo(200);
        assertThat(withoutOverlap.get(2).startOffset()).isEqualTo(200);
        assertThat(withoutOverlap.get(2).endOffset()).isEqualTo(text.length());
        assertThat(withoutOverlap.stream().map(chunk -> chunk.content()).toList())
                .containsExactly(text.substring(0, 100), text.substring(100, 200), text.substring(200));

        String highOverlapText = "abcdefghij".repeat(15);
        var withHighOverlap = chunker.chunk(highOverlapText, new ChunkingOptions(100, 90));

        assertThat(withHighOverlap).hasSize(6);
        assertThat(withHighOverlap.get(0).content()).isEqualTo(highOverlapText.substring(0, 100));
        for (int index = 1; index < withHighOverlap.size(); index++) {
            var previous = withHighOverlap.get(index - 1);
            var current = withHighOverlap.get(index);
            assertThat(current.startOffset()).isEqualTo(previous.endOffset() - 90);
            assertThat(current.content()).isEqualTo(highOverlapText.substring(
                    current.startOffset(), current.endOffset()));
        }
        assertThat(withHighOverlap.get(withHighOverlap.size() - 1).endOffset())
                .isEqualTo(highOverlapText.length());
    }

    @Test
    void shouldContinueAfterAnEarlierParagraphBoundaryBeforeDocumentEnd() {
        String text = "P".repeat(60) + "\n\n" + "Q".repeat(100);

        var chunks = chunker.chunk(text, new ChunkingOptions(100, 0));

        assertThat(chunks).hasSize(2);
        assertThat(chunks.get(0).endOffset()).isEqualTo(60);
        assertThat(chunks.get(1).startOffset()).isEqualTo(62);
        assertThat(chunks.get(1).endOffset()).isEqualTo(text.length());
        assertThat(chunks.get(1).content()).isEqualTo("Q".repeat(100));
    }

    @Test
    void shouldRejectOverlapAtOrAboveChunkSize() {
        assertThatThrownBy(() -> new ChunkingOptions(100, 100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ChunkingOptions(100, 101))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
