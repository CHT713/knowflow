package com.cht.llm.rag.rerank;

import com.cht.llm.LlmProviderRouter;
import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.retrieve.RagCandidate;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * Reranker 三个实现 + Dispatcher 测试：
 *   - NoopReranker：原样返回；
 *   - HttpReranker：未配 endpoint 时 fallback；
 *   - LlmJudgeReranker：拿不到 client 时 fallback；
 *   - Dispatcher：enabled=false 时不做事。
 */
class RerankerDispatcherTest {

    @Test
    void noop_returnsAsIs() {
        NoopReranker r = new NoopReranker();
        RagCandidate c1 = new RagCandidate("1#0", 1L, "x", "text", "h", 0.5, 1, Map.of());
        RagCandidate c2 = new RagCandidate("1#1", 1L, "y", "text", "h", 0.3, 2, Map.of());
        List<RagCandidate> out = r.rerank("q", List.of(c1, c2));
        assertEquals(2, out.size());
        assertEquals("1#0", out.get(0).chunkId());
    }

    @Test
    void http_fallsBackWhenEndpointEmpty() {
        RagProperties props = new RagProperties();
        HttpReranker r = new HttpReranker(props);
        RagCandidate c1 = new RagCandidate("1#0", 1L, "x", "text", "h", 0.5, 1, Map.of());
        List<RagCandidate> out = r.rerank("q", List.of(c1));
        assertEquals(1, out.size());
    }

    @Test
    void llmJudge_fallsBackWhenNoClient() {
        RagProperties props = new RagProperties();
        LlmProviderRouter router = mock(LlmProviderRouter.class);
        LlmJudgeReranker r = new LlmJudgeReranker(props, router);
        RagCandidate c1 = new RagCandidate("1#0", 1L, "x", "text", "h", 0.5, 1, Map.of());
        List<RagCandidate> out = r.rerank("q", List.of(c1));
        assertEquals(1, out.size());
    }

    @Test
    void dispatcher_disabled_returnsOriginal() {
        RagProperties props = new RagProperties();
        // enabled 默认 false
        NoopReranker noop = new NoopReranker();
        HttpReranker http = new HttpReranker(props);
        LlmJudgeReranker judge = new LlmJudgeReranker(props, mock(LlmProviderRouter.class));
        RerankerDispatcher d = new RerankerDispatcher(props, noop, http, judge);
        RagCandidate c1 = new RagCandidate("1#0", 1L, "x", "text", "h", 0.5, 1, Map.of());
        assertEquals(1, d.rerank("q", List.of(c1)).size());
    }
}
