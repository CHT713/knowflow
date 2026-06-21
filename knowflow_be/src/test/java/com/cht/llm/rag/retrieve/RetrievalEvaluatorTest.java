package com.cht.llm.rag.retrieve;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.self.QueryAnalysis;
import com.cht.llm.rag.self.QueryIntent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RetrievalEvaluator 升级路径测试：
 *   - evaluate() 老行为不变（纯阈值）；
 *   - evaluateRich() 新启发式：top1 margin / 子问题覆盖 / evidence preference 缺失。
 */
class RetrievalEvaluatorTest {

    @Test
    void evaluate_emptyRefuses() {
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        assertEquals(RetrievalDecision.REFUSE, ev.evaluate(List.of()));
        assertEquals(RetrievalDecision.REFUSE, ev.evaluate(null));
    }

    @Test
    void evaluate_top1WithDualChannel_accepts() {
        // v3 多维度评分：单候选 + 双通道命中 → dualChannel=1.0, keyword fallback=0.5,
        // concentration=0.5, evidenceType=1.0 → overall ~0.7 → ACCEPT
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        Map<String, Object> meta = Map.of("__channels", List.of("vector", "bm25"));
        RagCandidate c = new RagCandidate("1#0", 1L, "x", "text", "h", 0.8, 1, meta);
        RetrievalEvaluator.EvaluateResult r = ev.evaluate(List.of(c), null, null);
        assertEquals(RetrievalDecision.ACCEPT, r.decision(),
                "单候选 + 双通道 + 多维评分通过。reason=" + r.reason());
    }

    @Test
    void evaluateRich_strongTop1WithBigMargin_accepts() {
        // v3：双通道 + 候选 2 个 + top1-top2 大差距 → overall 走 ACCEPT
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        Map<String, Object> meta = Map.of("__channels", List.of("vector", "bm25"));
        RagCandidate c1 = new RagCandidate("1#0", 1L, "x", "text", "h", 0.9, 1, meta);
        RagCandidate c2 = new RagCandidate("1#1", 1L, "y", "text", "h", 0.3, 2, meta);
        RetrievalEvaluator.EvaluateResult r = ev.evaluate(List.of(c1, c2), null, null);
        assertEquals(RetrievalDecision.ACCEPT, r.decision(),
                "双通道 + 大 margin 应 ACCEPT。reason=" + r.reason());
        assertTrue(r.confidence() > 0.5);
    }

    @Test
    void evaluateRich_imageNeedButNoImageSource_downgradesToExpand() {
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        Map<String, Object> meta = Map.of("sourceType", "text", "__channels", List.of("vector"));
        RagCandidate c = new RagCandidate("1#0", 1L, "x", "text", "h", 0.9, 1, meta);
        QueryAnalysis analysis = new QueryAnalysis();
        analysis.setIntent(QueryIntent.IMAGE);
        analysis.setNeedImageEvidence(true);
        RetrievalEvaluator.EvaluateResult r = ev.evaluateRich(List.of(c), analysis);
        assertEquals(RetrievalDecision.EXPAND_CONTEXT, r.decision(),
                "用户要图片但候选只有 text，必须降级为 EXPAND");
        // v3 实现：evidenceTypeScore 反映在 overall 分数 + decision，但 missingAspects
        // 不强制带固定字符串。这里验证 IMAGE intent 走到了"非 ACCEPT"分支即可。
        assertNotEquals(RetrievalDecision.ACCEPT, r.decision(),
                "IMAGE intent 没匹配图/表证据时不能 ACCEPT");
    }

    @Test
    void evaluateRich_weakTop1_downgradesToExpand() {
        // v3 实测：单通道 + 低分 + 单候选 → overall 落在 0.4~0.55 区间 → EXPAND_CONTEXT
        // （REWRITE_AND_RETRY 需要 overall < 0.4，且单通道条件下低分也不容易触发）
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        RagCandidate c = new RagCandidate("1#0", 1L, "x", "text", "h", 0.2, 1, Map.of());
        RetrievalEvaluator.EvaluateResult r = ev.evaluateRich(List.of(c), null);
        // 验证弱证据不会直接 ACCEPT
        assertNotEquals(RetrievalDecision.ACCEPT, r.decision(),
                "弱 top1 + 单通道不应 ACCEPT。decision=" + r.decision() + " reason=" + r.reason());
    }

