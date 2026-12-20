package com.example.raglab.application;

/** Model relationship assessment and deterministic validation for one need and one passage. */
public record EvidenceRelationJudgment(String needId, int passageIndex, String relation,
        String subject, String object, String attribute, String condition, String reason,
        String validationStatus, String validationReason, String errorField, String errorType,
        String invalidValue, int reviewRound, java.util.Map<String, Object> subjectAssessment) {
    public EvidenceRelationJudgment(String needId, int passageIndex, String relation,
            String subject, String object, String attribute, String condition, String reason,
            String validationStatus, String validationReason, String errorField, String errorType,
            String invalidValue, int reviewRound) {
        this(needId, passageIndex, relation, subject, object, attribute, condition, reason,
                validationStatus, validationReason, errorField, errorType, invalidValue, reviewRound,
                java.util.Map.of());
    }

    public EvidenceRelationJudgment(String needId, int passageIndex, String relation,
            String subject, String object, String attribute, String condition, String reason,
            String validationStatus, String validationReason) {
        this(needId, passageIndex, relation, subject, object, attribute, condition, reason,
                validationStatus, validationReason, null, null, null, 1, java.util.Map.of());
    }

    public EvidenceRelationJudgment(String needId, int passageIndex, String relation,
            String subject, String object, String attribute, String condition, String reason,
            String validationStatus, String validationReason, String errorField, String errorType,
            String invalidValue) {
        this(needId, passageIndex, relation, subject, object, attribute, condition, reason,
                validationStatus, validationReason, errorField, errorType, invalidValue, 1, java.util.Map.of());
    }

    public EvidenceRelationJudgment {
        subjectAssessment = subjectAssessment == null ? java.util.Map.of()
                : java.util.Map.copyOf(subjectAssessment);
    }
}
