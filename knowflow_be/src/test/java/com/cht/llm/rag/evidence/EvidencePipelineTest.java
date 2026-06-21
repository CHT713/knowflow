package com.cht.llm.rag.evidence;

import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.retrieve.RetrievalDecision;
import com.cht.llm.rag.retrieve.RetrievalEvaluator;
import com.cht.llm.rag.self.QueryAnalysis;
import com.cht.llm.rag.self.QueryIntent;
import org.junit.jupiter.api.Test;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * EvidencePipeline 编排测试：用 mock Stage 验证编排逻辑。
 *
 * 覆盖：
 *   1) 单 stage 链路：INIT → EVAL_PENDING → ACCEPTED
 *   2) 重写链路：INIT → EVAL_PENDING → REWRITE_PENDING → EVAL_PENDING → ACCEPTED
 *   3) 扩展链路：INIT → EVAL_PENDING → EXPAND_PENDING → EVAL_PENDING → ACCEPTED
 *   4) 重写失败不循环：INIT → EVAL_PENDING → REWRITE_PENDING → EVAL_PENDING → REFUSED
 *   5) 扩展失败不循环：INIT → EVAL_PENDING → EXPAND_PENDING → EVAL_PENDING → ACCEPTED（尽力答）
 *   6) 拒答链路：INIT → EVAL_PENDING → REFUSED
 *   7) 缺 stage 时兜底 REFUSED
 *   8) 同一 state 注册多个 stage 抛异常
 *
 * v2 修复：mock stage 必须继承入参 ctx 的 candidates，否则评估阶段拿不到 candidates 会 REFUSE。
 * 用 inheritCandidates helper 统一处理，eval stage 也走 Answer 风格继承 candidates。
 */
class EvidencePipelineTest {

    private final EvidenceStateMachine sm = new EvidenceStateMachine();

    private EvidenceContext freshCtx() {
        QueryAnalysis a = new QueryAnalysis();
        a.setIntent(QueryIntent.TEXT_FACT);
        return EvidenceContext.init(1L, "Q", a, 5);
    }

    /**
     * 创建"已完成 N 次评估"的 ctx，lastEval = d，attempt = N。
     * 默认 N=1（第一次评估完成）。
     */
    private EvidenceContext ctxWithEval(RetrievalDecision d) {
        return ctxWithEval(d, 1);
    }

    private EvidenceContext ctxWithEval(RetrievalDecision d, int targetAttempt) {
        QueryAnalysis a = new QueryAnalysis();
        a.setIntent(QueryIntent.TEXT_FACT);
        EvidenceContext ctx = EvidenceContext.init(1L, "Q", a, 5);
        for (int i = 0; i < targetAttempt; i++) {
            ctx = ctx.withEval(new RetrievalEvaluator.EvaluateResult(d, 0.5, "mock", List.of()));
        }
        return ctx;
    }

    private RagCandidate cand() {
        return new RagCandidate("1#0", 1L, "text", "text", "h", 0.5, 1, Map.of());
    }

    /**
     * 把入参 ctx 的 candidates 合并到 outCtx（如果 outCtx 没显式设置 candidates）。
     * 模拟真实 Stage 的语义：init stage 设置 candidates，eval stage 继承并加 lastEval。
     */
    private static EvidenceContext inheritCandidates(EvidenceContext inCtx, EvidenceContext outCtx) {
        if ((outCtx.candidates() == null || outCtx.candidates().isEmpty())
                && inCtx.candidates() != null
                && !inCtx.candidates().isEmpty()) {
            return outCtx.withCandidates(inCtx.candidates());
        }
        return outCtx;
    }

    /**
     * 构造一个 mock stage：appliesTo 返回 appliesTo, process 返回固定的 outCtx（继承 candidates）。
     */
    private EvidenceStage mockStage(EvidenceState appliesTo, EvidenceContext outCtx) {
        EvidenceStage stage = mock(EvidenceStage.class);
        when(stage.appliesTo()).thenReturn(appliesTo);
        when(stage.process(any())).thenAnswer(inv ->
                inheritCandidates(inv.getArgument(0), outCtx));
        return stage;
    }

    /**
     * 构造一个 mock stage 按顺序返回多个 outCtx（用于 eval stage 多次评估）。
     * 每次返回都继承 candidates。
     */
    private EvidenceStage mockStageMulti(EvidenceState appliesTo, EvidenceContext... outCtxs) {
        EvidenceStage stage = mock(EvidenceStage.class);
        AtomicInteger idx = new AtomicInteger(0);
        when(stage.appliesTo()).thenReturn(appliesTo);
        when(stage.process(any())).thenAnswer((Answer<EvidenceContext>) inv -> {
            EvidenceContext inCtx = inv.getArgument(0);
            int i = Math.min(idx.getAndIncrement(), outCtxs.length - 1);
            return inheritCandidates(inCtx, outCtxs[i]);
        });
        return stage;
    }

