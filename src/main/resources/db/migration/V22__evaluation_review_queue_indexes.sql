CREATE INDEX idx_rag_eval_turn_review_queue
    ON rag_evaluation_turn_results (scoring_status, started_at, turn_result_id);

CREATE INDEX idx_rag_eval_reviews_latest_queue
    ON rag_evaluation_reviews (turn_result_id, created_at, review_id);
