package com.example.raglab.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Central limits and review policy for evaluation case drafts. */
@Component
public class EvaluationCaseDraftSettings {
    private final int maxTurns;
    private final int maxBatch;
    private final int retentionDays;
    private final boolean strictReview;
    private final int maxPayloadCharacters;
    private final int maxSourceReferenceCharacters;

    public EvaluationCaseDraftSettings(
            @Value("${rag.evaluation.drafts.max-turns:30}") int maxTurns,
            @Value("${rag.evaluation.drafts.max-batch:20}") int maxBatch,
            @Value("${rag.evaluation.drafts.retention-days:90}") int retentionDays,
            @Value("${rag.evaluation.drafts.strict-review:false}") boolean strictReview,
            @Value("${rag.evaluation.drafts.max-payload-characters:1000000}") int maxPayloadCharacters,
            @Value("${rag.evaluation.drafts.max-source-reference-characters:16000}") int maxSourceReferenceCharacters) {
        if (maxTurns < 1 || maxTurns > 100 || maxBatch < 1 || maxBatch > 100
                || retentionDays < 1 || retentionDays > 3650 || maxPayloadCharacters < 1000
                || maxPayloadCharacters > 5000000 || maxSourceReferenceCharacters < 100
                || maxSourceReferenceCharacters > 100000)
            throw new IllegalArgumentException("Evaluation draft limits are outside supported ranges");
        this.maxTurns = maxTurns;
        this.maxBatch = maxBatch;
        this.retentionDays = retentionDays;
        this.strictReview = strictReview;
        this.maxPayloadCharacters = maxPayloadCharacters;
        this.maxSourceReferenceCharacters = maxSourceReferenceCharacters;
    }

    public int maxTurns() { return maxTurns; }
    public int maxBatch() { return maxBatch; }
    public int retentionDays() { return retentionDays; }
    public boolean strictReview() { return strictReview; }
    public int maxPayloadCharacters() { return maxPayloadCharacters; }
    public int maxSourceReferenceCharacters() { return maxSourceReferenceCharacters; }
}
