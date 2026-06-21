package com.cht.llm.rag.retrieve;

import java.util.List;

/**
 * 检索器抽象：不同召回通道（向量 / BM25）实现这个接口，
 * 由 RagRetriever 负责融合。
 */
public interface RagRetriever {
    /** 检索通道名（vector / bm25 / graph） */
    String channel();

    /** 检索并返回候选；按通道自己的相关度排好序 */
    List<RagCandidate> retrieve(long postId, String query, int topK);
}
