package com.cht.llm.rag;

import com.cht.llm.LlmProviderRouter;
import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.prompt.RagPromptBuilder;
import com.cht.llm.rag.retrieve.RagEvidenceResult;
import com.cht.llm.rag.retrieve.RagEvidenceWorkflow;
import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.retrieve.RetrievalDecision;
import com.cht.llm.rag.self.AnswerVerifier;
import com.cht.llm.rag.self.QueryAnalysis;
import com.cht.llm.rag.self.QueryIntent;
import com.cht.llm.rag.self.RagQueryAnalyzer;
import com.cht.llm.rag.trace.RagTraceLogger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 端到端集成测试（v2 精简版，v3 流式改造后更新）：
 * Orchestrator 只调 RagEvidenceWorkflow，处理 evidence 结果。
 * 证据链路各分支测试在 RagEvidenceWorkflowTest 里。
 *
 * 覆盖：
 *   1) ACCEPT：evidence 非空 → 流式生成 + 校验通过
 *   2) REFUSE：evidence 为空 → 拒答，不调 LLM
 *   3) OUT_OF_SCOPE：意图层就拒，不调 evidence workflow
 *   4) 验证 AnswerVerifier 拒答路径（v3 行为变化：答完后追加 verifier event，不再完全拒答）
 *
 * v3 流式改造说明：
 *   旧行为：verifier 失败 → 把整个流替换为"当前知文没有足够依据。"
 *   新行为：verifier 失败 → 用户看到完整答案 + 末尾追加 verifier event（明文 + JSON）
 *   原因：保证首 token 延迟可控，符合真流式语义；verifier 改作"事后告警 + trace 标记"。
 */
class RagOrchestratorPipelineTest {

    private RagIndexService indexService;
    private RagQueryAnalyzer queryAnalyzer;
    private RagEvidenceWorkflow evidenceWorkflow;
    private RagPromptBuilder promptBuilder;
    private AnswerVerifier verifier;
    private RagTraceLogger trace;
    private ChatClient chatClient;
    private RagProperties props;
    private LlmProviderRouter llmRouter;
    private ChatClient.ChatClientRequestSpec requestSpec;
    private ChatClient.StreamResponseSpec streamSpec;
    private RagOrchestrator orchestrator;

    @BeforeEach
    void setup() throws Exception {
        props = new RagProperties();
        indexService = mock(RagIndexService.class);
        queryAnalyzer = mock(RagQueryAnalyzer.class);
        evidenceWorkflow = mock(RagEvidenceWorkflow.class);
        promptBuilder = new RagPromptBuilder();
        verifier = new AnswerVerifier(props, mock(LlmProviderRouter.class));
        trace = mock(RagTraceLogger.class);
        chatClient = mock(ChatClient.class);
        llmRouter = mock(LlmProviderRouter.class);

        when(trace.newTraceId()).thenReturn("test-trace-id");

        // 默认 queryAnalyzer 走 MVP 行为（needRetrieval=true, TEXT_FACT）
        QueryAnalysis mvp = new QueryAnalysis();
        mvp.setIntent(QueryIntent.TEXT_FACT);
        mvp.setRewrittenQuery("Q");
        when(queryAnalyzer.analyze(anyLong(), anyString())).thenReturn(mvp);

        // 默认 evidence workflow 给 1 个候选，ACCEPT
        RagCandidate c1 = new RagCandidate(
                "1#0", 1L,
                "HashMap solves collision by linked list. [chunkId=1#0]",
                "text", "HashMap/解决冲突", 0.8, 1, Map.of());
        RagEvidenceResult acceptResult = new RagEvidenceResult(
                List.of(c1), RetrievalDecision.ACCEPT, 0.85,
                "ok", List.of("1#0"), List.of("initial:retrieve", "evaluate:ACCEPT"));
        when(evidenceWorkflow.run(anyLong(), anyString(), any(), anyInt())).thenReturn(acceptResult);

        // 模拟 LLM 仍违规返回旧式 chunkId，后端应在用户 token 边界清洗。
        requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        streamSpec = mock(ChatClient.StreamResponseSpec.class);
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        when(requestSpec.options(any())).thenReturn(requestSpec);
        when(requestSpec.stream()).thenReturn(streamSpec);
        reactor.core.publisher.Flux<String> contentFlux = reactor.core.publisher.Flux.just(
                "HashMap solves collision by linked list. ",
                "[chunkId=1#0]."
        );
        when(streamSpec.content()).thenReturn(contentFlux);

        orchestrator = new RagOrchestrator(
                indexService, queryAnalyzer, evidenceWorkflow,
                promptBuilder, verifier, trace, chatClient, props);
    }

