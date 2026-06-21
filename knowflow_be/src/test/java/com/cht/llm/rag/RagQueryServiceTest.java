package com.cht.llm.rag;

import com.cht.llm.rag.memory.RagChatContext;
import com.cht.llm.rag.memory.RagConversationService;
import com.cht.llm.rag.memory.RagConversationTurn;
import com.cht.llm.rag.stream.RagStreamEvent;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RagQueryServiceTest {

    @Test
    void conversationStreamPersistsDisplayAnswerAndStructuredCitationsSeparately() {
        RagOrchestrator orchestrator = mock(RagOrchestrator.class);
        RagConversationService conversationService = mock(RagConversationService.class);
        RagQueryService service = new RagQueryService(orchestrator, conversationService);
        RagConversationTurn turn = new RagConversationTurn(
                99L,
                10L,
                "summary?",
                "summary?",
                RagChatContext.empty());
        when(conversationService.startTurn(7L, 100L, 99L, "summary?")).thenReturn(turn);
        when(orchestrator.streamEvents(eq(100L), eq("summary?"), eq("AUTO"), eq(5), eq(1024), any()))
                .thenReturn(Flux.just(
                        RagStreamEvent.token("visible answer"),
                        RagStreamEvent.decision("SUMMARY", "AUTO", "ANSWER", 2, "", List.of("100#0", "100#1")),
                        RagStreamEvent.done()));

        List<RagStreamEvent> events = service
                .streamConversationAnswerEvents(7L, 100L, "99", "summary?", "AUTO", 5, 1024)
                .collectList()
                .block();

        assertTrue(events != null && events.stream().anyMatch(RagStreamEvent.Done.class::isInstance));
        verify(conversationService).completeTurn(
                eq(7L),
                eq(turn),
                eq("visible answer"),
                eq("[\"100#0\",\"100#1\"]"),
                isNull());
    }
}