package com.example.raglab.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Stage-specific controls for structured chat calls and answer generation. */
@Component
public final class ChatModelCallSettings {
    public enum ThinkingMode { DISABLED, ENABLED, PROVIDER_DEFAULT }
    public enum Stage { ROUTING, HISTORY_SELECTION, DOCUMENT_SELECTION, DOCUMENT_SELECTION_EXPANSION, ANSWER }

    private final ThinkingMode routingThinking;
    private final ThinkingMode historyThinking;
    private final ThinkingMode documentThinking;
    private final ThinkingMode expansionThinking;
    private final ThinkingMode answerThinking;
    private final int routingMin;
    private final int routingMax;
    private final int historyMin;
    private final int historyMax;
    private final int historyPerItem;
    private final int documentMin;
    private final int documentMax;
    private final int documentPerItem;
    private final int answerDefault;
    private final int answerMaximum;

    @org.springframework.beans.factory.annotation.Autowired
    public ChatModelCallSettings(
            @Value("${rag.chat.model-parameters.thinking.routing:DISABLED}") String routingThinking,
            @Value("${rag.chat.model-parameters.thinking.history-selection:DISABLED}") String historyThinking,
            @Value("${rag.chat.model-parameters.thinking.document-selection:DISABLED}") String documentThinking,
            @Value("${rag.chat.model-parameters.thinking.document-selection-expansion:DISABLED}") String expansionThinking,
            @Value("${rag.chat.model-parameters.thinking.answer:DISABLED}") String answerThinking,
            @Value("${rag.chat.model-parameters.output.routing-min-tokens:1024}") int routingMin,
            @Value("${rag.chat.model-parameters.output.routing-max-tokens:2048}") int routingMax,
            @Value("${rag.chat.model-parameters.output.history-min-tokens:512}") int historyMin,
            @Value("${rag.chat.model-parameters.output.history-max-tokens:2048}") int historyMax,
            @Value("${rag.chat.model-parameters.output.history-tokens-per-item:96}") int historyPerItem,
            @Value("${rag.chat.model-parameters.output.document-min-tokens:512}") int documentMin,
            @Value("${rag.chat.model-parameters.output.document-max-tokens:4096}") int documentMax,
            @Value("${rag.chat.model-parameters.output.document-tokens-per-item:192}") int documentPerItem,
            @Value("${rag.chat.model-parameters.output.answer-default-tokens:2048}") int answerDefault,
            @Value("${rag.chat.model-parameters.output.answer-maximum-tokens:8192}") int answerMaximum) {
        this.routingThinking = mode(routingThinking);
        this.historyThinking = mode(historyThinking);
        this.documentThinking = mode(documentThinking);
        this.expansionThinking = mode(expansionThinking);
        this.answerThinking = mode(answerThinking);
        validateBounds(routingMin, routingMax, 1024, 8192, "routing");
        validateBounds(historyMin, historyMax, 128, 8192, "history");
        validateBounds(documentMin, documentMax, 128, 8192, "document");
        if (historyPerItem < 1 || historyPerItem > 2048 || documentPerItem < 1 || documentPerItem > 2048)
            throw new IllegalArgumentException("Structured chat output growth values must be between 1 and 2048");
        if (answerDefault < 256 || answerMaximum < answerDefault || answerMaximum > 8192)
            throw new IllegalArgumentException("Answer output token bounds must be between 256 and 8192");
        this.routingMin = routingMin;
        this.routingMax = routingMax;
        this.historyMin = historyMin;
        this.historyMax = historyMax;
        this.historyPerItem = historyPerItem;
        this.documentMin = documentMin;
        this.documentMax = documentMax;
        this.documentPerItem = documentPerItem;
        this.answerDefault = answerDefault;
        this.answerMaximum = answerMaximum;
    }

    public ChatModelCallSettings(String routingThinking, String historyThinking, String documentThinking,
            String expansionThinking, String answerThinking, int routingMin, int routingMax, int historyMin,
            int historyMax, int historyPerItem, int documentMin, int documentMax, int documentPerItem) {
        this(routingThinking, historyThinking, documentThinking, expansionThinking, answerThinking,
                routingMin, routingMax, historyMin, historyMax, historyPerItem, documentMin, documentMax,
                documentPerItem, 2048, 8192);
    }

    public static ChatModelCallSettings defaults() {
        return new ChatModelCallSettings("DISABLED", "DISABLED", "DISABLED", "DISABLED", "DISABLED",
                1024, 2048, 512, 2048, 96, 512, 4096, 192, 2048, 8192);
    }

    private static ThinkingMode mode(String value) {
        try { return ThinkingMode.valueOf(value.trim().toUpperCase(java.util.Locale.ROOT)); }
        catch (RuntimeException exception) {
            throw new IllegalArgumentException("Chat model thinking mode must be DISABLED, ENABLED, or PROVIDER_DEFAULT");
        }
    }

    private static void validateBounds(int min, int max, int lower, int upper, String name) {
        if (min < lower || max < min || max > upper)
            throw new IllegalArgumentException("Chat " + name + " output token bounds are invalid");
    }

    public ThinkingMode thinking(Stage stage) {
        return switch (stage) {
            case ROUTING -> routingThinking;
            case HISTORY_SELECTION -> historyThinking;
            case DOCUMENT_SELECTION -> documentThinking;
            case DOCUMENT_SELECTION_EXPANSION -> expansionThinking;
            case ANSWER -> answerThinking;
        };
    }

    public int outputBudget(Stage stage, int itemCount, int inputCharacters) {
        long calculated = switch (stage) {
            case ROUTING -> (long) routingMin + Math.max(0, (Math.max(0, inputCharacters) + 249L) / 250L) * 128L;
            case HISTORY_SELECTION -> (long) historyMin + Math.max(0, itemCount) * (long) historyPerItem;
            case DOCUMENT_SELECTION, DOCUMENT_SELECTION_EXPANSION ->
                    (long) documentMin + Math.max(0, itemCount) * (long) documentPerItem;
            case ANSWER -> 0L;
        };
        int min = switch (stage) {
            case ROUTING -> routingMin;
            case HISTORY_SELECTION -> historyMin;
            case DOCUMENT_SELECTION, DOCUMENT_SELECTION_EXPANSION -> documentMin;
            case ANSWER -> 0;
        };
        int max = switch (stage) {
            case ROUTING -> routingMax;
            case HISTORY_SELECTION -> historyMax;
            case DOCUMENT_SELECTION, DOCUMENT_SELECTION_EXPANSION -> documentMax;
            case ANSWER -> 0;
        };
        return (int) Math.max(min, Math.min(max, calculated));
    }

    public int answerOutputBudget(Integer requested) {
        int requestedOrDefault = requested == null ? answerDefault : requested;
        return Math.min(requestedOrDefault, answerMaximum);
    }
}
