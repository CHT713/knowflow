package com.cht.llm.rag.graph;

import com.cht.llm.rag.retrieve.RagCandidate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 当前真实实现：NoopGraphAdapter（轻量上下文扩展）。
 *
 * ============================================================
 * 改造（v2，按用户方案"限制上下文扩展"）：
 *   1) 只扩 prevChunkId / nextChunkId（邻接）
 *   2) 只扩同一 headingPath（同小节）
 *   3) 总共最多补 6 个（防止越扩越脏）
 *   4) 取消原"粗糙 4 字 n-gram 实体扩展"——太粗糙，召回噪音大于信号
 *   5) 扩展后按 position 排序，给 LLM 看文章原顺序
 *
 * 注：仍然拉同 postId 全量 chunk 入参（接口形态保留）；
 *     内部严格只挑"邻接 + 同标题"两类，避免噪音膨胀。
 * ============================================================
 */
@Slf4j
@Primary
@Component
@RequiredArgsConstructor
public class NoopGraphAdapter implements GraphAdapter {

    /** 扩展最多补几个 chunk（防止越扩越脏） */
    private static final int MAX_EXPANSION = 6;
    /** 邻接扩展最多取几个（prev + next 各最多几个） */
    private static final int MAX_ADJACENT_PER_SIDE = 2;

    private final com.cht.llm.rag.config.RagProperties props;

    @Override
    public List<RagCandidate> expand(List<RagCandidate> initial, List<RagCandidate> allInPost) {
        if (!props.getRetrieval().isEnableGraphExpand()) return initial;
        if (initial == null || initial.isEmpty()) return initial;
        if (allInPost == null || allInPost.isEmpty()) return initial;

        // 把全量按 chunkId 建索引（O(1) 查邻接 / 同标题）
        Map<String, RagCandidate> byId = new HashMap<>();
        Map<String, Integer> positionById = new HashMap<>();
        for (int i = 0; i < allInPost.size(); i++) {
            RagCandidate c = allInPost.get(i);
            byId.put(c.chunkId(), c);
            // metadata.position 优先，否则用 list 下标
            Object pos = (c.metadata() == null) ? null : c.metadata().get("position");
            if (pos != null) {
                try {
                    positionById.put(c.chunkId(), Integer.parseInt(String.valueOf(pos)));
                } catch (NumberFormatException ignored) {
                    positionById.put(c.chunkId(), i);
                }
            } else {
                positionById.put(c.chunkId(), i);
            }
        }

        Set<String> seen = new LinkedHashSet<>();
        for (RagCandidate c : initial) seen.add(c.chunkId());

        List<RagCandidate> merged = new ArrayList<>(initial);

        // === Step 1: 邻接扩展（prev / next） ===
        Set<String> needAdjacent = new LinkedHashSet<>();
        for (RagCandidate c : initial) {
            Map<String, Object> meta = c.metadata() == null ? Map.of() : c.metadata();
            String prev = asString(meta.get("prevChunkId"));
            String next = asString(meta.get("nextChunkId"));
            if (prev != null && !seen.contains(prev)) needAdjacent.add(prev);
            if (next != null && !seen.contains(next)) needAdjacent.add(next);
            if (needAdjacent.size() >= MAX_ADJACENT_PER_SIDE * 2) break;  // 邻接总共最多 4 个
        }
        for (String id : needAdjacent) {
            RagCandidate adj = byId.get(id);
            if (adj != null) {
                merged.add(adj.withScore(adj.score() * 0.8, 0));
                seen.add(id);
            }
        }

        // === Step 2: 同 headingPath 扩展 ===
        Set<String> targetHeadings = initial.stream()
                .map(RagCandidate::headingPath)
                .filter(h -> h != null && !h.isBlank())
                .collect(java.util.stream.Collectors.toSet());

        if (!targetHeadings.isEmpty()) {
            for (RagCandidate c : allInPost) {
                if (seen.contains(c.chunkId())) continue;
                if (targetHeadings.contains(c.headingPath())) {
                    merged.add(c.withScore(c.score() * 0.7, 0));
                    seen.add(c.chunkId());
                }
                if (merged.size() - initial.size() >= MAX_EXPANSION) break;  // 总扩展不超过 6 个
            }
        }

        // === Step 3: 按 position 排序，进入 prompt 前给 LLM 看文章原顺序 ===
        return merged.stream()
                .sorted(Comparator
                        .comparingInt((RagCandidate c) -> positionById.getOrDefault(c.chunkId(), Integer.MAX_VALUE))
                        .thenComparing(Comparator.comparingDouble(RagCandidate::score).reversed()))
                .limit(Math.max(props.getRetrieval().getFinalTopK(), merged.size()))
                .toList();
    }

    private static String asString(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
