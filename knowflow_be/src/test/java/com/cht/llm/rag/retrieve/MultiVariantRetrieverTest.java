package com.cht.llm.rag.retrieve;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.rewrite.RewriteVariant;
import com.cht.llm.rag.self.QueryIntent;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class MultiVariantRetrieverTest {

    @Test
    void hydeVectorOnlyVariantMustNotCallBm25Retriever() {
        RagProperties props = new RagProperties();
        props.getRetrieval().setEnableBm25(true);
        props.getRetrieval().setFinalTopK(5);

        VectorRetriever vectorRetriever = mock(VectorRetriever.class);
        Bm25Retriever bm25Retriever = mock(Bm25Retriever.class);
        HybridFusion fusion = new HybridFusion(props);
        RagRetrieverService retrieverService = new RagRetrieverService(vectorRetriever, bm25Retriever, fusion, props);
        MultiVariantRetriever multi = new MultiVariantRetriever(retrieverService, fusion, props);

        RagCandidate vectorHit = new RagCandidate(
                "1#0", 1L, "vector evidence", "text", "h", 0.9, 1,
                Map.of("__channel", "vector"));
        RagCandidate bm25Hit = new RagCandidate(
                "1#1", 1L, "bm25 evidence", "text", "h", 2.0, 1,
                Map.of("__channel", "bm25"));

        when(vectorRetriever.retrieve(anyLong(), anyString(), anyInt())).thenReturn(List.of(vectorHit));
        when(bm25Retriever.retrieve(anyLong(), anyString(), anyInt())).thenReturn(List.of(bm25Hit));

        List<RagCandidate> out = multi.retrieve(
                1L,
                List.of(RewriteVariant.hydeAssumption("hypothetical answer")),
                QueryIntent.TEXT_FACT,
                5);

        assertEquals(1, out.size());
        assertEquals("1#0", out.get(0).chunkId());
        verify(vectorRetriever).retrieve(eq(1L), eq("hypothetical answer"), eq(5));
        verify(bm25Retriever, never()).retrieve(anyLong(), anyString(), anyInt());
    }
}
