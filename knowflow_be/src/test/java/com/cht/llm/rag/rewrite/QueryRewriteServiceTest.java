package com.cht.llm.rag.rewrite;

import com.cht.llm.LlmProviderRouter;
import com.cht.llm.rag.config.RagProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/**
 * QueryRewriteService 路由测试：
 *   - enabled=false 或 mode=none → 返回 [original]
 *   - enabled=true + mode=multi-query/step-back/hyde → 失败回退到 fallback
 */
class QueryRewriteServiceTest {

    @Test
    void disabled_returnsOriginalOnly() {
        RagProperties props = new RagProperties();
        props.getRewrite().setEnabled(false);
        QueryRewriteService svc = new QueryRewriteService(
                props, new NoneRewrite(),
                mock(MultiQueryRewrite.class), mock(StepBackRewrite.class), mock(HydeRewrite.class)
        );
        List<RewriteVariant> out = svc.expand("HashMap 怎么解决哈希冲突");
        assertEquals(1, out.size());
        assertEquals("HashMap 怎么解决哈希冲突", out.get(0).query());
        assertTrue(out.get(0).primary());
        assertTrue(out.get(0).channels().contains("bm25"));
    }

    @Test
    void noneMode_returnsOriginalOnly() {
        RagProperties props = new RagProperties();
        props.getRewrite().setEnabled(true);
        props.getRewrite().setMode("none");
        QueryRewriteService svc = new QueryRewriteService(
                props, new NoneRewrite(),
                mock(MultiQueryRewrite.class), mock(StepBackRewrite.class), mock(HydeRewrite.class)
        );
        List<RewriteVariant> out = svc.expand("什么是 HyDE");
        assertEquals(1, out.size());
        assertEquals("original", out.get(0).strategy());
    }

    @Test
    void unknownMode_fallsBackToNone() {
        RagProperties props = new RagProperties();
        props.getRewrite().setEnabled(true);
        props.getRewrite().setMode("something-unknown");
        QueryRewriteService svc = new QueryRewriteService(
                props, new NoneRewrite(),
                mock(MultiQueryRewrite.class), mock(StepBackRewrite.class), mock(HydeRewrite.class)
        );
        List<RewriteVariant> out = svc.expand("kafka 工作原理");
        assertEquals(1, out.size());
    }

    @Test
    void multiQueryMode_llmThrows_fallsBackToOriginal() {
        RagProperties props = new RagProperties();
        props.getRewrite().setEnabled(true);
        props.getRewrite().setMode("multi-query");
        LlmProviderRouter router = mock(LlmProviderRouter.class);
        MultiQueryRewrite multi = new MultiQueryRewrite(props, router);
        StepBackRewrite sb = new StepBackRewrite(props, router);
        HydeRewrite hyde = new HydeRewrite(props, router);
        QueryRewriteService svc = new QueryRewriteService(
                props, new NoneRewrite(), multi, sb, hyde
        );
        List<RewriteVariant> out = svc.expand("a question");
        // 失败 → [fallback(q)]
        assertEquals(1, out.size());
        assertEquals("fallback", out.get(0).strategy());
        assertEquals("a question", out.get(0).query());
    }

    @Test
    void hydeAssumptionVariant_isVectorOnly() {
        RewriteVariant v = RewriteVariant.hydeAssumption("假设答案文本");
        assertTrue(v.channels().contains("vector"));
        assertFalse(v.channels().contains("bm25"));
        assertEquals("hyde", v.strategy());
    }

    @Test
    void originalVariant_isAllChannels() {
        RewriteVariant v = RewriteVariant.original("原问题");
        assertTrue(v.channels().contains("vector"));
        assertTrue(v.channels().contains("bm25"));
        assertTrue(v.primary());
    }
}