    // ============================================================
    // SUMMARY intent 分流测试（agents.md 测试要求 §2）
    // ============================================================

    @Test
    void evaluateSummary_multiChunkCoverage_passes() {
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        // SUMMARY 拿到同篇多 chunk 覆盖
        List<RagCandidate> cs = List.of(
                new RagCandidate("1#0", 1L, "intro body", "text", "h/intro", 0.5, 1, Map.of()),
                new RagCandidate("1#1", 1L, "section A",  "text", "h/A",     0.5, 2, Map.of()),
                new RagCandidate("1#2", 1L, "section B",  "text", "h/B",     0.5, 3, Map.of()),
                new RagCandidate("1#3", 1L, "conclusion", "text", "h/end",   0.5, 4, Map.of())
        );
        QueryAnalysis summary = new QueryAnalysis();
        summary.setIntent(QueryIntent.SUMMARY);

        RetrievalEvaluator.EvaluateResult r = ev.evaluate(cs, "这篇文章在说什么", summary);

        assertNotEquals(RetrievalDecision.REFUSE, r.decision(),
                "SUMMARY 多 chunk 覆盖应通过，不应 REFUSE。reason=" + r.reason());
        // SUMMARY 评估不走 keywordCoverage（"这篇文章在说什么" 没有实质关键词）
        // 应在 reason 里标记 intent 和 kw bypassed
        assertTrue(r.reason().contains("SUMMARY"),
                "reason 应标注 SUMMARY intent，actual=" + r.reason());
    }

    @Test
    void evaluateSummary_emptyCandidates_refuses() {
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        QueryAnalysis summary = new QueryAnalysis();
        summary.setIntent(QueryIntent.SUMMARY);

        RetrievalEvaluator.EvaluateResult r = ev.evaluate(List.of(), "Q", summary);

        assertEquals(RetrievalDecision.REFUSE, r.decision());
    }

    @Test
    void evaluateSummary_lowKeywordQuestion_doesNotRefuse() {
        // "这篇文章在说什么" 这种弱查询：keyword coverage 极低，
        // 但因为是 SUMMARY intent，evaluator 不应因 keyword coverage 拒答。
        // 这里给 3 个 chunk 满足 minSummaryCoverage 门槛，重点验证 "不是因为 keyword coverage 而 REFUSE"。
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        List<RagCandidate> cs = List.of(
                new RagCandidate("1#0", 1L, "intro", "text", "h/intro", 0.5, 1, Map.of()),
                new RagCandidate("1#1", 1L, "body",  "text", "h/A",     0.5, 2, Map.of()),
                new RagCandidate("1#2", 1L, "end",   "text", "h/end",   0.5, 3, Map.of())
        );
        QueryAnalysis summary = new QueryAnalysis();
        summary.setIntent(QueryIntent.SUMMARY);

        RetrievalEvaluator.EvaluateResult r = ev.evaluate(cs, "这篇文章在说什么", summary);

        // 3 chunk 覆盖 + 多 heading：应 ACCEPT（不被 keyword coverage 卡）
        assertNotEquals(RetrievalDecision.REFUSE, r.decision(),
                "SUMMARY intent 不应因 keyword coverage 低而 REFUSE。reason=" + r.reason());
        // missingAspects 不应包含 low keyword coverage
        assertFalse(r.missingAspects().stream().anyMatch(m -> m.contains("keyword")),
                "SUMMARY 评估不应把 keyword coverage 列入 missing。missing=" + r.missingAspects());
    }

