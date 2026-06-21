package com.cht.llm.rag.model;

/**
 * 切片的领域模型：比 Document 更贴近业务。
 *
 * 之所以单独建这个类而不是直接用 Spring AI 的 Document：
 *   1) headingPath / prevChunkId / nextChunkId 是 GraphRAG 轻量扩展的依赖字段，
 *      不想污染 Document 的 metadata；
 *   2) chunkId 用 postId#position 的稳定格式，便于 AnswerVerifier 做引用校验；
 *   3) 单测里可以直接构造，不依赖 Spring AI。
 */
public record RagChunk(
        String chunkId,
        long postId,
        int position,
        String headingPath,
        String text,
        String prevChunkId,
        String nextChunkId
) {
    public static String formatChunkId(long postId, int position) {
        return postId + "#" + position;
    }
}
