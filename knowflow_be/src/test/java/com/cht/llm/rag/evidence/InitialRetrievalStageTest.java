package com.cht.llm.rag.evidence;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.self.QueryAnalysis;
import com.cht.llm.rag.self.QueryIntent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * InitialRetrievalStage 测试（v3，按 agents.md §7 抽象边界 + 测试要求 §1）：
 *   1) SUMMARY intent → 调用 SummaryEvidenceSelector（同篇全文覆盖路径）
 *   2) GRAPH_GLOBAL intent → 同样委托 SummaryEvidenceSelector
 *   3) TEXT_FACT intent → 委托 FactEvidenceSelector（不再直接持有 retrieverService）
 *   4) IMAGE / CHAT intent → 委托 FactEvidenceSelector
 *   5) allInPost 为空 → 返回空 candidates 并 trace "summary:in-post-empty"
 *   6) FactEvidenceSelector 返回空 → trace "initial:no-candidates"
 *   7) rewrite.enabled = true → trace 标识走 multi-variant（agents.md §11 hybrid 策略）
 *   8) SUMMARY selector error → trace "summary:in-post-error"（区分 ES 错误 vs 真空）
 *   9) 防回归：SummaryEvidenceSelector 没有 implements EvidenceStage
 */
class InitialRetrievalStageTest {

    private FactEvidenceSelector factEvidenceSelector;
    private SummaryEvidenceSelector summarySelector;
    private RagProperties props;
    private InitialRetrievalStage stage;

    @BeforeEach
    void setup() {
        factEvidenceSelector = mock(FactEvidenceSelector.class);
        summarySelector = mock(SummaryEvidenceSelector.class);
        props = new RagProperties();
        props.getRewrite().setEnabled(false);
        props.getRerank().setEnabled(false);

        stage = new InitialRetrievalStage(factEvidenceSelector, summarySelector, props);
    }

    private QueryAnalysis analysisOf(QueryIntent intent) {
        QueryAnalysis a = new QueryAnalysis();
        a.setIntent(intent);
        a.setNeedRetrieval(true);
        a.setRewrittenQuery("Q");
        return a;
    }

    private RagCandidate cand(String id) {
        return new RagCandidate(id, 1L, "body-" + id, "text", "h/" + id, 0.5, 1, Map.of());
    }

    @Test
    void summaryIntent_delegatesToSummaryEvidenceSelector() {
        QueryAnalysis a = analysisOf(QueryIntent.SUMMARY);
        EvidenceContext ctx = EvidenceContext.init(1L, "这篇文章在说什么", a, 5);
        when(summarySelector.select(eq(1L), anyInt()))
                .thenReturn(SelectionResult.ok(List.of(cand("1#0"), cand("1#1"), cand("1#2"))));

        EvidenceContext out = stage.process(ctx);

        verify(summarySelector).select(eq(1L), anyInt());
        verifyNoInteractions(factEvidenceSelector);
        assertEquals(3, out.candidates().size());
        assertTrue(out.trace().stream().anyMatch(t -> t.startsWith("summary:in-post-coverage")),
                "SUMMARY non-empty result must trace 'summary:in-post-coverage'");
    }

    @Test
    void graphGlobalIntent_delegatesToSummaryEvidenceSelector() {
        QueryAnalysis a = analysisOf(QueryIntent.GRAPH_GLOBAL);
        EvidenceContext ctx = EvidenceContext.init(1L, "整篇文章主题关系", a, 5);
        when(summarySelector.select(eq(1L), anyInt()))
                .thenReturn(SelectionResult.ok(List.of(cand("1#0"), cand("1#1"))));

        EvidenceContext out = stage.process(ctx);

        verify(summarySelector).select(eq(1L), anyInt());
        verifyNoInteractions(factEvidenceSelector);
        assertEquals(2, out.candidates().size());
    }

    @Test
    void summaryIntent_emptyInPost_returnsEmptyCandidatesAndTrace() {
        QueryAnalysis a = analysisOf(QueryIntent.SUMMARY);
        EvidenceContext ctx = EvidenceContext.init(1L, "总结", a, 5);
        when(summarySelector.select(eq(1L), anyInt())).thenReturn(SelectionResult.ok(List.of()));

        EvidenceContext out = stage.process(ctx);

        verify(summarySelector).select(eq(1L), anyInt());
        assertTrue(out.candidates().isEmpty(), "empty evidence must return empty list for pipeline REFUSE");
        assertTrue(out.trace().stream().anyMatch(t -> "summary:in-post-empty".equals(t)),
                "empty result must trace exact 'summary:in-post-empty'");
    }

    @Test
    void summaryIntent_selectorError_returnsEmptyCandidatesAndErrorTrace() {
        QueryAnalysis a = analysisOf(QueryIntent.SUMMARY);
        EvidenceContext ctx = EvidenceContext.init(1L, "总结", a, 5);
        when(summarySelector.select(eq(1L), anyInt()))
                .thenReturn(SelectionResult.error("allInPost exception: ElasticsearchException"));

        EvidenceContext out = stage.process(ctx);

        verify(summarySelector).select(eq(1L), anyInt());
        assertTrue(out.candidates().isEmpty(), "error result must return empty list for pipeline REFUSE");
        assertTrue(out.trace().stream().anyMatch(t -> t.startsWith("summary:in-post-error")),
                "ES error must trace 'summary:in-post-error: ...' (区分 ES 错误 vs 真空). actual=" + out.trace());
        assertTrue(out.trace().stream().noneMatch(t -> "summary:in-post-empty".equals(t)),
                "ES error must NOT be mislabeled as empty (运维要区分)");
    }

