package com.cht.llm.rag.prompt;

import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.self.QueryAnalysis;
import com.cht.llm.rag.self.QueryIntent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagPromptBuilderTest {

    @Test
    void systemPromptMustKeepCitationsOutOfUserVisibleAnswer() {
        RagPromptBuilder b = new RagPromptBuilder();
        String sys = b.buildSystemPrompt();
        assertTrue(sys.contains("Only answer from the Evidence section"));
        assertTrue(sys.contains("Do NOT include any"));
        assertFalse(sys.contains("Every key claim must include"));
        assertFalse(sys.contains("Citation token format MUST"));
    }

    @Test
    void userPromptMustIncludeChunkIdHeadingAndQuestion() {
        RagPromptBuilder b = new RagPromptBuilder();
        RagCandidate c = new RagCandidate("1#4", 1L, "body content", "text", "Java/HashMap", 0.8, 1, Map.of());

        String prompt = b.buildUserPrompt(new QueryAnalysis(), "How does HashMap resolve collision?", List.of(c));

        assertTrue(prompt.contains("1#4"));
        assertTrue(prompt.contains("Java/HashMap"));
        assertTrue(prompt.contains("How does HashMap resolve collision?"));
    }

    @Test
    void directPromptMustNotRequireEvidenceCitations() {
        RagPromptBuilder b = new RagPromptBuilder();
        QueryAnalysis chat = new QueryAnalysis();
        chat.setIntent(QueryIntent.CHAT);
        chat.setNeedRetrieval(false);

        String system = b.buildDirectSystemPrompt();
        String user = b.buildDirectUserPrompt(chat, "hello", null);

        assertTrue(system.contains("does not require document retrieval"));
        assertTrue(user.contains("hello"));
        assertTrue(user.contains("CHAT"));
    }

    // ============================================================
    // SUMMARY / GRAPH_GLOBAL prompt（agents.md §5）
    // ============================================================

    @Test
    void summaryUserPrompt_containsCoverageHintWithoutUserVisibleCitationRequirement() {
        // agents.md §5 要求 SUMMARY prompt 必须明确：
        //   - 结构化概括
        //   - 必须覆盖多个证据片段
        //   - 关键结论后附引用
        //   - 不要输出 evidence 之外的外部知识
        RagPromptBuilder b = new RagPromptBuilder();
        QueryAnalysis summary = new QueryAnalysis();
        summary.setIntent(QueryIntent.SUMMARY);
        summary.setNeedRetrieval(true);

        RagCandidate c = new RagCandidate("1#0", 1L, "body", "text", "h", 0.8, 1, Map.of());
        String prompt = b.buildUserPrompt(summary, "总结全文", List.of(c));

        assertTrue(prompt.contains("结构化概括"),
                "SUMMARY prompt 必须包含中文'结构化概括'提示。actual=" + prompt);
        assertTrue(prompt.contains("多个证据片段"),
                "SUMMARY prompt 必须明确'覆盖多个证据片段'。actual=" + prompt);
        assertFalse(prompt.contains("Every key claim must include"));
        assertFalse(prompt.contains("Citation token format MUST"));
        assertTrue(prompt.contains("do NOT output any [chunkId=...]")
                        || prompt.contains("不带任何 chunkId"),
                "SUMMARY prompt must explicitly forbid user-visible chunkId markers");
        assertTrue(prompt.contains("外部知识") || prompt.contains("Evidence 之外"),
                "SUMMARY prompt 必须禁止编造 evidence 之外的外部知识");
    }

    @Test
    void graphGlobalUserPrompt_containsCrossSectionHint() {
        RagPromptBuilder b = new RagPromptBuilder();
        QueryAnalysis graph = new QueryAnalysis();
        graph.setIntent(QueryIntent.GRAPH_GLOBAL);
        graph.setNeedRetrieval(true);

        RagCandidate c = new RagCandidate("1#0", 1L, "body", "text", "h", 0.8, 1, Map.of());
        String prompt = b.buildUserPrompt(graph, "对比 A 和 B", List.of(c));

        assertTrue(prompt.contains("跨段") || prompt.contains("多个章节"),
                "GRAPH_GLOBAL prompt 必须包含跨段提示");
        assertFalse(prompt.contains("Every key claim must include"));
        assertFalse(prompt.contains("Citation token format MUST"));
        assertTrue(prompt.contains("do NOT output any [chunkId=...]")
                        || prompt.contains("不带任何 chunkId"),
                "GRAPH_GLOBAL prompt must explicitly forbid user-visible chunkId markers");
    }

    @Test
    void textFactUserPrompt_noSummaryHint() {
        // 文本事实提问不应包含 SUMMARY 提示（防止污染 prompt）
        RagPromptBuilder b = new RagPromptBuilder();
        QueryAnalysis fact = new QueryAnalysis();
        fact.setIntent(QueryIntent.TEXT_FACT);

        RagCandidate c = new RagCandidate("1#0", 1L, "body", "text", "h", 0.8, 1, Map.of());
        String prompt = b.buildUserPrompt(fact, "什么是 AOP", List.of(c));

        assertFalse(prompt.contains("结构化概括"),
                "TEXT_FACT prompt 不应包含 SUMMARY 提示");
        assertFalse(prompt.contains("覆盖多个证据片段"),
                "TEXT_FACT prompt 不应包含 SUMMARY 专属提示");
    }
}