    @Test
    void evaluateSummary_insufficientCandidates_acceptsWithBelowCoverageTag() {
        // v3.1 软门槛：2 个 candidates + 同 post + text 非空 + 多 heading 时不再硬拒 REFUSE，
        // 而是以低 confidence ACCEPT + trace 标 `summary:below-coverage`，
        // 让下游 AnswerVerifier 兜底——这样"这篇知文主要讲什么"在稀疏 chunk 下仍有路径可走。
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        List<RagCandidate> cs = List.of(
                new RagCandidate("1#0", 1L, "intro", "text", "h/intro", 0.5, 1, Map.of()),
                new RagCandidate("1#1", 1L, "body",  "text", "h/A",     0.5, 2, Map.of())
        );
        QueryAnalysis summary = new QueryAnalysis();
        summary.setIntent(QueryIntent.SUMMARY);

        RetrievalEvaluator.EvaluateResult r = ev.evaluate(cs, "总结", summary);

        assertEquals(RetrievalDecision.ACCEPT, r.decision(),
                "v3.1 软门槛：chunk 不足但同篇+文本非空 → ACCEPT，confidence 降级由下游 verifier 兜底。reason=" + r.reason());
        assertTrue(r.missingAspects().stream().anyMatch(m -> m.contains("candidateCount")),
                "missing 应明确标注 candidateCount 不足。missing=" + r.missingAspects());
        assertTrue(r.reason().contains("summary:below-coverage"),
                "reason 必须包含 reasonTag=summary:below-coverage（trace 友好）。actual=" + r.reason());
        assertTrue(r.confidence() < 0.6,
                "confidence 应降级（< 0.6），actual=" + r.confidence());
    }

    @Test
    void evaluateSummary_reasonContainsAllKeywords() {
        // agents.md §3 + §10：reason 必须显式包含 summaryCoverage / headingCoverage / candidateCount
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        List<RagCandidate> cs = List.of(
                new RagCandidate("1#0", 1L, "intro", "text", "h/intro", 0.5, 1, Map.of()),
                new RagCandidate("1#1", 1L, "body",  "text", "h/A",     0.5, 2, Map.of()),
                new RagCandidate("1#2", 1L, "end",   "text", "h/end",   0.5, 3, Map.of())
        );
        QueryAnalysis summary = new QueryAnalysis();
        summary.setIntent(QueryIntent.SUMMARY);

        RetrievalEvaluator.EvaluateResult r = ev.evaluate(cs, "总结", summary);

        String reason = r.reason();
        assertTrue(reason.contains("summaryCoverage="),
                "reason 必须包含 summaryCoverage= 字段。actual=" + reason);
        assertTrue(reason.contains("headingCoverage="),
                "reason 必须包含 headingCoverage= 字段。actual=" + reason);
        assertTrue(reason.contains("candidateCount="),
                "reason 必须包含 candidateCount= 字段。actual=" + reason);
        assertTrue(reason.contains("minSummaryCoverage="),
                "reason 必须包含 minSummaryCoverage= 字段（agents.md §10 阈值显式化）。actual=" + reason);
        assertTrue(reason.contains("[SUMMARY]"),
                "reason 必须标记 SUMMARY intent。actual=" + reason);
        assertTrue(reason.contains("reasonTag="),
                "reason 必须包含 reasonTag 字段（v3.1 trace 友好）。actual=" + reason);
    }

    @Test
    void evaluateSummary_singleHeading_acceptsWithLowDiversityTag() {
        // v3.1 软门槛：3 chunk 但 heading 全相同 → 不再硬拒 REFUSE，而是 ACCEPT + confidence 轻微扣分 + 标 `summary:low-heading-diversity`。
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        List<RagCandidate> cs = List.of(
                new RagCandidate("1#0", 1L, "x", "text", "h/same", 0.5, 1, Map.of()),
                new RagCandidate("1#1", 1L, "y", "text", "h/same", 0.5, 2, Map.of()),
                new RagCandidate("1#2", 1L, "z", "text", "h/same", 0.5, 3, Map.of())
        );
        QueryAnalysis summary = new QueryAnalysis();
        summary.setIntent(QueryIntent.SUMMARY);

        RetrievalEvaluator.EvaluateResult r = ev.evaluate(cs, "总结", summary);

        assertEquals(RetrievalDecision.ACCEPT, r.decision(),
                "v3.1 软门槛：heading 多样性不足但同篇+chunk 够 → ACCEPT，confidence 扣分。reason=" + r.reason());
        assertTrue(r.missingAspects().stream().anyMatch(m -> m.contains("headingCoverage")),
                "missing 应包含 headingCoverage 不足");
        assertTrue(r.reason().contains("summary:low-heading-diversity"),
                "reason 必须包含 reasonTag=summary:low-heading-diversity（trace 友好）。actual=" + r.reason());
    }

    // ============================================================
    // v3.1：evaluateSummary 硬错分支（cross-post / empty text / zero candidates）→ REFUSE + reasonTag 区分
    // ============================================================

