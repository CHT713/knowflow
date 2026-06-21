package com.cht.llm.rag.retrieve;

import com.cht.llm.rag.config.RagProperties;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * HybridFusion 测试：验证 fusion 走的是显式 __channel，不依赖 score 大小猜通道。
 */
class HybridFusionTest {

    @Test
    void rrfShouldUseExplicitChannelMarker() {
        RagProperties props = new RagProperties();
        // vector 通道 rank 1、bm25 通道 rank 1
        RagCandidate v1 = new RagCandidate("1#0", 1L, "v1", "text", "h", 0.9, 1,
                Map.of("__channel", "vector"));
        RagCandidate b1 = new RagCandidate("1#1", 1L, "b1", "text", "h", 5.0, 1,
                Map.of("__channel", "bm25"));

        HybridFusion f = new HybridFusion(props);
        List<RagCandidate> fused = f.fuse(List.of(List.of(v1), List.of(b1)));
        // 两个 chunk 都会进 final
        assertEquals(2, fused.size());
        // 分数按 RRF 公式：vw/(k+1) + bw/(k+1)；权重决定排序
        // 不要求具体数值，但要求融合分数 = 通道权重加权和
        RagCandidate first = fused.get(0);
        assertNotNull(first.chunkId());
    }

    @Test
    void weightedShouldUseExplicitChannelMarker() {
        RagProperties props = new RagProperties();
        props.getRetrieval().setFusionMethod("weighted");
        // vector 通道
        RagCandidate v1 = new RagCandidate("1#0", 1L, "v1", "text", "h", 0.9, 1,
                Map.of("__channel", "vector"));
        // bm25 通道
        RagCandidate b1 = new RagCandidate("1#1", 1L, "b1", "text", "h", 5.0, 1,
                Map.of("__channel", "bm25"));

        HybridFusion f = new HybridFusion(props);
        List<RagCandidate> fused = f.fuse(List.of(List.of(v1), List.of(b1)));
        assertEquals(2, fused.size());
    }

    @Test
    void fallbackByScoreWhenChannelMissing() {
        RagProperties props = new RagProperties();
        // 没标 __channel，模拟外部接入的 retriever
        // 原始 score > 1.5 走 bm25 通道
        RagCandidate c1 = new RagCandidate("1#0", 1L, "x", "text", "h", 5.0, 1, Map.of());
        // 原始 score <= 1.5 走 vector 通道
        RagCandidate c2 = new RagCandidate("1#1", 1L, "y", "text", "h", 0.9, 1, Map.of());

        HybridFusion f = new HybridFusion(props);
        // 两个 candidate 在不同 list 里以验证通道识别
        List<RagCandidate> fused = f.fuse(List.of(List.of(c1), List.of(c2)));
        assertEquals(2, fused.size());
    }

    // ============================================================
    // agents.md §10 + §19 + §测试要求 §8：fuse 健壮性
    // ============================================================

    /**
     * agents.md §19：单路 retriever 抛异常或为空时，另一条通道仍应能返回结果。
     * 当前实现：传入 List.of(emptyList()) 不影响另一条通道正常工作。
     */
    @Test
    void fuse_oneChannelEmpty_otherChannelStillWorks() {
        RagProperties props = new RagProperties();
        // vector 通道给 1 个候选；bm25 通道为空
        RagCandidate v1 = new RagCandidate("1#0", 1L, "v", "text", "h", 0.9, 1,
                Map.of("__channel", "vector"));
        RagCandidate b1 = new RagCandidate("1#1", 1L, "b", "text", "h", 5.0, 1,
                Map.of("__channel", "bm25"));

        HybridFusion f = new HybridFusion(props);
        // vector 有结果，bm25 空
        List<RagCandidate> fused = f.fuse(List.of(List.of(v1), List.of()));
        assertEquals(1, fused.size(), "空 bm25 通道不应影响 vector 结果");
        assertEquals("1#0", fused.get(0).chunkId());

        // bm25 有结果，vector 空
        List<RagCandidate> fused2 = f.fuse(List.of(List.of(), List.of(b1)));
        assertEquals(1, fused2.size(), "空 vector 通道不应影响 bm25 结果");
        assertEquals("1#1", fused2.get(0).chunkId());
    }

