package com.cht.llm.rag.evidence;

import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.retrieve.RetrievalDecision;
import com.cht.llm.rag.retrieve.RetrievalEvaluator;
import com.cht.llm.rag.self.QueryAnalysis;
import com.cht.llm.rag.self.QueryIntent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * EvidenceStateMachine 纯函数测试。
 *
 * 覆盖：
 *   1) INIT → EVAL_PENDING（InitialRetrievalStage 完成后必然要评估）
 *   2) EVAL_PENDING + ACCEPT → ACCEPTED
 *   3) EVAL_PENDING + EXPAND_CONTEXT（初次）→ EXPAND_PENDING
 *   4) EVAL_PENDING + REWRITE_AND_RETRY（初次）→ REWRITE_PENDING
 *   5) EVAL_PENDING + REFUSE → REFUSED
 *   6) 评估在 attempt>=1（重试/扩展后）：REWRITE 不循环，直接 REFUSED
 *   7) 评估在 attempt>=1：EXPAND 降级为 ACCEPTED（尽力答）
 *   8) REWRITE_PENDING → EVAL_PENDING
 *   9) EXPAND_PENDING → EVAL_PENDING
 */
class EvidenceStateMachineTest {

    private final EvidenceStateMachine sm = new EvidenceStateMachine();

    private EvidenceContext ctxWithEval(RetrievalDecision decision, int attempt) {
        QueryAnalysis a = new QueryAnalysis();
        a.setIntent(QueryIntent.TEXT_FACT);
        EvidenceContext ctx = EvidenceContext.init(1L, "Q", a, 5);
        // 模拟 candidates
        ctx = ctx.withCandidates(List.of(
                new RagCandidate("1#0", 1L, "text", "text", "h", 0.5, 1, Map.of())));
        // 模拟 attempt（每次 withEval +1）
        for (int i = 0; i < attempt; i++) {
            ctx = ctx.withEval(new RetrievalEvaluator.EvaluateResult(decision, 0.5, "mock", List.of()));
        }
        // 最后再写一次 eval（attempt 变成 attempt+1）
        ctx = ctx.withEval(new RetrievalEvaluator.EvaluateResult(decision, 0.5, "mock", List.of()));
        // 但我们想要的 attempt 是 attempt，所以清掉最后一次
        // 实际写法：直接构造
        return ctx;
    }

    private static EvidenceContext freshCtx() {
        QueryAnalysis a = new QueryAnalysis();
        a.setIntent(QueryIntent.TEXT_FACT);
        return EvidenceContext.init(1L, "Q", a, 5);
    }

    @Test
    void initGoesToEvalPending() {
        EvidenceContext ctx = freshCtx();
        assertEquals(EvidenceState.EVAL_PENDING, sm.nextState(EvidenceState.INIT, ctx));
    }

    @Test
    void firstAttemptAcceptGoesToAccepted() {
        EvidenceContext ctx = freshCtx().withEval(
                new RetrievalEvaluator.EvaluateResult(RetrievalDecision.ACCEPT, 0.8, "ok", List.of()));
        // attempt=1 表示"刚评估完成"
        assertEquals(EvidenceState.ACCEPTED, sm.nextState(EvidenceState.EVAL_PENDING, ctx));
    }

    @Test
    void firstAttemptExpandGoesToExpandPending() {
        EvidenceContext ctx = freshCtx().withEval(
                new RetrievalEvaluator.EvaluateResult(RetrievalDecision.EXPAND_CONTEXT, 0.5, "expand", List.of()));
        assertEquals(EvidenceState.EXPAND_PENDING, sm.nextState(EvidenceState.EVAL_PENDING, ctx));
    }

    @Test
    void firstAttemptRewriteGoesToRewritePending() {
        EvidenceContext ctx = freshCtx().withEval(
                new RetrievalEvaluator.EvaluateResult(RetrievalDecision.REWRITE_AND_RETRY, 0.3, "rewrite", List.of()));
        assertEquals(EvidenceState.REWRITE_PENDING, sm.nextState(EvidenceState.EVAL_PENDING, ctx));
    }

    @Test
    void firstAttemptRefuseGoesToRefused() {
        EvidenceContext ctx = freshCtx().withEval(
                new RetrievalEvaluator.EvaluateResult(RetrievalDecision.REFUSE, 0.0, "refuse", List.of()));
        assertEquals(EvidenceState.REFUSED, sm.nextState(EvidenceState.EVAL_PENDING, ctx));
    }

    /**
     * 防循环硬规则：第二次评估时（attempt>=1），REWRITE_AND_RETRY 直接 REFUSED，
     * EXPAND_CONTEXT 降级为 ACCEPTED（不再扩）。
     */
    @Test
    void secondAttemptRewriteDoesNotLoop() {
        // attempt=2: 已经做过两次评估
        QueryAnalysis a = new QueryAnalysis();
        a.setIntent(QueryIntent.TEXT_FACT);
        EvidenceContext ctx = EvidenceContext.init(1L, "Q", a, 5)
                .withCandidates(List.of(new RagCandidate("1#0", 1L, "text", "text", "h", 0.5, 1, Map.of())))
                .withEval(new RetrievalEvaluator.EvaluateResult(RetrievalDecision.REWRITE_AND_RETRY, 0.3, "1st", List.of()))
                .withEval(new RetrievalEvaluator.EvaluateResult(RetrievalDecision.REWRITE_AND_RETRY, 0.3, "2nd", List.of()));
        assertEquals(2, ctx.attempt());
        assertEquals(EvidenceState.REFUSED, sm.nextState(EvidenceState.EVAL_PENDING, ctx));
    }

    @Test
    void secondAttemptExpandDowngradesToAccepted() {
        QueryAnalysis a = new QueryAnalysis();
        a.setIntent(QueryIntent.TEXT_FACT);
        EvidenceContext ctx = EvidenceContext.init(1L, "Q", a, 5)
                .withCandidates(List.of(new RagCandidate("1#0", 1L, "text", "text", "h", 0.5, 1, Map.of())))
                .withEval(new RetrievalEvaluator.EvaluateResult(RetrievalDecision.EXPAND_CONTEXT, 0.5, "1st", List.of()))
                .withEval(new RetrievalEvaluator.EvaluateResult(RetrievalDecision.EXPAND_CONTEXT, 0.5, "2nd", List.of()));
        assertEquals(2, ctx.attempt());
        assertEquals(EvidenceState.ACCEPTED, sm.nextState(EvidenceState.EVAL_PENDING, ctx));
    }

    @Test
    void rewritePendingGoesBackToEvalPending() {
        EvidenceContext ctx = freshCtx();
        assertEquals(EvidenceState.EVAL_PENDING, sm.nextState(EvidenceState.REWRITE_PENDING, ctx));
    }

    @Test
    void expandedGoesBackToEvalPending() {
        EvidenceContext ctx = freshCtx();
        assertEquals(EvidenceState.EVAL_PENDING, sm.nextState(EvidenceState.EXPAND_PENDING, ctx));
    }

    @Test
    void acceptedAndRefusedAreTerminal() {
        assertTrue(sm.isTerminal(EvidenceState.ACCEPTED));
        assertTrue(sm.isTerminal(EvidenceState.REFUSED));
        assertTrue(!sm.isTerminal(EvidenceState.INIT));
        assertTrue(!sm.isTerminal(EvidenceState.EVAL_PENDING));
        assertTrue(!sm.isTerminal(EvidenceState.REWRITE_PENDING));
        assertTrue(!sm.isTerminal(EvidenceState.EXPAND_PENDING));
    }
}