    @Test
    void acceptBranch_streamsAnswerAndPassesVerifier() {
        var out = orchestrator.stream(1L, "HashMap collision").collectList().block();
        assertNotNull(out);
        String text = String.join("", out);
        assertTrue(text.contains("HashMap solves collision by linked list"));
        assertFalse(text.contains("chunkId="));
        // 验证：evidence workflow 被调
        verify(evidenceWorkflow).run(eq(1L), anyString(), any(), anyInt());
        // 验证：index 索引保障被调
        verify(indexService).ensureIndexed(1L);
    }

    @Test
    void refuseBranch_returnsStaticRefusalWithoutCallingLlm() {
        // evidence workflow 返回 REFUSE
        RagEvidenceResult refuse = new RagEvidenceResult(
                null, RetrievalDecision.REFUSE, 0.0,
                "no candidates", List.of(), List.of("initial:no-candidates"));
        when(evidenceWorkflow.run(anyLong(), anyString(), any(), anyInt())).thenReturn(refuse);

        var out = orchestrator.stream(1L, "Q").collectList().block();
        assertNotNull(out);
        // v5 集成：拒答时尾部追加 [decision_event]，所以用 contains 校验主文案 + decision event 存在
        String joined = String.join("", out);
        assertTrue(joined.contains("当前知文没有足够依据"),
                "期望看到 REFUSE_NO_EVIDENCE 主文案，actual=" + joined);
        assertTrue(joined.contains("[decision_event]"),
                "期望看到 [decision_event] 诊断事件，actual=" + joined);
        verify(chatClient, never()).prompt();  // 拒答时不调 LLM
    }

    @Test
    void outOfScopeBranch_returnsStaticRefusalWithoutCallingEvidenceWorkflow() {
        QueryAnalysis oos = new QueryAnalysis();
        oos.setIntent(QueryIntent.OUT_OF_SCOPE);
        oos.setNeedRetrieval(false);
        when(queryAnalyzer.analyze(anyLong(), anyString())).thenReturn(oos);

        var out = orchestrator.stream(1L, "kafka 源码").collectList().block();
        assertNotNull(out);
        String joined = String.join("", out);
        assertTrue(joined.contains("当前问题不在本知文可回答范围内"),
                "期望看到 REFUSE_OUT_OF_SCOPE 主文案，actual=" + joined);
        assertTrue(joined.contains("[decision_event]"),
                "期望看到 [decision_event] 诊断事件携带 intent=OUT_OF_SCOPE，actual=" + joined);
        assertTrue(joined.contains("intent\":\"OUT_OF_SCOPE"),
                "decision_event 应含意图信息，actual=" + joined);
        // OUT_OF_SCOPE 在意图层就拒，不调 evidence workflow
        verifyNoInteractions(evidenceWorkflow);
        verifyNoInteractions(indexService);
    }

    @Test
    void verifierRejects_appendsVerifierEventToStreamTail() {
        // v3 行为变化：verifier 失败时不再"完全拒答"，而是答完后追加 verifier event。
        // 原因：保证首 token 延迟可控，符合真流式语义。verifier 改作事后告警 + trace 标记。
        when(streamSpec.content()).thenReturn(reactor.core.publisher.Flux.just(
                "Some answer without citation."));

        var out = orchestrator.stream(1L, "Q").collectList().block();
        assertNotNull(out);
        String text = String.join("", out);
        // 仍然输出答案主体（不再完全拒答）
        assertTrue(text.contains("Some answer without citation."),
                "v3: 流式主体应照常输出，不被 verifier 阻断");
        // 末尾追加 verifier event 标记
        assertTrue(text.contains("[verifier]") || text.contains("[verifier_event]"),
                "v3: 末尾应追加 verifier event，前端可 substring 检测或 JSON 解析");
    }

    // ============================================================
    // SUMMARY intent 分支（agents.md 测试要求 §4）
    // ============================================================

