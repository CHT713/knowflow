package com.cht.llm.rag.retrieve;

import java.util.List;

/**
 * RagEvidenceWorkflow 的结果载体。
 *
 * candidates == null 表示最终决策是 REFUSE(没有可用证据),
 * 调用方(RagOrchestrator)据此决定"拒答"还是"进入生成"。
 *
 * trace 字段记录决策路径,便于排障 / 日志 / 面试展示:
 *   "initial:retrieve -> evaluate:ACCEPT"
 *   "initial:retrieve -> evaluate:REWRITE_AND_RETRY -> retry:rewrite -> evaluate:ACCEPT"
 *   "initial:retrieve -> evaluate:EXPAND_CONTEXT -> expand:3 -> evaluate:ACCEPT"
 *   "initial:retrieve -> evaluate:REWRITE_AND_RETRY -> retry:rewrite -> evaluate:REFUSE"
 */
public record RagEvidenceResult(
        List<RagCandidate> candidates,
        RetrievalDecision decision,
        double confidence,
        String reason,
        List<String> chunkIds,
        List<String> trace
) {
    public static RagEvidenceResult refuse(String reason, List<String> trace) {
        return new RagEvidenceResult(null, RetrievalDecision.REFUSE, 0.0, reason, List.of(), trace);
    }

    public boolean isRefuse() {
        return candidates == null || candidates.isEmpty();
    }
}
