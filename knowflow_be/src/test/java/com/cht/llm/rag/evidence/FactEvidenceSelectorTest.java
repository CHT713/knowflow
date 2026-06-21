package com.cht.llm.rag.evidence;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.rerank.RerankerDispatcher;
import com.cht.llm.rag.retrieve.MultiVariantRetriever;
import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.retrieve.RagRetrieverService;
import com.cht.llm.rag.rewrite.QueryRewriteService;
import com.cht.llm.rag.rewrite.RewriteVariant;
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
 * FactEvidenceSelector 测试（v1，对齐 agents.md §7 抽象边界）：
 *   - rewrite.enabled = false → 单路 RRF（RagRetrieverService）
 *   - rewrite.enabled = true  → 多路 rewrite（MultiVariantRetriever）
 *   - rerank 失败 fallback 原顺序（agents.md §12）
 *   - query 为空 / null → 返回空列表（Stage 走 initial:no-candidates）
 *   - rerank 总是被尝试调用（Dispatcher 内部自己判断 enabled）
 *   - FactEvidenceSelector 不被 SUMMARY 流程调用（路由边界）
 */
class FactEvidenceSelectorTest {

    private RagRetrieverService retrieverService;
    private QueryRewriteService rewriteService;
    private MultiVariantRetriever multiVariantRetriever;
    private RerankerDispatcher reranker;
    private RagProperties props;
    private FactEvidenceSelector selector;

    @BeforeEach
    void setup() {
        retrieverService = mock(RagRetrieverService.class);
        rewriteService = mock(QueryRewriteService.class);
        multiVariantRetriever = mock(MultiVariantRetriever.class);
        reranker = mock(RerankerDispatcher.class);
        props = new RagProperties();
        // 默认关闭 rewrite 和 rerank
        props.getRewrite().setEnabled(false);
        props.getRerank().setEnabled(false);

        selector = new FactEvidenceSelector(
                retrieverService, rewriteService, multiVariantRetriever, reranker, props);
    }

    private RagCandidate cand(String id) {
        return new RagCandidate(id, 1L, "body-" + id, "text", "h/" + id, 0.5, 1, Map.of());
    }

    // ============================================================
    // 1) rewrite 关 → 单路 RRF
    // ============================================================

    @Test
    void rewriteDisabled_usesSingleRrfRetriever() {
        RagCandidate c1 = cand("1#0"), c2 = cand("1#1");
        when(retrieverService.retrieve(eq(1L), anyString(), anyInt())).thenReturn(List.of(c1, c2));
        when(reranker.rerank(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));

        List<RagCandidate> out = selector.select(1L, "什么是 AOP", QueryIntent.TEXT_FACT, 5);

        verify(retrieverService).retrieve(eq(1L), anyString(), anyInt());
        verifyNoInteractions(rewriteService);
        verifyNoInteractions(multiVariantRetriever);
        verify(reranker).rerank(anyString(), any());
        assertEquals(2, out.size());
    }

    // ============================================================
    // 2) rewrite 开 → 多路 MultiVariantRetriever
    // ============================================================

    @Test
    void rewriteEnabled_usesMultiVariantRetriever() {
        props.getRewrite().setEnabled(true);
        List<RewriteVariant> variants = List.of(
                RewriteVariant.original("什么是 AOP"),
                RewriteVariant.multiQuery("AOP 概念解释")
        );
        when(rewriteService.expand(anyString())).thenReturn(variants);
        when(multiVariantRetriever.retrieve(eq(1L), eq(variants), eq(QueryIntent.TEXT_FACT), anyInt()))
                .thenReturn(List.of(cand("1#0"), cand("1#1"), cand("1#2")));
        when(reranker.rerank(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));

        List<RagCandidate> out = selector.select(1L, "什么是 AOP", QueryIntent.TEXT_FACT, 5);

        verify(rewriteService).expand(anyString());
        verify(multiVariantRetriever).retrieve(eq(1L), eq(variants), eq(QueryIntent.TEXT_FACT), anyInt());
        verifyNoInteractions(retrieverService); // 关键：rewrite 开时不能走单路
        assertEquals(3, out.size());
    }

    // ============================================================
    // 3) rerank 异常 → fallback 原候选（agents.md §12 防回归）
    // ============================================================

    @Test
    void rerankFails_fallbackToOriginalCandidates() {
        when(retrieverService.retrieve(eq(1L), anyString(), anyInt()))
                .thenReturn(List.of(cand("1#0"), cand("1#1")));
        when(reranker.rerank(anyString(), any()))
                .thenThrow(new RuntimeException("rerank service down"));

        List<RagCandidate> out = selector.select(1L, "Q", QueryIntent.TEXT_FACT, 5);

        // 异常被吞掉，返回原候选
        assertEquals(2, out.size());
        assertEquals("1#0", out.get(0).chunkId());
    }

    // ============================================================
    // 4) query 空 → 空列表（Stage 走 no-candidates）
    // ============================================================

    @Test
    void emptyQuery_returnsEmptyList() {
        List<RagCandidate> out = selector.select(1L, "", QueryIntent.TEXT_FACT, 5);
        assertTrue(out.isEmpty());
        verifyNoInteractions(retrieverService, rewriteService, multiVariantRetriever, reranker);
    }

    @Test
    void nullQuery_returnsEmptyList() {
        List<RagCandidate> out = selector.select(1L, null, QueryIntent.TEXT_FACT, 5);
        assertTrue(out.isEmpty());
    }

    // ============================================================
    // 5) retriever 返回空 → 空列表
    // ============================================================

    @Test
    void emptyRetrieverResult_returnsEmptyList() {
        when(retrieverService.retrieve(eq(1L), anyString(), anyInt())).thenReturn(List.of());

        List<RagCandidate> out = selector.select(1L, "Q", QueryIntent.TEXT_FACT, 5);
        assertTrue(out.isEmpty());
    }

    // ============================================================
    // 6) IMAGE intent 也走 FactEvidenceSelector（路由边界）
    // ============================================================

    @Test
    void imageIntent_usesFactSelector() {
        when(retrieverService.retrieve(eq(1L), anyString(), anyInt()))
                .thenReturn(List.of(cand("1#0")));
        when(reranker.rerank(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));

        List<RagCandidate> out = selector.select(1L, "图里有什么", QueryIntent.IMAGE, 5);

        verify(retrieverService).retrieve(eq(1L), anyString(), anyInt());
        assertEquals(1, out.size());
    }

    // ============================================================
    // 7) 防回归：FactEvidenceSelector 不被 SummaryEvidenceSelector 路径调用
    // ============================================================
    // （这条逻辑由 InitialRetrievalStageTest 覆盖，本测试只确认 FactEvidenceSelector 自身的契约）
    @Test
    void selectorIsStandalone_notBoundToSummary() {
        // 即使 intent=SUMMARY，FactEvidenceSelector 自身也不应该拒绝——是 Stage 负责路由
        when(retrieverService.retrieve(eq(1L), anyString(), anyInt())).thenReturn(List.of(cand("1#0")));
        when(reranker.rerank(anyString(), any())).thenAnswer(inv -> inv.getArgument(1));
        List<RagCandidate> out = selector.select(1L, "Q", QueryIntent.SUMMARY, 5);
        // Selector 自身不做路由判断，返回什么取决于它用的策略
        assertNotNull(out);
    }
}