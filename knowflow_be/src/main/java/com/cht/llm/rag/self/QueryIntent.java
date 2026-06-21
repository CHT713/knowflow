package com.cht.llm.rag.self;

/**
 * Query intent used by the RAG orchestrator to choose the execution path.
 */
public enum QueryIntent {
    /** Fact-style question that should be answered from text evidence. */
    TEXT_FACT,
    /** Summary question that usually needs broader post context. */
    SUMMARY,
    /** Question that prefers image, chart, table, OCR, or caption evidence. */
    IMAGE,
    /** Cross-section question that benefits from context expansion. */
    GRAPH_GLOBAL,
    /** Conversational question that does not need document retrieval. */
    CHAT,
    /** Question outside the answerable scope of the current post. */
    OUT_OF_SCOPE
}