    @Test
    void textFactIntent_delegatesToFactEvidenceSelector() {
        QueryAnalysis a = analysisOf(QueryIntent.TEXT_FACT);
        EvidenceContext ctx = EvidenceContext.init(1L, "什么是 AOP", a, 5);
        when(factEvidenceSelector.select(eq(1L), anyString(), eq(QueryIntent.TEXT_FACT), anyInt()))
                .thenReturn(List.of(cand("1#0"), cand("1#1")));

        EvidenceContext out = stage.process(ctx);

        verify(factEvidenceSelector).select(eq(1L), anyString(), eq(QueryIntent.TEXT_FACT), anyInt());
        verifyNoInteractions(summarySelector);
        assertTrue(out.trace().stream().anyMatch(t -> t.equals("initial:retrieve(rrf)")),
                "TEXT_FACT path must trace exact 'initial:retrieve(rrf)'");
        assertEquals(2, out.candidates().size());
    }

    @Test
    void imageIntent_delegatesToFactEvidenceSelector() {
        QueryAnalysis a = analysisOf(QueryIntent.IMAGE);
        EvidenceContext ctx = EvidenceContext.init(1L, "图里有什么", a, 5);
        when(factEvidenceSelector.select(eq(1L), anyString(), eq(QueryIntent.IMAGE), anyInt()))
                .thenReturn(List.of(cand("1#0")));

        EvidenceContext out = stage.process(ctx);

        verify(factEvidenceSelector).select(eq(1L), anyString(), eq(QueryIntent.IMAGE), anyInt());
        verifyNoInteractions(summarySelector);
        assertEquals(1, out.candidates().size());
    }

    @Test
    void chatIntent_delegatesToFactEvidenceSelector() {
        QueryAnalysis a = analysisOf(QueryIntent.CHAT);
        EvidenceContext ctx = EvidenceContext.init(1L, "你好", a, 5);
        when(factEvidenceSelector.select(eq(1L), anyString(), eq(QueryIntent.CHAT), anyInt()))
                .thenReturn(List.of(cand("1#0")));

        EvidenceContext out = stage.process(ctx);

        verify(factEvidenceSelector).select(eq(1L), anyString(), eq(QueryIntent.CHAT), anyInt());
        verifyNoInteractions(summarySelector);
        assertEquals(1, out.candidates().size());
    }

    @Test
    void nullIntent_defaultsToTextFactFactSelector() {
        QueryAnalysis a = new QueryAnalysis();
        EvidenceContext ctx = EvidenceContext.init(1L, "Q", a, 5);
        when(factEvidenceSelector.select(eq(1L), anyString(), eq(QueryIntent.TEXT_FACT), anyInt()))
                .thenReturn(List.of(cand("1#0")));

        EvidenceContext out = stage.process(ctx);

        verify(factEvidenceSelector).select(eq(1L), anyString(), eq(QueryIntent.TEXT_FACT), anyInt());
        verifyNoInteractions(summarySelector);
    }

    @Test
    void textFactIntent_emptySelectorResult_tracesNoCandidates() {
        QueryAnalysis a = analysisOf(QueryIntent.TEXT_FACT);
        EvidenceContext ctx = EvidenceContext.init(1L, "Q", a, 5);
        when(factEvidenceSelector.select(eq(1L), anyString(), any(), anyInt())).thenReturn(List.of());

        EvidenceContext out = stage.process(ctx);

        verify(factEvidenceSelector).select(eq(1L), anyString(), any(), anyInt());
        assertTrue(out.candidates().isEmpty());
        assertTrue(out.trace().stream().anyMatch(t -> "initial:no-candidates".equals(t)),
                "FactEvidenceSelector empty result must trace 'initial:no-candidates'");
    }

    @Test
    void rewriteEnabled_tracesMultiVariant() {
        QueryAnalysis a = analysisOf(QueryIntent.TEXT_FACT);
        EvidenceContext ctx = EvidenceContext.init(1L, "Q", a, 5);
        props.getRewrite().setEnabled(true);
        when(factEvidenceSelector.select(eq(1L), anyString(), any(), anyInt()))
                .thenReturn(List.of(cand("1#0")));

        EvidenceContext out = stage.process(ctx);

        assertTrue(out.trace().stream().anyMatch(t -> t.contains("multi-variant")),
                "rewrite.enabled=true must trace multi-variant path");
    }

    @Test
    void duplicateInitStage_evidencePipelineRejects() {
        assertFalse(EvidenceStage.class.isAssignableFrom(SummaryEvidenceSelector.class),
                "SummaryEvidenceSelector must NOT implements EvidenceStage to avoid duplicate appliesTo==INIT");
    }
}