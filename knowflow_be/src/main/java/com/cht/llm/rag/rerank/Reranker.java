package com.cht.llm.rag.rerank;

import com.cht.llm.rag.retrieve.RagCandidate;

import java.util.List;

/**
 * Cross-Encoder Rerank 抽象。
 *
 * 当前真实情况：项目里没有真正的 cross-encoder rerank；
 *              HybridFusion 做的只是向量+BM25 通道的 RRF 融合（不是 query-doc 相关性重排）。
 * 升级规划：把 RRF 之后的 topN 候选送进 Reranker，按 query-doc 语义相关性重新打分。
 */
public interface Reranker {
    /**
     * 对 candidates 按 (question, candidate.text) 相关性重排。
     * 必须返回 list 长度 = candidates.size()（如果实现做了截断，由调用方决定）。
     */
    List<RagCandidate> rerank(String question, List<RagCandidate> candidates);
}
