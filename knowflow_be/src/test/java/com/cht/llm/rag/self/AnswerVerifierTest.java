package com.cht.llm.rag.self;

import com.cht.llm.LlmProviderRouter;
import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.retrieve.RagCandidate;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * AnswerVerifier 测试（v2 边界）：
 *   - LLM 不再输出 [chunkId=...] 标记，verifier 不再从答案文本抽 chunkId
 *   - 改用 lexical 命中 evidence 子串比例 + 答案空/evidence 空两个硬护栏
 *   - SUMMARY 路径额外要求 lexical 命中 ≥ 2 个不同 evidence chunk
 *   - citations 入参是 evidence 候选的 chunkId 列表（来自 RagOrchestrator）
 */
class AnswerVerifierTest {

    private RagProperties defaultProps() {
        RagProperties props = new RagProperties();
        // 默认 minAnswerSupportScore = 0.6
        return props;
    }

    private AnswerVerifier newVerifier(RagProperties props) {
        return new AnswerVerifier(props, mock(LlmProviderRouter.class));
    }

    private RagCandidate c(String id, String text) {
        return new RagCandidate(id, 1L, text, "text", "h/" + id, 0.8, 1, Map.of());
    }

    private QueryAnalysis analysisOf(QueryIntent intent) {
        QueryAnalysis a = new QueryAnalysis();
        a.setIntent(intent);
        a.setNeedRetrieval(true);
        return a;
    }

    // ============================================================
    // TEXT_FACT（v2 行为：lexical 命中 + 答案非空 + evidence 非空）
    // ============================================================

    @Test
    void emptyAnswerShouldFail() {
        AnswerVerifier v = newVerifier(defaultProps());
        AnswerVerifier.VerifyResult r = v.verify("",
                List.of(c("1#0", "HashMap 解决冲突用拉链法。")),
                null,
                List.of("1#0"));
        assertFalse(r.isValid());
        assertEquals("空答案", r.getReason());
    }

    @Test
    void noEvidenceShouldFail() {
        AnswerVerifier v = newVerifier(defaultProps());
        AnswerVerifier.VerifyResult r = v.verify("HashMap 解决冲突用拉链法。",
                List.of(),
                null,
                List.of());
        assertFalse(r.isValid());
        assertEquals("没有证据", r.getReason());
    }

    @Test
    void answerWithStrongLexicalSupportShouldPass() {
        // v2 行为：答案与 evidence 文本 lexical 命中 → 通过
        RagProperties props = defaultProps();
        AnswerVerifier v = newVerifier(props);
        RagCandidate ev = c("1#0", "HashMap 解决冲突用拉链法。");
        AnswerVerifier.VerifyResult r = v.verify(
                "HashMap 解决冲突用拉链法。",
                List.of(ev),
                null,
                List.of("1#0"));
        assertTrue(r.isValid(), "reason=" + r.getReason());
    }

    @Test
    void answerWithWeakLexicalSupportShouldFailByThreshold() {
        // v2 行为：答案与 evidence 文本 lexical 命中比例低 → 低于 minAnswerSupportScore → 拒
        RagProperties props = defaultProps();
        props.getQuality().setMinAnswerSupportScore(0.6);
        AnswerVerifier v = newVerifier(props);
        RagCandidate ev = c("1#0", "HashMap 解决冲突用拉链法。");
        // 答案完全是另一主题（不出现"HashMap 解决冲突用拉链法"）
        String answer = "这是一段完全不沾 evidence 内容的答案文本。";
        AnswerVerifier.VerifyResult r = v.verify(answer, List.of(ev), null, List.of("1#0"));
        assertFalse(r.isValid(), "TEXT_FACT 低 lexical 应被 minAnswer-support-score 卡住。reason=" + r.getReason());
    }

    // ============================================================
    // SUMMARY intent（v2 行为：lexical 命中 ≥ 2 个不同 evidence chunk）
    // ============================================================

    @Test
    void summary_coversTwoChunksPasses() {
        // v2 行为：答案 lexical 命中 2 个不同 evidence chunk → 通过
        AnswerVerifier v = newVerifier(defaultProps());
        String answer = "这篇文章讲了 HashMap 解决冲突用拉链法，以及 TreeMap 的红黑树实现。";
        AnswerVerifier.VerifyResult r = v.verify(answer,
                List.of(
                        c("1#0", "HashMap 解决冲突用拉链法。"),
                        c("1#1", "TreeMap 使用红黑树实现排序。")),
                analysisOf(QueryIntent.SUMMARY),
                List.of("1#0", "1#1"));
        assertTrue(r.isValid(), "SUMMARY 答案命中 2 个不同 chunk 应通过。reason=" + r.getReason());
    }

    @Test
    void summary_coversOnlyOneChunkFails() {
        // v2 行为：答案只命中 1 个 evidence chunk → 拒（防"全文主旨是 X"单点假摘要）
        AnswerVerifier v = newVerifier(defaultProps());
        String answer = "这篇文章讲了 HashMap 解决冲突用拉链法。";
        AnswerVerifier.VerifyResult r = v.verify(answer,
                List.of(
                        c("1#0", "HashMap 解决冲突用拉链法。"),
                        c("1#1", "TreeMap 使用红黑树实现排序。")),
                analysisOf(QueryIntent.SUMMARY),
                List.of("1#0", "1#1"));
        assertFalse(r.isValid(), "SUMMARY 答案只命中 1 个 chunk 应被拒。reason=" + r.getReason());
    }

    @Test
    void summary_noCoverageFails() {
        // v2 行为：答案完全没命中 evidence → 拒
        AnswerVerifier v = newVerifier(defaultProps());
        String answer = "这篇文章讲了完全不沾 evidence 的内容。";
        AnswerVerifier.VerifyResult r = v.verify(answer,
                List.of(
                        c("1#0", "HashMap 解决冲突用拉链法。"),
                        c("1#1", "TreeMap 使用红黑树实现排序。")),
                analysisOf(QueryIntent.SUMMARY),
                List.of("1#0", "1#1"));
        assertFalse(r.isValid());
        assertTrue(r.getReason().contains("SUMMARY"),
                "reason 应明确是 SUMMARY 拒绝。reason=" + r.getReason());
    }

    @Test
    void summary_noEvidenceFails() {
        AnswerVerifier v = newVerifier(defaultProps());
        String answer = "这篇文章讲了 A 和 B。";
        AnswerVerifier.VerifyResult r = v.verify(answer,
                List.of(),
                analysisOf(QueryIntent.SUMMARY),
                List.of());
        assertFalse(r.isValid());
        assertEquals("没有证据", r.getReason());
    }

    @Test
    void summary_bypassMinAnswerSupportScore() {
        // SUMMARY 不受 min-answer-support-score 全局阈值卡（rag.md 原则 1）
        // 即使把阈值调到 0.99，SUMMARY 答案 lexical 命中 2 个 chunk 仍应通过
        RagProperties props = defaultProps();
        props.getQuality().setMinAnswerSupportScore(0.99);
        AnswerVerifier v = newVerifier(props);
        String answer = "这篇文章讲了 HashMap 解决冲突用拉链法，以及 TreeMap 的红黑树实现。";
        AnswerVerifier.VerifyResult r = v.verify(answer,
                List.of(
                        c("1#0", "HashMap 解决冲突用拉链法。"),
                        c("1#1", "TreeMap 使用红黑树实现排序。")),
                analysisOf(QueryIntent.SUMMARY),
                List.of("1#0", "1#1"));
        assertTrue(r.isValid(), "SUMMARY 不应受 min-answer-support-score 控制。reason=" + r.getReason());
    }
}
