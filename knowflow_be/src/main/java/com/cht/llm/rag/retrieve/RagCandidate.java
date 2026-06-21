package com.cht.llm.rag.retrieve;

import java.util.Map;

/**
 * 检索阶段的统一候选结构。
 *
 * 设计要点：
 *   - chunkId 复用 postId#position 的稳定格式，便于 AnswerVerifier 校验；
 *   - sourceType 区分 text / ocr / caption / table / chart，第六步图片 RAG 复用；
 *   - score 是融合后的归一化分数，RRF 模式下是 1/(k+rank)，weighted 模式下是加权综合分；
 *   - metadata 是 ES 里的原始元数据，方便 GraphRAG 阶段做邻接扩展。
 */
public record RagCandidate(
        String chunkId,
        long postId,
        String text,
        String sourceType,
        String headingPath,
        double score,
        int rank,
        Map<String, Object> metadata
) {
    public static String formatChunkId(long postId, int position) {
        return postId + "#" + position;
    }

    public RagCandidate withScore(double newScore, int newRank) {
        return new RagCandidate(chunkId, postId, text, sourceType, headingPath, newScore, newRank, metadata);
    }

    /**
     * 返回带新 metadata 的副本（其它字段不变）。
     * 用于 MultiVariantRetriever 在 retrieve 阶段给 candidate 标 variant 策略；
     * RetrievalEvaluator 在 evaluateRich 阶段读 metadata.sourceType / __variant_strategy。
     */
    public RagCandidate withMetadata(Map<String, Object> newMetadata) {
        return new RagCandidate(chunkId, postId, text, sourceType, headingPath, score, rank, newMetadata);
    }
}
