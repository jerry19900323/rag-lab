package com.example.raglab.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Central limits for evaluation dataset payloads and bulk files. */
@Component
public class EvaluationDatasetSettings {
    public static final int MAX_DATASET_NAME_CHARACTERS = 160;
    public static final int MAX_DESCRIPTION_CHARACTERS = 2000;
    public static final int MAX_CASE_CODE_CHARACTERS = 100;
    public static final int MAX_CASE_NAME_CHARACTERS = 200;
    public static final int MAX_TAG_CHARACTERS = 80;
    public static final int MAX_KEYWORDS_PER_TURN = 50;
    public static final int MAX_KEYWORD_CHARACTERS = 300;
    public static final int MAX_REFERENCE_FACTS_PER_TURN = 100;
    public static final int MAX_FACT_CHARACTERS = 500;
    public static final int MAX_FACT_VALUE_CHARACTERS = 2000;
    public static final int MAX_SOURCES_PER_TURN = 100;
    public static final int MAX_PAGE_SIZE = 100;
    private final int maxCases;
    private final int maxTurnsPerCase;
    private final int maxQuestionCharacters;
    private final int maxReferenceAnswerCharacters;
    private final int maxTags;
    private final int maxImportRows;
    private final long maxImportBytes;

    public EvaluationDatasetSettings(
            @Value("${rag.evaluation.max-cases:2000}") int maxCases,
            @Value("${rag.evaluation.max-turns-per-case:30}") int maxTurnsPerCase,
            @Value("${rag.evaluation.max-question-characters:4000}") int maxQuestionCharacters,
            @Value("${rag.evaluation.max-reference-answer-characters:12000}") int maxReferenceAnswerCharacters,
            @Value("${rag.evaluation.max-tags:20}") int maxTags,
            @Value("${rag.evaluation.max-import-rows:10000}") int maxImportRows,
            @Value("${rag.evaluation.max-import-bytes:5242880}") long maxImportBytes) {
        if (maxCases < 1 || maxCases > 10000 || maxTurnsPerCase < 1 || maxTurnsPerCase > 100
                || maxQuestionCharacters < 1 || maxQuestionCharacters > 20000
                || maxReferenceAnswerCharacters < 1 || maxReferenceAnswerCharacters > 100000
                || maxTags < 1 || maxTags > 100 || maxImportRows < 1 || maxImportRows > 100000
                || maxImportBytes < 1024 || maxImportBytes > 52428800)
            throw new IllegalArgumentException("Evaluation dataset limits are outside the supported range");
        this.maxCases = maxCases;
        this.maxTurnsPerCase = maxTurnsPerCase;
        this.maxQuestionCharacters = maxQuestionCharacters;
        this.maxReferenceAnswerCharacters = maxReferenceAnswerCharacters;
        this.maxTags = maxTags;
        this.maxImportRows = maxImportRows;
        this.maxImportBytes = maxImportBytes;
    }

    public int maxCases() { return maxCases; }
    public int maxTurnsPerCase() { return maxTurnsPerCase; }
    public int maxQuestionCharacters() { return maxQuestionCharacters; }
    public int maxReferenceAnswerCharacters() { return maxReferenceAnswerCharacters; }
    public int maxTags() { return maxTags; }
    public int maxImportRows() { return maxImportRows; }
    public long maxImportBytes() { return maxImportBytes; }
}
