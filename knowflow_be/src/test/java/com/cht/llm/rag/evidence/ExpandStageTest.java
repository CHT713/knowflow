package com.cht.llm.rag.evidence;

import com.cht.llm.rag.graph.GraphContextExpander;
import com.cht.llm.rag.retrieve.InPostFallbackRetriever;
import com.cht.llm.rag.retrieve.InPostRetrieveException;
import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.self.QueryAnalysis;
import com.cht.llm.rag.self.QueryIntent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ExpandStageTest {

    @Test
    void process_allInPostFails_keepsOriginalCandidatesAndTracesFallback() {
        InPostFallbackRetriever inPost = mock(InPostFallbackRetriever.class);
        GraphContextExpander graphExpander = mock(GraphContextExpander.class);
        ExpandStage stage = new ExpandStage(inPost, graphExpander);
        // 抛自定义 InPostRetrieveException（v2：从 IllegalStateException 收敛到显式类型）
        when(inPost.allInPost(1L)).thenThrow(new InPostRetrieveException("ES down", new RuntimeException()));

        QueryAnalysis analysis = new QueryAnalysis();
        analysis.setIntent(QueryIntent.TEXT_FACT);
        RagCandidate seed = new RagCandidate("1#0", 1L, "seed", "text", "h", 0.5, 1, Map.of());
        EvidenceContext ctx = EvidenceContext.init(1L, "Q", analysis, 5)
                .withCandidates(List.of(seed));

        EvidenceContext out = stage.process(ctx);

        assertEquals(List.of(seed), out.candidates());
        assertTrue(out.trace().stream().anyMatch(t -> t.startsWith("expand:all-in-post-error")),
                "ExpandStage must trace the in-post retrieval error.");
        verifyNoInteractions(graphExpander);
    }

    @Test
    void process_graphExpanderReturnsNull_returnsEmptyCandidatesWithoutNpe() {
        InPostFallbackRetriever inPost = mock(InPostFallbackRetriever.class);
        GraphContextExpander graphExpander = mock(GraphContextExpander.class);
        ExpandStage stage = new ExpandStage(inPost, graphExpander);

        QueryAnalysis analysis = new QueryAnalysis();
        analysis.setIntent(QueryIntent.TEXT_FACT);
        RagCandidate seed = new RagCandidate("1#0", 1L, "seed", "text", "h", 0.5, 1, Map.of());
        EvidenceContext ctx = EvidenceContext.init(1L, "Q", analysis, 5)
                .withCandidates(List.of(seed));
        when(inPost.allInPost(1L)).thenReturn(List.of(seed));
        when(graphExpander.expand(List.of(seed), List.of(seed))).thenReturn(null);

        EvidenceContext out = stage.process(ctx);

        assertTrue(out.candidates().isEmpty());
        assertTrue(out.trace().stream().anyMatch("expand:before=1 after=0"::equals));
    }
}