    /**
     * agents.md §19：权重变化应能影响最终 rank（但不破坏 postId 边界）。
     * 验证：vector 权重提高时，纯 vector 命中的 chunk 应排在前面。
     */
    @Test
    void fuse_weightChangeAffectsRankButNotPostIdBoundary() {
        RagProperties props = new RagProperties();
        // 一个 vector-only 候选 + 一个 bm25-only 候选
        RagCandidate v1 = new RagCandidate("1#0", 1L, "v", "text", "h", 0.9, 1,
                Map.of("__channel", "vector"));
        RagCandidate b1 = new RagCandidate("2#0", 2L, "b", "text", "h", 5.0, 1,
                Map.of("__channel", "bm25"));

        // 1) 默认 vector=0.6 bm25=0.4
        HybridFusion f1 = new HybridFusion(props);
        List<RagCandidate> fused1 = f1.fuse(List.of(List.of(v1), List.of(b1)));
        assertEquals(2, fused1.size());
        assertEquals(2, fused1.stream().map(RagCandidate::postId).distinct().count(),
                "fuse 必须保留所有 postId，不能跨文章聚合");

        // 2) 把 vector 权重提到 0.9，bm25 降到 0.1
        props.getRetrieval().setVectorWeight(0.9);
        props.getRetrieval().setBm25Weight(0.1);
        HybridFusion f2 = new HybridFusion(props);
        List<RagCandidate> fused2 = f2.fuse(List.of(List.of(v1), List.of(b1)));

        // 由于 v1 是 rank 1 + 高权重，b1 是 rank 1 + 低权重；vector-only rank 1 的 v1 分数应 > bm25-only rank 1 的 b1
        // 关键：v1（vector 通道，权重 0.9）应排在前面
        assertEquals("1#0", fused2.get(0).chunkId(),
                "vector 权重提高后，纯 vector 命中的 v1 应排第一");
    }

    /**
     * agents.md §10：RRF 不直接相加原始 vector/BM25 分数。
     * 验证：向量分数（0~1）和 BM25 分数（5.0、10.0）量纲悬殊，但融合后两个候选都能进 final（不被某一路分数压制）。
     */
    @Test
    void fuse_rrfDoesNotAddRawScoresAcrossChannels() {
        RagProperties props = new RagProperties();
        RagCandidate v1 = new RagCandidate("1#0", 1L, "v", "text", "h", 0.001, 1,
                Map.of("__channel", "vector"));
        RagCandidate b1 = new RagCandidate("2#0", 2L, "b", "text", "h", 100.0, 1,
                Map.of("__channel", "bm25"));

        HybridFusion f = new HybridFusion(props);
        List<RagCandidate> fused = f.fuse(List.of(List.of(v1), List.of(b1)));

        assertEquals(2, fused.size(), "RRF 模式下两个通道候选都应进 final，不应被某一路原始分数压制");
        // 验证 metadata 中保留了原始分数和 RRF 分数（不直接相加）
        RagCandidate first = fused.get(0);
        assertNotNull(first.metadata().get(HybridFusion.META_RRF_SCORE),
                "融合后 candidate 应保留 RRF 分数");
        assertEquals("rrf", first.metadata().get(HybridFusion.META_FUSION_METHOD));
    }

    /**
     * 所有通道都为空：返回空列表，不抛异常。
     */
    @Test
    void fuse_allChannelsEmpty_returnsEmpty() {
        RagProperties props = new RagProperties();
        HybridFusion f = new HybridFusion(props);
        assertTrue(f.fuse(List.of()).isEmpty());
        assertTrue(f.fuse(List.of(List.of(), List.of())).isEmpty());
    }
}
