package com.cht.llm.rag.retrieve;

import com.cht.llm.rag.config.RagProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 多通道融合器（CRAG 的召回部分）。
 *
 * 融合方式由 RagProperties 配置：
 *   - rrf:    Reciprocal Rank Fusion，rank 越靠前贡献越大，公式 1/(k+rank)
 *   - weighted: 对两路分数做加权求和（需要两路分数量纲一致，所以是归一化后加权）
 *
 * 融合后再按 finalTopK 截断。
 *
 * ============================================================
 * 改造（v2，按用户方案）：
 *   给每个候选补 metadata，让 RetrievalEvaluator 能判断"多路共同支持"还是"单路偶然命中"：
 *     - __channels         : Set<String>     命中了哪些通道（如 {"vector","bm25"} 表示双路命中）
 *     - __vector_score     : Double          原始向量分数（来自 VectorRetriever）
 *     - __bm25_score       : Double          原始 BM25 分数（来自 Bm25Retriever，未命中该路则不存在）
 *     - __rrf_score        : Double          RRF 融合后的分数
 *     - __fusion_method    : "rrf" | "weighted"
 * ============================================================
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class HybridFusion {

    /** metadata key：候选命中的通道集合 */
    public static final String META_CHANNELS = "__channels";
    /** metadata key：原始向量分数 */
    public static final String META_VECTOR_SCORE = "__vector_score";
    /** metadata key：原始 BM25 分数 */
    public static final String META_BM25_SCORE = "__bm25_score";
    /** metadata key：RRF 融合分数（最终 score 字段就是这个） */
    public static final String META_RRF_SCORE = "__rrf_score";
    /** metadata key：融合方法 */
    public static final String META_FUSION_METHOD = "__fusion_method";

    private final RagProperties props;

    public List<RagCandidate> fuse(List<List<RagCandidate>> channels) {
        String method = props.getRetrieval().getFusionMethod();
        if ("weighted".equalsIgnoreCase(method)) {
            return fuseWeighted(channels);
        }
        return fuseRrf(channels);
    }

    private List<RagCandidate> fuseRrf(List<List<RagCandidate>> channels) {
        int k = Math.max(1, props.getRetrieval().getRrfK());
        double vw = props.getRetrieval().getVectorWeight();
        double bw = props.getRetrieval().getBm25Weight();

        // chunkId -> RRF 累积分
        Map<String, Double> fused = new HashMap<>();
        // chunkId -> 原始 candidate（保留第一路遇到的版本）
        Map<String, RagCandidate> pick = new LinkedHashMap<>();
        // chunkId -> 通道 -> 原始分数（记录每路该 chunk 的原始 score）
        Map<String, Map<String, Double>> originalByChannel = new HashMap<>();
        // chunkId -> 命中通道集合
        Map<String, Set<String>> channelsHit = new HashMap<>();

        for (List<RagCandidate> list : channels) {
            if (list == null || list.isEmpty()) continue;
            String ch = inferChannel(list);
            double channelWeight = "bm25".equals(ch) ? bw : vw;
            for (int rank = 0; rank < list.size(); rank++) {
                RagCandidate c = list.get(rank);
                double add = channelWeight * (1.0 / (k + rank + 1));
                fused.merge(c.chunkId(), add, Double::sum);
                pick.putIfAbsent(c.chunkId(), c);
                originalByChannel
                        .computeIfAbsent(c.chunkId(), x -> new HashMap<>())
                        .put(ch, c.score());
                channelsHit
                        .computeIfAbsent(c.chunkId(), x -> new LinkedHashSet<>())
                        .add(ch);
            }
        }

        int finalK = props.getRetrieval().getFinalTopK();

        // 按 RRF 分排序截 topK
        List<Map.Entry<String, Double>> sorted = fused.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(finalK)
                .toList();

        List<RagCandidate> out = new ArrayList<>(sorted.size());
        int rank = 1;
        for (Map.Entry<String, Double> e : sorted) {
            String id = e.getKey();
            RagCandidate orig = pick.get(id);
            double rrfScore = e.getValue();
            RagCandidate enriched = enrichMetadata(orig, channelsHit.getOrDefault(id, Set.of()),
                    originalByChannel.getOrDefault(id, Map.of()), rrfScore, "rrf", rank);
            out.add(enriched);
            rank++;
        }
        return out;
    }

    private List<RagCandidate> fuseWeighted(List<List<RagCandidate>> channels) {
        double vw = props.getRetrieval().getVectorWeight();
        double bw = props.getRetrieval().getBm25Weight();

        // 先算每路最大分做归一化
        Map<String, Double> maxByCh = new HashMap<>();
        Map<String, String> channelByList = new HashMap<>();  // list identity -> channel name
        for (List<RagCandidate> list : channels) {
            if (list == null || list.isEmpty()) continue;
            String ch = inferChannel(list);
            channelByList.put(System.identityHashCode(list) + "", ch);
            double max = list.stream().mapToDouble(RagCandidate::score).max().orElse(1.0);
            maxByCh.put(ch, Math.max(max, 1e-6));
        }

        Map<String, Double> fused = new HashMap<>();
        Map<String, RagCandidate> pick = new LinkedHashMap<>();
        Map<String, Map<String, Double>> originalByChannel = new HashMap<>();
        Map<String, Set<String>> channelsHit = new HashMap<>();

        for (List<RagCandidate> list : channels) {
            if (list == null || list.isEmpty()) continue;
            String ch = inferChannel(list);
            double max = maxByCh.getOrDefault(ch, 1.0);
            double w = "bm25".equals(ch) ? bw : vw;
            for (RagCandidate c : list) {
                double add = w * (c.score() / max);
                fused.merge(c.chunkId(), add, Double::sum);
                pick.putIfAbsent(c.chunkId(), c);
                originalByChannel
                        .computeIfAbsent(c.chunkId(), x -> new HashMap<>())
                        .put(ch, c.score());
                channelsHit
                        .computeIfAbsent(c.chunkId(), x -> new LinkedHashSet<>())
                        .add(ch);
            }
        }

        int finalK = props.getRetrieval().getFinalTopK();
        List<Map.Entry<String, Double>> sorted = fused.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(finalK)
                .toList();

        List<RagCandidate> out = new ArrayList<>(sorted.size());
        int rank = 1;
        for (Map.Entry<String, Double> e : sorted) {
            String id = e.getKey();
            RagCandidate orig = pick.get(id);
            RagCandidate enriched = enrichMetadata(orig, channelsHit.getOrDefault(id, Set.of()),
                    originalByChannel.getOrDefault(id, Map.of()), e.getValue(), "weighted", rank);
            out.add(enriched);
            rank++;
        }
        return out;
    }

    /**
     * 给 candidate 补 metadata：命中通道、原始分数、RRF 分数、融合方法。
     */
    private RagCandidate enrichMetadata(RagCandidate orig,
                                       Set<String> channels,
                                       Map<String, Double> originalScores,
                                       double rrfScore,
                                       String fusionMethod,
                                       int rank) {
        Map<String, Object> meta = orig.metadata() == null
                ? new HashMap<>()
                : new HashMap<>(orig.metadata());
        meta.put(META_CHANNELS, channels);
        if (originalScores.containsKey("vector")) {
            meta.put(META_VECTOR_SCORE, originalScores.get("vector"));
        }
        if (originalScores.containsKey("bm25")) {
            meta.put(META_BM25_SCORE, originalScores.get("bm25"));
        }
        meta.put(META_RRF_SCORE, rrfScore);
        meta.put(META_FUSION_METHOD, fusionMethod);
        return new RagCandidate(
                orig.chunkId(),
                orig.postId(),
                orig.text(),
                orig.sourceType(),
                orig.headingPath(),
                rrfScore,
                rank,
                meta
        );
    }

    /**
     * 推断通道名：优先读 metadata.__channel；兜底用 score > 1.5 判 BM25。
     */
    private static String inferChannel(List<RagCandidate> list) {
        if (list == null || list.isEmpty()) return "vector";
        Object marker = list.get(0).metadata() == null ? null : list.get(0).metadata().get("__channel");
        if (marker != null) return String.valueOf(marker);
        return list.get(0).score() > 1.5 ? "bm25" : "vector";
    }
}