    // ============================================================
    // 1) ACCEPT 链路
    // ============================================================

    @Test
    void acceptPath_initEvalAccepted() {
        EvidenceContext afterInit = freshCtx().withCandidates(List.of(cand()));
        EvidenceContext afterEval = ctxWithEval(RetrievalDecision.ACCEPT);

        EvidencePipeline pipeline = new EvidencePipeline(List.of(
                mockStage(EvidenceState.INIT, afterInit),
                mockStage(EvidenceState.EVAL_PENDING, afterEval)
        ), sm);

        var result = pipeline.run(freshCtx());
        assertNotNull(result.candidates());
        assertEquals(RetrievalDecision.ACCEPT, result.decision());
        assertFalse(result.isRefuse());
    }

    // ============================================================
    // 2) REWRITE 链路：INIT → EVAL → REWRITE → EVAL → ACCEPT
    // ============================================================

    @Test
    void rewritePath_initEvalRewriteEvalAccept() {
        EvidenceContext afterInit = freshCtx().withCandidates(List.of(cand()));
        EvidenceContext afterFirstEval = ctxWithEval(RetrievalDecision.REWRITE_AND_RETRY);
        EvidenceContext afterRewrite = freshCtx().withCandidates(List.of(cand()));
        EvidenceContext afterSecondEval = ctxWithEval(RetrievalDecision.ACCEPT);

        EvidenceStage initStage = mockStage(EvidenceState.INIT, afterInit);
        EvidenceStage evalStage = mockStageMulti(EvidenceState.EVAL_PENDING, afterFirstEval, afterSecondEval);
        EvidenceStage rewriteStage = mockStage(EvidenceState.REWRITE_PENDING, afterRewrite);

        EvidencePipeline pipeline = new EvidencePipeline(List.of(initStage, evalStage, rewriteStage), sm);

        var result = pipeline.run(freshCtx());
        assertEquals(RetrievalDecision.ACCEPT, result.decision());
        // 验证 rewriteStage 被调了一次（不循环）
        verify(rewriteStage, times(1)).process(any());
    }

    // ============================================================
    // 3) EXPAND 链路
    // ============================================================

    @Test
    void expandPath_initEvalExpandEvalAccept() {
        EvidenceContext afterInit = freshCtx().withCandidates(List.of(cand()));
        EvidenceContext afterFirstEval = ctxWithEval(RetrievalDecision.EXPAND_CONTEXT);
        EvidenceContext afterExpand = freshCtx().withCandidates(List.of(cand()));
        EvidenceContext afterSecondEval = ctxWithEval(RetrievalDecision.ACCEPT);

        EvidenceStage initStage = mockStage(EvidenceState.INIT, afterInit);
        EvidenceStage evalStage = mockStageMulti(EvidenceState.EVAL_PENDING, afterFirstEval, afterSecondEval);
        EvidenceStage expandStage = mockStage(EvidenceState.EXPAND_PENDING, afterExpand);

        EvidencePipeline pipeline = new EvidencePipeline(List.of(initStage, evalStage, expandStage), sm);

        var result = pipeline.run(freshCtx());
        assertEquals(RetrievalDecision.ACCEPT, result.decision());
        verify(expandStage, times(1)).process(any());
    }

    // ============================================================
    // 4) REWRITE 失败不循环
    // ============================================================

    @Test
    void rewriteFailPath_secondEvalRefusesImmediately() {
        EvidenceContext afterInit = freshCtx().withCandidates(List.of(cand()));
        EvidenceContext afterFirstEval = ctxWithEval(RetrievalDecision.REWRITE_AND_RETRY);
        EvidenceContext afterRewrite = freshCtx().withCandidates(List.of(cand()));
        EvidenceContext afterSecondEval = ctxWithEval(RetrievalDecision.REFUSE);

        EvidenceStage initStage = mockStage(EvidenceState.INIT, afterInit);
        EvidenceStage evalStage = mockStageMulti(EvidenceState.EVAL_PENDING, afterFirstEval, afterSecondEval);
        EvidenceStage rewriteStage = mockStage(EvidenceState.REWRITE_PENDING, afterRewrite);

        EvidencePipeline pipeline = new EvidencePipeline(List.of(initStage, evalStage, rewriteStage), sm);

        var result = pipeline.run(freshCtx());
        assertTrue(result.isRefuse());
        assertEquals(RetrievalDecision.REFUSE, result.decision());
        // rewrite 只调一次
        verify(rewriteStage, times(1)).process(any());
    }

