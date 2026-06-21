package com.cht.llm.rag;

import com.cht.llm.LlmProviderRouter;
import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.prompt.RagPromptBuilder;
import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.retrieve.RagEvidenceResult;
import com.cht.llm.rag.retrieve.RagEvidenceWorkflow;
import com.cht.llm.rag.retrieve.RetrievalDecision;
import com.cht.llm.rag.self.AnswerVerifier;
import com.cht.llm.rag.self.QueryAnalysis;
import com.cht.llm.rag.self.QueryIntent;
import com.cht.llm.rag.self.RagQueryAnalyzer;
import com.cht.llm.rag.stream.RagStreamEvent;
import com.cht.llm.rag.trace.RagTraceLogger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RagOrchestratorStreamEventTest {

    private RagOrchestrator orchestrator;

    @BeforeEach
    void setup() {
        RagProperties props = new RagProperties();
        RagIndexService indexService = mock(RagIndexService.class);
        RagQueryAnalyzer queryAnalyzer = mock(RagQueryAnalyzer.class);
        RagEvidenceWorkflow evidenceWorkflow = mock(RagEvidenceWorkflow.class);
        RagTraceLogger trace = mock(RagTraceLogger.class);
        ChatClient chatClient = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.StreamResponseSpec streamSpec = mock(ChatClient.StreamResponseSpec.class);

        when(trace.newTraceId()).thenReturn("trace-1");

        QueryAnalysis analysis = new QueryAnalysis();
        analysis.setIntent(QueryIntent.TEXT_FACT);
        analysis.setNeedRetrieval(true);
        analysis.setRewrittenQuery("HashMap collision");
        when(queryAnalyzer.analyze(anyLong(), anyString())).thenReturn(analysis);

        RagCandidate candidate = new RagCandidate(
                "1#0",
                1L,
                "HashMap uses linked nodes after hash collision.",
                "text",
                "Java/HashMap",
                0.82,
                1,
                Map.of("title", "HashMap internals"));
        when(evidenceWorkflow.run(anyLong(), anyString(), any(), anyInt()))
                .thenReturn(new RagEvidenceResult(
                        List.of(candidate),
                        RetrievalDecision.ACCEPT,
                        0.9,
                        "ok",
                        List.of("1#0"),
                        List.of("initial:retrieve", "evaluate:ACCEPT")));

        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        when(requestSpec.options(any())).thenReturn(requestSpec);
        when(requestSpec.stream()).thenReturn(streamSpec);
        // 故意模拟模型违规输出 chunkId / References，验证后端 token 边界会清洗，
        // 引用 chunkId 列表仍来自 evidence 候选，由 Decision.citations 结构化传给前端。
        when(streamSpec.content()).thenReturn(Flux.just(
                "HashMap resolves collisions with linked nodes",
                " [chunkId=1#0].",
                "\nReferences: [1] chunkId=1#0"));

        orchestrator = new RagOrchestrator(
                indexService,
                queryAnalyzer,
                evidenceWorkflow,
                new RagPromptBuilder(),
                new AnswerVerifier(props, mock(LlmProviderRouter.class)),
                trace,
                chatClient,
                props);
    }

    @Test
    void streamEventsSeparatesEvidenceTokensAndDecision() {
        List<RagStreamEvent> events = orchestrator
                .streamEvents(1L, "How does HashMap handle collisions?", null, 5, 1024)
                .collectList()
                .block();

        assertFalse(events == null || events.isEmpty());
        assertInstanceOf(RagStreamEvent.Evidence.class, events.get(0));

        RagStreamEvent.Evidence evidence = (RagStreamEvent.Evidence) events.get(0);
        assertEquals(1, evidence.items().size());
        assertEquals("1#0", evidence.items().get(0).chunkId());
        assertEquals("Java/HashMap", evidence.items().get(0).title());

        String answer = events.stream()
                .filter(RagStreamEvent.Token.class::isInstance)
                .map(RagStreamEvent.Token.class::cast)
                .map(RagStreamEvent.Token::text)
                .reduce("", String::concat);
        assertTrue(answer.contains("HashMap resolves collisions with linked nodes"));
        assertFalse(answer.contains("References:"));
        assertFalse(answer.contains("chunkId="));
        assertFalse(answer.contains("[decision_event]"));
        assertFalse(answer.contains("[verifier_event]"));

        assertTrue(events.stream().anyMatch(e ->
                e instanceof RagStreamEvent.Decision d
                        && "ANSWER".equals(d.decision())
                        && d.candidateCount() == 1));
        assertTrue(events.stream().anyMatch(RagStreamEvent.Done.class::isInstance));
    }

    /**
     * P3 新增：验证 citations 作为结构化字段流到 Decision 事件（不再从正文文本反解析）。
     */
    @Test
    void verifyCitationStreamedSeparatelyAsDecisionField() {
        List<RagStreamEvent> events = orchestrator
                .streamEvents(1L, "How does HashMap handle collisions?", null, 5, 1024)
                .collectList()
                .block();

        assertFalse(events == null || events.isEmpty());

        RagStreamEvent.Decision decision = events.stream()
                .filter(RagStreamEvent.Decision.class::isInstance)
                .map(RagStreamEvent.Decision.class::cast)
                .filter(d -> "ANSWER".equals(d.decision()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("期望看到 ANSWER Decision 事件"));

        assertEquals(List.of("1#0"), decision.citations(),
                "Decision.citations must come from retrieved evidence, not from user-visible answer text");

        String tokens = events.stream()
                .filter(RagStreamEvent.Token.class::isInstance)
                .map(RagStreamEvent.Token.class::cast)
                .map(RagStreamEvent.Token::text)
                .reduce("", String::concat);
        assertFalse(tokens.contains("References:"),
                "user-visible token stream must not include a References section. actual=" + tokens);
        assertFalse(tokens.contains("chunkId="),
                "user-visible token stream must not include chunkId markers. actual=" + tokens);
    }
}