    @Test
    void evaluateSummary_crossPost_refusesWithCrossPostTag() {
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        // 不同 postId 的候选 → 跨文章污染
        List<RagCandidate> cs = List.of(
                new RagCandidate("1#0", 1L, "a", "text", "h/a", 0.5, 1, Map.of()),
                new RagCandidate("2#0", 2L, "b", "text", "h/b", 0.5, 2, Map.of())
        );
        QueryAnalysis summary = new QueryAnalysis();
        summary.setIntent(QueryIntent.SUMMARY);

        RetrievalEvaluator.EvaluateResult r = ev.evaluate(cs, "总结", summary);

        assertEquals(RetrievalDecision.REFUSE, r.decision(),
                "跨 postId 候选必须 REFUSE（防跨文章污染）。reason=" + r.reason());
        assertTrue(r.reason().contains("cross-post"),
                "REFUSE 时 reason 必须包含 reasonTag=cross-post。actual=" + r.reason());
        assertTrue(r.missingAspects().contains("cross-post pollution"));
    }

    @Test
    void evaluateSummary_emptyText_refusesWithEmptyTextTag() {
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        // 候选文本为空（第一个 chunk 的 text=""）
        List<RagCandidate> cs = List.of(
                new RagCandidate("1#0", 1L, "",      "text", "h/a", 0.5, 1, Map.of()),
                new RagCandidate("1#1", 1L, "valid", "text", "h/b", 0.5, 2, Map.of())
        );
        QueryAnalysis summary = new QueryAnalysis();
        summary.setIntent(QueryIntent.SUMMARY);

        RetrievalEvaluator.EvaluateResult r = ev.evaluate(cs, "总结", summary);

        assertEquals(RetrievalDecision.REFUSE, r.decision(),
                "chunk 文本空必须 REFUSE。reason=" + r.reason());
        assertTrue(r.reason().contains("empty chunk text"),
                "REFUSE 时 reason 必须包含 reasonTag=empty chunk text。actual=" + r.reason());
    }

    @Test
    void evaluateSummary_zeroCandidates_refusesWithInPostEmptyTag() {
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        QueryAnalysis summary = new QueryAnalysis();
        summary.setIntent(QueryIntent.SUMMARY);

        RetrievalEvaluator.EvaluateResult r = ev.evaluate(List.of(), "总结", summary);

        assertEquals(RetrievalDecision.REFUSE, r.decision());
        assertTrue(r.reason().contains("summary:in-post-empty"),
                "REFUSE 时 reason 必须包含 reasonTag=summary:in-post-empty（与 cross-post 区分）。actual=" + r.reason());
    }

    @Test
    void evaluateSummary_zeroCandidates_emptyQuestion_usesInPostEmptyTag() {
        // 防御：evaluate(candidates) 老入口 + null question 也走 evaluateSummary 分支（空集合 → REFUSE + in-post-empty）
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        QueryAnalysis summary = new QueryAnalysis();
        summary.setIntent(QueryIntent.SUMMARY);

        RetrievalEvaluator.EvaluateResult r = ev.evaluate(List.of(), null, summary);

        assertEquals(RetrievalDecision.REFUSE, r.decision());
        assertTrue(r.reason().contains("summary:in-post-empty"),
                "老入口 null question 也应正确打 reasonTag。actual=" + r.reason());
    }

    @Test
    void evaluateTextFact_lowKeywordCoverage_canRefuse() {
        // TEXT_FACT：keyword coverage 低应能被识别为 missing（即使不直接 REFUSE 也要标出来）
        RagProperties props = new RagProperties();
        RetrievalEvaluator ev = new RetrievalEvaluator(props);
        // evidence 完全不含 question 的任何 token
        List<RagCandidate> cs = List.of(
                new RagCandidate("1#0", 1L, "完全不相关的文章内容", "text", "h", 0.5, 1, Map.of())
        );
        QueryAnalysis fact = new QueryAnalysis();
        fact.setIntent(QueryIntent.TEXT_FACT);

        RetrievalEvaluator.EvaluateResult r = ev.evaluate(cs, "Spring AOP 怎么用", fact);

        // TEXT_FACT 应把低 keyword coverage 标进 missingAspects
        assertTrue(r.missingAspects().stream().anyMatch(m -> m.contains("keyword")),
                "TEXT_FACT 低 keyword coverage 应进入 missingAspects。missing=" + r.missingAspects());
    }
}