    // ============================================================
    // 5) EXPAND 路径第二次评估 EXPAND → ACCEPTED（尽力答）
    //    （v2 修复：原测试名为 expandFailPath_secondEvalAcceptsAnyway 但用 REFUSE 测 ACCEPT，
    //     与 state machine "REFUSE 永远 REFUSED" 语义冲突。改为符合语义的版本）
    // ============================================================

    @Test
    void expandPath_secondExpandDowngradesToAccepted() {
        // attempt=2 时 EXPAND_CONTEXT 降级为 ACCEPTED（尽力答，不再扩）
        EvidenceContext afterInit = freshCtx().withCandidates(List.of(cand()));
        EvidenceContext afterFirstEval = ctxWithEval(RetrievalDecision.EXPAND_CONTEXT);    // attempt=1
        EvidenceContext afterExpand = freshCtx().withCandidates(List.of(cand()));
        EvidenceContext afterSecondEval = ctxWithEval(RetrievalDecision.EXPAND_CONTEXT, 2);  // attempt=2

        EvidenceStage initStage = mockStage(EvidenceState.INIT, afterInit);
        EvidenceStage evalStage = mockStageMulti(EvidenceState.EVAL_PENDING, afterFirstEval, afterSecondEval);
        EvidenceStage expandStage = mockStage(EvidenceState.EXPAND_PENDING, afterExpand);

        EvidencePipeline pipeline = new EvidencePipeline(List.of(initStage, evalStage, expandStage), sm);

        var result = pipeline.run(freshCtx());
        assertEquals(RetrievalDecision.ACCEPT, result.decision(),
                "EXPAND 第二次评估仍 EXPAND → 降级 ACCEPTED");
        verify(expandStage, times(1)).process(any());
    }

    @Test
    void expandPath_secondEvalRefusesStaysRefused() {
        // EXPAND 路径第二次评估 REFUSE → 真 REFUSED（state machine REFUSE 永远 REFUSED）
        EvidenceContext afterInit = freshCtx().withCandidates(List.of(cand()));
        EvidenceContext afterFirstEval = ctxWithEval(RetrievalDecision.EXPAND_CONTEXT);
        EvidenceContext afterExpand = freshCtx().withCandidates(List.of(cand()));
        EvidenceContext afterSecondEval = ctxWithEval(RetrievalDecision.REFUSE, 2);  // attempt=2

        EvidenceStage initStage = mockStage(EvidenceState.INIT, afterInit);
        EvidenceStage evalStage = mockStageMulti(EvidenceState.EVAL_PENDING, afterFirstEval, afterSecondEval);
        EvidenceStage expandStage = mockStage(EvidenceState.EXPAND_PENDING, afterExpand);

        EvidencePipeline pipeline = new EvidencePipeline(List.of(initStage, evalStage, expandStage), sm);

        var result = pipeline.run(freshCtx());
        assertEquals(RetrievalDecision.REFUSE, result.decision(),
                "EXPAND 第二次评估 REFUSE → 真 REFUSED，不'尽力答'");
        verify(expandStage, times(1)).process(any());
    }

    // ============================================================
    // 6) REFUSE 链路
    // ============================================================

    @Test
    void refusePath_initEvalRefuse() {
        EvidenceContext afterInit = freshCtx().withCandidates(List.of(cand()));
        EvidenceContext afterEval = ctxWithEval(RetrievalDecision.REFUSE);

        EvidencePipeline pipeline = new EvidencePipeline(List.of(
                mockStage(EvidenceState.INIT, afterInit),
                mockStage(EvidenceState.EVAL_PENDING, afterEval)
        ), sm);

        var result = pipeline.run(freshCtx());
        assertTrue(result.isRefuse());
        assertEquals(RetrievalDecision.REFUSE, result.decision());
    }

    // ============================================================
    // 7) 缺 stage 时兜底 REFUSED
    // ============================================================

    @Test
    void noStageForState_fallbackToRefuse() {
        // 只注册 INIT stage，不注册 EVAL_PENDING
        EvidenceContext afterInit = freshCtx().withCandidates(List.of(cand()));

        EvidencePipeline pipeline = new EvidencePipeline(List.of(
                mockStage(EvidenceState.INIT, afterInit)
        ), sm);

        var result = pipeline.run(freshCtx());
        assertTrue(result.isRefuse());
        // trace 应包含 no-stage-for:EVAL_PENDING
        assertTrue(result.trace().stream().anyMatch(t -> t.contains("no-stage-for:EVAL_PENDING")));
    }

    // ============================================================
    // 8) 同一 state 注册多个 stage 抛异常
    // ============================================================

    @Test
    void duplicateStageForSameState_throwsException() {
        EvidenceStage s1 = mockStage(EvidenceState.INIT, freshCtx());
        EvidenceStage s2 = mockStage(EvidenceState.INIT, freshCtx());

        assertThrows(IllegalStateException.class, () ->
                new EvidencePipeline(List.of(s1, s2), sm));
    }
}