    @Test
    void summaryBranch_passesAnalysisToVerifierAndSkipsVerifierEventOnPass() {
        // 模拟 SUMMARY intent：analyzer 返回 SUMMARY，evidence workflow 给 2 个 chunk 的接受结果，
        // 即使 LLM 流式返回旧式 [chunkId=...] 引用，后端也应在用户 token 边界清洗掉。
        QueryAnalysis summary = new QueryAnalysis();
        summary.setIntent(QueryIntent.SUMMARY);
        summary.setNeedRetrieval(true);
        summary.setRewrittenQuery("Q");
        when(queryAnalyzer.analyze(anyLong(), anyString())).thenReturn(summary);

        RagCandidate c1 = new RagCandidate(
                "1#0", 1L,
                "本文介绍 AOP。 [chunkId=1#0]",
                "text", "intro", 0.8, 1, Map.of());
        RagCandidate c2 = new RagCandidate(
                "1#1", 1L,
                "AOP 用动态代理。 [chunkId=1#1]",
                "text", "core", 0.8, 2, Map.of());
        RagEvidenceResult summaryResult = new RagEvidenceResult(
                List.of(c1, c2), RetrievalDecision.ACCEPT, 0.85,
                "summaryCoverage=ok", List.of("1#0", "1#1"),
                List.of("summary:in-post-coverage count=2", "evaluate:ACCEPT"));
        when(evidenceWorkflow.run(anyLong(), anyString(), any(), anyInt())).thenReturn(summaryResult);

        when(streamSpec.content()).thenReturn(reactor.core.publisher.Flux.just(
                "本文介绍 AOP [chunkId=1#0]，用动态代理实现 [chunkId=1#1]"));

        var out = orchestrator.stream(1L, "总结").collectList().block();
        assertNotNull(out);
        String text = String.join("", out);

        // 答案主体照常输出，但用户正文不再带 chunkId
        assertTrue(text.contains("本文介绍 AOP"),
                "SUMMARY 答案主体应正常输出");
        assertTrue(text.contains("动态代理"),
                "SUMMARY 应覆盖多个证据点");
        assertFalse(text.contains("chunkId="),
                "SUMMARY 用户正文不应包含 chunkId");

        // verifier 通过时不应追加 verifier_event（防 agents.md 验收标准"verifier 误拒"）
        assertFalse(text.contains("[verifier_event]"),
                "SUMMARY verifier 通过时不应追加 verifier_event");
        assertFalse(text.contains("\n[verifier] "),
                "SUMMARY verifier 通过时不应追加 [verifier] 标记");

        // 验证：evidence workflow 被以 SUMMARY intent 调过
        verify(evidenceWorkflow).run(eq(1L), anyString(), any(), anyInt());
    }

    @Test
    void summaryBranch_emptyEvidenceRefusesWithoutCallingLlm() {
        // SUMMARY intent 但 evidence workflow 返回 REFUSE（postId 无索引 chunk）
        QueryAnalysis summary = new QueryAnalysis();
        summary.setIntent(QueryIntent.SUMMARY);
        summary.setNeedRetrieval(true);
        when(queryAnalyzer.analyze(anyLong(), anyString())).thenReturn(summary);

        RagEvidenceResult refuse = new RagEvidenceResult(
                null, RetrievalDecision.REFUSE, 0.0,
                "no candidates", List.of(),
                List.of("summary:in-post-empty"));
        when(evidenceWorkflow.run(anyLong(), anyString(), any(), anyInt())).thenReturn(refuse);

        var out = orchestrator.stream(1L, "总结").collectList().block();
        assertNotNull(out);
        String joined = String.join("", out);
        assertTrue(joined.contains("当前知文没有足够依据"),
                "期望看到 REFUSE_NO_EVIDENCE 主文案，actual=" + joined);
        assertTrue(joined.contains("[decision_event]"),
                "期望看到 [decision_event] 诊断事件携带 reason=summary:in-post-empty，actual=" + joined);
        // 拒答时绝对不能调 LLM
        verify(chatClient, never()).prompt();
    }

    @Test
    void verifierThrows_exception_refusesAndAppendsVerifierEvent() {
        // v5 修复：verifier 抛异常时 fallback valid=false + 追加 verifier event（不再静默 valid=true）
        // P3 改造后 Orchestrator 调用 4 参 verify(answer, evidence, analysis, citations)，
        //     spy 必须 stub 这个新签名。
        AnswerVerifier throwingVerifier = spy(new AnswerVerifier(props, mock(LlmProviderRouter.class)));
        doThrow(new RuntimeException("verifier boom")).when(throwingVerifier)
                .verify(anyString(), anyList(), any(), any());

        RagOrchestrator orch = new RagOrchestrator(
                indexService, queryAnalyzer, evidenceWorkflow,
                promptBuilder, throwingVerifier, trace, chatClient, props);

        var out = orch.stream(1L, "Q").collectList().block();
        assertNotNull(out);
        String text = String.join("", out);

        // 答案主体照常输出（流式语义），但用户正文不带 chunkId
        assertTrue(text.contains("HashMap solves collision by linked list"),
                "verifier 抛异常时答案主体仍应输出");
        assertFalse(text.contains("chunkId="),
                "verifier 抛异常时用户正文仍不应包含 chunkId");
        // 末尾追加 verifier event 标记 fallback invalid
        assertTrue(text.contains("[verifier_event]") || text.contains("[verifier]"),
                "verifier 抛异常时应追加 verifier event（fallback invalid）");
        assertTrue(text.contains("verifier-exception"),
                "reason 应明确标注是 verifier 异常");
    }
}
