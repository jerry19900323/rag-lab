package com.example.raglab.application;

/** Preserves the source number used in the generated answer. */
public record HistoricalSource(int number, boolean available, String reason, ChunkSearchHit source) {}
