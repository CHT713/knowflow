package com.cht.llm.rag.retrieve;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.rewrite.RewriteVariant;
import com.cht.llm.rag.self.QueryIntent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 多路 Query Rewrite 召回器。
 *
 * 职责：
 *   1) 对每个 RewriteVariant，按其 channels（vector / bm25 / graph）过滤决定调用哪些 retriever；
 *   2) 每路 retriever 都跑一次 retrieve，拿到 List<RagCandidate>；
 *   3) 把多路 / 多变体的结果按 chunkId 合并，RRF 融合去重；
 *   4) 返回融合后按分数倒序的 topN 候选。
 *
 * 当前真实情况：项目里没有这个类；RagOrchestrator 直接调 retrieverService.retrieve()。
 * 升级规划：把这条路径接进主链路（开关 rag.rewrite.enabled）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MultiVariantRetriever {

    private final RagRetrieverService retrieverService;       // 单 query 单路召回
    private final HybridFusion fusion;
    private final RagProperties props;

    /**
     * 主入口：多变体 + 多通道融合。
     *
     * @param postId      文章 ID
     * @param variants    改写后的 query 列表（每条带 channels 标记）
     * @param intent      主问题意图（决定要不要 graph 扩展通道）
     * @param topK        融合后截断条数（<=0 走默认）
     * @return 融合后的候选列表
     */
    public List<RagCandidate> retrieve(long postId, List<RewriteVariant> variants, QueryIntent intent, int topK) {
        if (variants == null || variants.isEmpty()) {
            return List.of();
        }
        // 1) 准备：每个 variant × 每个允许的 channel 一次 retrieve
        List<List<RagCandidate>> channels = new ArrayList<>();
        for (RewriteVariant v : variants) {
            // 当前 retrieverService 内部已经走 vector + BM25 两路并 RRF，
            // 所以这里我们让 retrieverService 跑一次，再用 channel 标记写回 metadata.
            // graph 通道：仅当 variant.channels 含 "graph" 且 intent == GRAPH_GLOBAL 才走
            boolean wantGraph = v.channels().contains("graph")
                    && intent == QueryIntent.GRAPH_GLOBAL
                    && props.getRetrieval().isEnableGraphExpand();
            try {
                List<RagCandidate> got = retrieverService.retrieve(postId, v.query(), topK, v.channels());
                // 给每个 candidate 标上 variant strategy 和 channel（trace 用）
                List<RagCandidate> tagged = new ArrayList<>(got.size());
                for (RagCandidate c : got) {
                    Map<String, Object> meta = new LinkedHashMap<>(
                            c.metadata() == null ? Map.of() : c.metadata());
                    meta.put("__variant_strategy", v.strategy());
                    meta.put("__variant_primary", v.primary());
                    meta.put("__want_graph", wantGraph);
                    tagged.add(c.withMetadata(meta));
                }
                channels.add(tagged);
            } catch (Exception e) {
                log.warn("[MultiVariantRetriever] retrieve for variant '{}' failed: {}",
                        v.query(), e.getMessage());
            }
        }
        if (channels.isEmpty()) return List.of();

        // 2) 融合：复用 HybridFusion 的 RRF；它对每个 channel 内部用 channel marker 判断权重
        List<RagCandidate> fused = fusion.fuse(channels);

        // 3) 截断
        int finalK = topK > 0 ? topK : props.getRetrieval().getFinalTopK();
        if (finalK > 0 && fused.size() > finalK) {
            return fused.subList(0, finalK);
        }
        return fused;
    }
}
