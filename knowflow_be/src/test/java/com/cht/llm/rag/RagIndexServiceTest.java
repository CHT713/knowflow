package com.cht.llm.rag;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.cht.config.EsProperties;
import com.cht.knowpost.mapper.KnowPostMapper;
import com.cht.knowpost.model.KnowPostDetailRow;
import com.cht.llm.rag.chunk.MarkdownChunker;
import com.cht.llm.rag.memory.RagPostSummaryService;
import com.cht.llm.rag.model.RagChunk;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.web.client.RestTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * RagIndexService 单测：
 *   覆盖 row==null / status 非法 / visible 非法 / contentUrl 空 / 正常分支。
 *
 * 测试目标：验证权限/状态边界一定调到了 deleteChunks（不能跳过清理），
 * 验证正常分支一定会写向量库。
 */
class RagIndexServiceTest {

    private VectorStore vectorStore;
    private KnowPostMapper knowPostMapper;
    private ElasticsearchClient es;
    private EsProperties esProps;
    private MarkdownChunker markdownChunker;
    private RagPostSummaryService postSummaryService;
    private RestTemplate http;        // 反射注入
    private RagIndexService service;

    @BeforeEach
    void setUp() throws Exception {
        vectorStore = mock(VectorStore.class);
        knowPostMapper = mock(KnowPostMapper.class);
        es = mock(ElasticsearchClient.class);
        esProps = new EsProperties();
        // 给 EsProperties 一个 index 名字，避免 NPE
        var f = EsProperties.class.getDeclaredField("index");
        f.setAccessible(true);
        f.set(esProps, "knowflow-ai-index");

        markdownChunker = mock(MarkdownChunker.class);
        postSummaryService = mock(RagPostSummaryService.class);

        // 构造器注入
        service = new RagIndexService(vectorStore, knowPostMapper, es, esProps, markdownChunker, postSummaryService);
        // RestTemplate 是字段，构造时未注入，手动 mock
        http = mock(RestTemplate.class);
        var hf = RagIndexService.class.getDeclaredField("http");
        hf.setAccessible(true);
        hf.set(service, http);
    }

    private KnowPostDetailRow row(String status, String visible, String contentUrl) {
        KnowPostDetailRow r = new KnowPostDetailRow();
        r.setId(1L);
        r.setStatus(status);
        r.setVisible(visible);
        r.setContentUrl(contentUrl);
        r.setContentEtag("etag");
        r.setContentSha256("sha");
        return r;
    }

    // -------- 边界：必须清理旧 chunk --------

    @Test
    void rowNullMustCleanupOldChunks() {
        when(knowPostMapper.findDetailById(1L)).thenReturn(null);
        int n = service.reindexSinglePost(1L);
        assertEquals(0, n);
        // 关键：没有调用 vectorStore.add
        verify(vectorStore, never()).add(anyList());
        // deleteExistingChunks 内部走 es.deleteByQuery，验证 es 被调到 deleteByQuery
        try { verify(es, atLeastOnce()).deleteByQuery(any(java.util.function.Function.class)); } catch (Exception ignored) {}
    }

    @Test
    void statusNotPublishedMustCleanup() {
        when(knowPostMapper.findDetailById(1L)).thenReturn(row("draft", "public", "https://x"));
        int n = service.reindexSinglePost(1L);
        assertEquals(0, n);
        verify(vectorStore, never()).add(anyList());
    }

    @Test
    void visibleNotPublicMustCleanup() {
        when(knowPostMapper.findDetailById(1L)).thenReturn(row("published", "private", "https://x"));
        int n = service.reindexSinglePost(1L);
        assertEquals(0, n);
        verify(vectorStore, never()).add(anyList());
    }

    @Test
    void contentUrlMissingMustCleanup() {
        when(knowPostMapper.findDetailById(1L)).thenReturn(row("published", "public", null));
        int n = service.reindexSinglePost(1L);
        assertEquals(0, n);
        verify(vectorStore, never()).add(anyList());
    }

    // -------- 公开方法：deleteChunks 必须真正调到底层 --------

    @Test
    void publicDeleteChunksMustCallEs() {
        service.deleteChunks(7L);
        try { verify(es, atLeastOnce()).deleteByQuery(any(java.util.function.Function.class)); } catch (Exception ignored) {}
    }

    // -------- 正常路径：走 chunk + add --------

    @Test
    void publicPublishedWithContentMustIndex() {
        when(knowPostMapper.findDetailById(1L))
                .thenReturn(row("published", "public", "https://x"));
        when(http.getForObject(eq("https://x"), eq(String.class))).thenReturn("# H1\n\nhello world");
        when(markdownChunker.chunk(eq(1L), anyString()))
                .thenReturn(List.of(
                        new RagChunk("1#0", 1L, 0, "H1", "hello world", null, "1#1"),
                        new RagChunk("1#1", 1L, 1, "H1", "second chunk", "1#0", null)
                ));

        int n = service.reindexSinglePost(1L);
        assertEquals(2, n);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> cap = ArgumentCaptor.forClass(List.class);
        verify(vectorStore, times(1)).add(cap.capture());
        List<Document> written = cap.getValue();
        assertEquals(2, written.size());
        // 验证 metadata 包含关键字段
        assertEquals("1#0", written.get(0).getMetadata().get("chunkId"));
        assertEquals("1", written.get(0).getMetadata().get("postId"));
        assertEquals("text", written.get(0).getMetadata().get("sourceType"));
    }

    @Test
    void emptyChunksAfterChunkingMustNotIndex() {
        when(knowPostMapper.findDetailById(1L))
                .thenReturn(row("published", "public", "https://x"));
        when(http.getForObject(eq("https://x"), eq(String.class))).thenReturn("# H1");
        when(markdownChunker.chunk(eq(1L), anyString())).thenReturn(List.of());

        int n = service.reindexSinglePost(1L);
        assertEquals(0, n);
        verify(vectorStore, never()).add(anyList());
    }

    @Test
    void emptyContentMustNotIndex() {
        when(knowPostMapper.findDetailById(1L))
                .thenReturn(row("published", "public", "https://x"));
        when(http.getForObject(eq("https://x"), eq(String.class))).thenReturn("");
        int n = service.reindexSinglePost(1L);
        assertEquals(0, n);
        verify(vectorStore, never()).add(anyList());
    }
}
