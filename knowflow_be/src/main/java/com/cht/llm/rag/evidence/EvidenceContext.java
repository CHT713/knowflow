package com.cht.llm.rag.evidence;

import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.retrieve.RagEvidenceResult;
import com.cht.llm.rag.retrieve.RetrievalDecision;
import com.cht.llm.rag.retrieve.RetrievalEvaluator;
import com.cht.llm.rag.self.QueryAnalysis;

import java.util.ArrayList;
import java.util.List;

/**
 * 证据链路上下文：immutable record，所有字段不可变。
 *
 * 设计原则：
 *   1. 不可变 → 无副作用，线程安全
 *   2. withX 方法 → 函数式更新，每个 stage 返回新 ctx
 *   3. 链式 appendTrace → 完整记录决策路径，便于排障 / 面试展示
 *
 * 字段语义：
 *   - postId / question / analysis / topK: 入口参数，贯穿整个链路
 *   - candidates: 当前召回的候选（重检索 / 扩展后会更新）
 *   - lastEval: 最近一次评估结果（驱动状态机转移）
 *   - attempt: 第几轮评估（0=初次，1=重试/扩展后）
 *   - trace: 决策路径日志
 */
public record EvidenceContext(
        long postId,
        String question,
        QueryAnalysis analysis,
        int topK,
        List<RagCandidate> candidates,
        RetrievalEvaluator.EvaluateResult lastEval,
        int attempt,
        List<String> trace
) {

    public static EvidenceContext init(long postId, String question, QueryAnalysis analysis, int topK) {
        return new EvidenceContext(postId, question, analysis, topK,
                List.of(), null, 0, new ArrayList<>(List.of("INIT")));
    }

    public EvidenceContext withCandidates(List<RagCandidate> candidates) {
        return new EvidenceContext(postId, question, analysis, topK,
                candidates == null ? List.of() : List.copyOf(candidates),
                lastEval, attempt, trace);
    }

    public EvidenceContext withEval(RetrievalEvaluator.EvaluateResult eval) {
        return new EvidenceContext(postId, question, analysis, topK,
                candidates, eval, attempt + 1, trace);
    }

    public EvidenceContext appendTrace(String step) {
        List<String> next = new ArrayList<>(trace);
        next.add(step);
        return new EvidenceContext(postId, question, analysis, topK,
                candidates, lastEval, attempt, next);
    }

    /**
     * 终态化：根据当前 decision + candidates 构造 RagEvidenceResult。
     * 用于 Pipeline 检测到终态（ACCEPTED/REFUSED）时构造对外结果。
     */
    public RagEvidenceResult toResult() {
        RetrievalDecision d = lastEval == null ? RetrievalDecision.REFUSE : lastEval.decision();
        return toResultInternal(d);
    }

    /**
     * 终态化（推荐）：使用 state machine 的 final state 作为 decision。
     *
     * 关键差异：state machine 可能把 EXPAND_CONTEXT 降级为 ACCEPTED（attempt>=2 时），
     * 此时 ctx.lastEval.decision() 仍是 EXPAND_CONTEXT，但 final state 已经是 ACCEPTED。
     * 必须用 final state 才能反映"实际决定"。
     */
    public RagEvidenceResult toResult(EvidenceState finalState) {
        RetrievalDecision d;
        if (finalState == EvidenceState.ACCEPTED) {
            d = RetrievalDecision.ACCEPT;
        } else if (finalState == EvidenceState.REFUSED) {
            d = RetrievalDecision.REFUSE;
        } else {
            // 非终态（不应该到这，pipeline 会兜底）
            d = lastEval == null ? RetrievalDecision.REFUSE : lastEval.decision();
        }
        return toResultInternal(d);
    }

    private RagEvidenceResult toResultInternal(RetrievalDecision d) {
        if (d == RetrievalDecision.REFUSE || candidates == null || candidates.isEmpty()) {
            return RagEvidenceResult.refuse(
                    lastEval == null ? "no evaluation" : lastEval.reason(),
                    trace);
        }
        List<String> chunkIds = candidates.stream().map(RagCandidate::chunkId).toList();
        return new RagEvidenceResult(candidates, d,
                lastEval.confidence(), lastEval.reason(), chunkIds, trace);
    }
}
