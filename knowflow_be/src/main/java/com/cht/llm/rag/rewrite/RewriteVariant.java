package com.cht.llm.rag.rewrite;

import java.util.List;
import java.util.Set;

/**
 * Query Rewrite 单个变体 + 通道路由。
 *
 * 为什么要带 channels：
 *   HyDE 的"假设答案"应该只走向量通道，**不能进 BM25**，
 *   否则假设答案里的伪关键词会污染 BM25 召回。
 *   普通 multi-query / step-back 出来的变体走全通道（vector + bm25）。
 *
 * 字段：
 *   - query     : 该变体的文本
 *   - channels  : 允许走哪些检索通道（vector / bm25 / graph）
 *   - primary   : true 表示这是"主问题"，trace 日志要单独高亮
 *   - strategy  : 标记来源（"original" / "multi-query" / "step-back" / "hyde" / "fallback"）
 *                 方便 trace 看是哪条变体贡献了哪些候选
 */
public record RewriteVariant(
        String query,
        Set<String> channels,
        boolean primary,
        String strategy
) {
    public static final Set<String> ALL_CHANNELS = Set.of("vector", "bm25", "graph");
    public static final Set<String> VECTOR_ONLY = Set.of("vector");
    public static final String STRATEGY_ORIGINAL = "original";
    public static final String STRATEGY_FALLBACK = "fallback";

    public static RewriteVariant original(String q) {
        return new RewriteVariant(q, ALL_CHANNELS, true, STRATEGY_ORIGINAL);
    }

    public static RewriteVariant fallback(String q) {
        return new RewriteVariant(q, ALL_CHANNELS, true, STRATEGY_FALLBACK);
    }

    public static RewriteVariant multiQuery(String q) {
        return new RewriteVariant(q, ALL_CHANNELS, false, "multi-query");
    }

    public static RewriteVariant stepBack(String q) {
        return new RewriteVariant(q, ALL_CHANNELS, false, "step-back");
    }

    /** HyDE 的"假设答案"只允许走向量通道，绝不进 BM25 / graph。 */
    public static RewriteVariant hydeAssumption(String q) {
        return new RewriteVariant(q, VECTOR_ONLY, false, "hyde");
    }
}
