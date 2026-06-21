package com.cht.llm.rag.retrieve;

import com.cht.config.EsProperties;
import com.cht.llm.rag.config.RagProperties;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class VectorRetrieverTest {

    private static ObjectProvider<EmbeddingModel> provider(EmbeddingModel em) {
        @SuppressWarnings("unchecked")
        ObjectProvider<EmbeddingModel> p = mock(ObjectProvider.class);
        when(p.getIfUnique()).thenReturn(em);
        return p;
    }

    private static ObjectProvider<EmbeddingModel> emptyProvider() {
        @SuppressWarnings("unchecked")
        ObjectProvider<EmbeddingModel> p = mock(ObjectProvider.class);
        when(p.getIfUnique()).thenReturn(null);
        return p;
    }

    @Test
    void embedQueryShouldReturnNonEmptyWhenEmbeddingModelAvailable() {
        RagProperties props = new RagProperties();
        EsProperties esProps = new EsProperties();
        VectorStore vs = mock(VectorStore.class);
        EmbeddingModel em = mock(EmbeddingModel.class);

        float[] fake = new float[1536];
        for (int i = 0; i < fake.length; i++) {
            fake[i] = 0.01f * i;
        }
        EmbeddingResponse resp = mock(EmbeddingResponse.class);
        var result = mock(org.springframework.ai.embedding.Embedding.class);
        when(result.getOutput()).thenReturn(fake);
        when(resp.getResults()).thenReturn(List.of(result));
        when(em.embedForResponse(anyList())).thenReturn(resp);

        VectorRetriever r = new VectorRetriever(vs, props, null, esProps, provider(em), null);
        float[] v = r.embedQuery("hello");

        assertNotNull(v);
        assertEquals(1536, v.length);
    }

    @Test
    void embedQueryEmptyWhenEmbeddingModelMissing() {
        RagProperties props = new RagProperties();
        EsProperties esProps = new EsProperties();
        VectorRetriever r = new VectorRetriever(mock(VectorStore.class), props, null, esProps, emptyProvider(), null);

        float[] v = r.embedQuery("hello");

        assertEquals(0, v.length);
    }

    @Test
    void fallbackReturnsEmptyWhenEmbeddingBeanMissingNotBlockingStartup() {
        RagProperties props = new RagProperties();
        EsProperties esProps = new EsProperties();
        VectorStore vs = mock(VectorStore.class);
        when(vs.similaritySearch(any(SearchRequest.class)))
                .thenThrow(new RuntimeException("filterExpression unsupported"));

        VectorRetriever r = new VectorRetriever(vs, props, null, esProps, emptyProvider(), null);

        List<RagCandidate> cands = r.retrieve(1L, "q", 5);

        assertTrue(cands.isEmpty());
    }

    @Test
    void candidatesShouldCarryChannelMarker() {
        RagProperties props = new RagProperties();
        EsProperties esProps = new EsProperties();
        VectorStore vs = mock(VectorStore.class);
        Document d = new Document("hello", Map.of(
                "postId", "1",
                "chunkId", "1#0",
                "headingPath", "h",
                "sourceType", "text"
        ));
        when(vs.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(d));

        VectorRetriever r = new VectorRetriever(vs, props, null, esProps, provider(mock(EmbeddingModel.class)), null);

        List<RagCandidate> cands = r.retrieve(1L, "q", 5);

        assertFalse(cands.isEmpty());
        assertEquals("vector", cands.get(0).metadata().get("__channel"));
    }

    @Test
    void filterExpressionExceptionTriggersFallbackAttempt() {
        RagProperties props = new RagProperties();
        EsProperties esProps = new EsProperties();
        VectorStore vs = mock(VectorStore.class);
        when(vs.similaritySearch(any(SearchRequest.class)))
                .thenThrow(new RuntimeException("filterExpression unsupported"));

        VectorRetriever r = new VectorRetriever(vs, props, null, esProps, provider(mock(EmbeddingModel.class)), null);

        List<RagCandidate> cands = r.retrieve(1L, "q", 5);

        assertTrue(cands.isEmpty());
    }
}
