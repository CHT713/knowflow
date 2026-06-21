package com.cht.llm.rag.retrieve;

/**
 * CRAG 的核心决策：检索质量评估后，下一步做什么。
 *
 * - ACCEPT：证据强，直接交给 LLM 答；
 * - EXPAND_CONTEXT：证据一般，让 GraphRAG 扩邻接 / 同标题 / 实体 chunk；
 * - REWRITE_AND_RETRY：证据弱，由 Self-RAG 的 query rewrite 重写一次再检索；
 * - REFUSE：连续两轮都差，直接拒答（"当前知文没有足够依据"）。
 */
public enum RetrievalDecision {
    ACCEPT,
    EXPAND_CONTEXT,
    REWRITE_AND_RETRY,
    REFUSE
}
