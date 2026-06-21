package com.cht.llm.rag.retrieve;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.cht.config.EsProperties;
import com.cht.llm.rag.config.RagProperties;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class InPostFallbackRetrieverTest {

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void allInPost_esSearchException_throwsInPostRetrieveExceptionWithPostId() throws Exception {
        ElasticsearchClient es = mock(ElasticsearchClient.class);
        EsProperties esProps = new EsProperties();
        esProps.setIndex("knowflow-ai-index");
        RagProperties props = new RagProperties();
        InPostFallbackRetriever retriever = new InPostFallbackRetriever(es, esProps, props);

        when(es.search(
                any(Function.class),
                eq(Map.class)
        )).thenThrow(new IOException("ES connection refused"));

        // 异常类型已从 IllegalStateException 改为自定义 InPostRetrieveException，
        // 让调用方 SummaryEvidenceSelector / ExpandStage 可以精确 catch。
        InPostRetrieveException ex = assertThrows(InPostRetrieveException.class,
                () -> retriever.allInPost(1L));

        assertTrue(ex.getMessage().contains("allInPost retrieve failed"));
        assertTrue(ex.getMessage().contains("postId=1"));
        assertInstanceOf(IOException.class, ex.getCause());
    }

    @Test
    void allInPost_blankIndex_isStillEmptyNotError() {
        ElasticsearchClient es = mock(ElasticsearchClient.class);
        EsProperties esProps = new EsProperties();
        esProps.setIndex("");
        InPostFallbackRetriever retriever = new InPostFallbackRetriever(es, esProps, new RagProperties());

        assertTrue(retriever.allInPost(1L).isEmpty());
    }
}
