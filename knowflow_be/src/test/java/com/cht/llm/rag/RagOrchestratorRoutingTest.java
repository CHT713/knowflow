package com.cht.llm.rag;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.prompt.RagPromptBuilder;
import com.cht.llm.rag.retrieve.RagEvidenceResult;
import com.cht.llm.rag.retrieve.RagEvidenceWorkflow;
import com.cht.llm.rag.retrieve.RetrievalDecision;
import com.cht.llm.rag.self.AnswerVerifier;
import com.cht.llm.rag.self.QueryAnalysis;
import com.cht.llm.rag.self.QueryIntent;
import com.cht.llm.rag.self.RagQueryAnalyzer;
import com.cht.llm.rag.trace.RagTraceLogger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 测试意图分流：CHAT / OUT_OF_SCOPE 不走 evidence workflow 直接答或拒答。
 * 证据链路的各种场景测试在 RagEvidenceWorkflowTest 里。
 */
class RagOrchestratorRoutingTest {

    @Test
    void chatIntentWithoutRetrieval_directlyCallsLlmAndSkipsEvidenceWorkflow() {
        RagIndexService indexService = mock(RagIndexService.class);
        RagQueryAnalyzer queryAnalyzer = mock(RagQueryAnalyzer.class);
        RagEvidenceWorkflow evidenceWorkflow = mock(RagEvidenceWorkflow.class);
        AnswerVerifier verifier = mock(AnswerVerifier.class);
        RagTraceLogger trace = mock(RagTraceLogger.class);
        ChatClient chatClient = mock(ChatClient.class);
        RagProperties props = new RagProperties();
        when(trace.newTraceId()).thenReturn("trace-routing");

        QueryAnalysis chat = new QueryAnalysis();
        chat.setIntent(QueryIntent.CHAT);
        chat.setNeedRetrieval(false);
        chat.setRewrittenQuery("hello");
        when(queryAnalyzer.analyze(anyLong(), anyString())).thenReturn(chat);

        ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.StreamResponseSpec streamSpec = mock(ChatClient.StreamResponseSpec.class);
        when(chatClient.prompt()).thenReturn(requestSpec);
        when(requestSpec.system(anyString())).thenReturn(requestSpec);
        when(requestSpec.user(anyString())).thenReturn(requestSpec);
        when(requestSpec.options(any())).thenReturn(requestSpec);
        when(requestSpec.stream()).thenReturn(streamSpec);
        when(streamSpec.content()).thenReturn(Flux.just("hello, how can I help?"));

        RagOrchestrator orchestrator = new RagOrchestrator(
                indexService,
                queryAnalyzer,
                evidenceWorkflow,
                new RagPromptBuilder(),
                verifier,
                trace,
                chatClient,
                props);

        List<String> out = orchestrator.stream(1L, "hello").collectList().block();

        assertEquals("hello, how can I help?", String.join("", out));
        verify(chatClient).prompt();
        verifyNoInteractions(indexService);
        verifyNoInteractions(evidenceWorkflow);   // ← CHAT 不走证据链路
        verifyNoInteractions(verifier);            // ← 直接答不校验
    }
}
