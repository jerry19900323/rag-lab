package com.example.raglab.application;

/** 文档摘要及其生成、覆盖状态；覆盖状态描述输入处理范围，不代表语义绝对完整。 */
public record SummaryGenerationResult(String summary, String status, String coverage,
        int processedWindows, int totalWindows) {
    public SummaryGenerationResult {
        summary = summary == null ? "" : summary.trim();
        status = status == null ? "FAILED" : status;
        coverage = coverage == null ? "UNKNOWN" : coverage;
    }
}
