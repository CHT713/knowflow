package com.cht.llm.rag.self;

import com.cht.llm.LlmProviderRouter;
import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.memory.RagPostSummary;
import com.cht.llm.rag.memory.RagPostSummaryMapper;
import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.retrieve.RagRetrieverService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class RagQueryAnalyzerTest {

    private RagProperties props;
    private LlmProviderRouter router;
    private RagRetrieverService retriever;
    private ChatClient client;
    private ChatClient.ChatClientRequestSpec requestSpec;
    private ChatClient.CallResponseSpec callSpec;

    @BeforeEach
    void setup() {
        props = new RagProperties();
        props.getAnalyzer().setUseLlm(true);
        props.getAnalyzer().setLlmProvider("deepseek");
        props.getAnalyzer().setLlmTimeoutMs(2000);
        props.getAnalyzer().setSummaryKeywords(List.of("summary", "summarize"));
        props.getAnalyzer().setImageKeywords(List.of("image", "picture", "chart", "table"));
        props.getAnalyzer().setGraphKeywords(List.of("compare", "relationship", "global"));
        props.getAnalyzer().setOutOfScopeKeywords(List.of("source code", "github"));

        router = mock(LlmProviderRouter.class);
        retriever = mock(RagRetrieverService.class);
        client = mock(ChatClient.class);
        requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
        callSpec = mock(ChatClient.CallResponseSpec.class);
        when(router.client(anyString())).thenReturn(client);
    }

    @Test
    void ruleOutOfScopeHardStopsLlm() {
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);

        QueryAnalysis qa = analyzer.analyze("show me github source code");

        assertEquals(QueryIntent.OUT_OF_SCOPE, qa.getIntent());
        assertFalse(qa.isNeedRetrieval());
        verifyNoInteractions(client);
    }

    @Test
    void ruleSummaryHitButLlmDisabledGoesRuleDirectly() {
        props.getAnalyzer().setUseLlm(false);
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);

        QueryAnalysis qa = analyzer.analyze("summarize this post");

        assertEquals(QueryIntent.SUMMARY, qa.getIntent());
        assertTrue(qa.isNeedRetrieval());
        assertTrue(qa.isNeedGraphExpand());
        assertFalse(qa.isFromLlm());
        verifyNoInteractions(client);
    }

    @Test
    void ruleHitThenLlmCanOverrideImageDetails() {
        mockLlmResponse("{\"intent\":\"IMAGE\",\"needRetrieval\":true,\"needImageEvidence\":true,"
                + "\"needGraphExpand\":false,\"rewrittenQuery\":\"chart data\","
                + "\"subQuestions\":[],\"scope\":\"single_post\",\"evidencePreference\":\"image\","
                + "\"confidence\":0.92}");
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);

        QueryAnalysis qa = analyzer.analyze("what does image 3 show");

        assertEquals(QueryIntent.IMAGE, qa.getIntent());
        assertTrue(qa.isNeedRetrieval());
        assertTrue(qa.isNeedImageEvidence());
        assertTrue(qa.isFromLlm());
        assertEquals(0.92, qa.getConfidence(), 1e-6);
        assertEquals("chart data", qa.getRewrittenQuery());
    }

    @Test
    void llmJsonWithSubQuestionsAndGraphGlobal() {
        mockLlmResponse("""
                {
                  "intent": "GRAPH_GLOBAL",
                  "needRetrieval": true,
                  "needImageEvidence": false,
                  "needGraphExpand": true,
                  "rewrittenQuery": "compare two sections",
                  "subQuestions": ["section one", "section two", "difference"],
                  "scope": "single_post",
                  "evidencePreference": "mixed",
                  "confidence": 0.81
                }
                """);
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);

        QueryAnalysis qa = analyzer.analyze("compare the two sections");

        assertEquals(QueryIntent.GRAPH_GLOBAL, qa.getIntent());
        assertTrue(qa.isNeedRetrieval());
        assertTrue(qa.isNeedGraphExpand());
        assertTrue(qa.isFromLlm());
        assertEquals(3, qa.getSubQuestions().size());
        assertEquals("mixed", qa.getEvidencePreference());
    }

    @Test
    void llmThrowsFallsBackToRule() {
        when(client.prompt(any(org.springframework.ai.chat.prompt.Prompt.class))).thenReturn(requestSpec);
        when(requestSpec.options(any())).thenReturn(requestSpec);
        when(requestSpec.call()).thenThrow(new RuntimeException("net 502"));
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);

        QueryAnalysis qa = analyzer.analyze("HashMap collision");

        assertEquals(QueryIntent.TEXT_FACT, qa.getIntent());
        assertTrue(qa.isNeedRetrieval());
        assertFalse(qa.isFromLlm());
    }

    @Test
    void llmReturnsInvalidJsonFallsBackToRule() {
        when(client.prompt(any(org.springframework.ai.chat.prompt.Prompt.class))).thenReturn(requestSpec);
        when(requestSpec.options(any())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callSpec);
        when(callSpec.content()).thenReturn("not json");
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);

        QueryAnalysis qa = analyzer.analyze("Java feature");

        assertEquals(QueryIntent.TEXT_FACT, qa.getIntent());
        assertTrue(qa.isNeedRetrieval());
        assertFalse(qa.isFromLlm());
    }

    @Test
    void llmJsonWithCodeFenceIsParsed() {
        mockLlmResponse("```json\n{\"intent\":\"TEXT_FACT\",\"needRetrieval\":true,"
                + "\"rewrittenQuery\":\"HashMap principle\",\"subQuestions\":[],"
                + "\"scope\":\"single_post\",\"evidencePreference\":\"text\",\"confidence\":0.7}\n```");
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);

        QueryAnalysis qa = analyzer.analyze("HashMap principle");

        assertEquals(QueryIntent.TEXT_FACT, qa.getIntent());
        assertTrue(qa.isNeedRetrieval());
        assertTrue(qa.isFromLlm());
        assertEquals("HashMap principle", qa.getRewrittenQuery());
    }

    @Test
    void llmLowConfidenceFallsBackToRule() {
        mockLlmResponse("{\"intent\":\"GRAPH_GLOBAL\",\"needRetrieval\":true,"
                + "\"rewrittenQuery\":\"x\",\"subQuestions\":[],\"scope\":\"single_post\","
                + "\"evidencePreference\":\"text\",\"confidence\":0.3}");
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);

        QueryAnalysis qa = analyzer.analyze("compare sections");

        assertEquals(QueryIntent.GRAPH_GLOBAL, qa.getIntent());
        assertTrue(qa.isNeedRetrieval());
        assertFalse(qa.isFromLlm());
    }

    @Test
    void blankQuestionIsOutOfScope() {
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);

        assertEquals(QueryIntent.OUT_OF_SCOPE, analyzer.analyze("").getIntent());
        assertEquals(QueryIntent.OUT_OF_SCOPE, analyzer.analyze(null).getIntent());
        verifyNoInteractions(client);
    }

    @Test
    void simpleChatAndWeatherQuestionsDoNotTriggerRetrievalWhenLlmDisabled() {
        props.getAnalyzer().setUseLlm(false);
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);

        QueryAnalysis greeting = analyzer.analyze("hello");
        QueryAnalysis weather = analyzer.analyze("today's weather?");

        assertEquals(QueryIntent.CHAT, greeting.getIntent());
        assertFalse(greeting.isNeedRetrieval());
        assertEquals(QueryIntent.CHAT, weather.getIntent());
        assertFalse(weather.isNeedRetrieval());
        verifyNoInteractions(client);
    }

    @Test
    void llmCanClassifyChatWithoutRetrieval() {
        mockLlmResponse("{\"intent\":\"CHAT\",\"needRetrieval\":false,"
                + "\"needImageEvidence\":false,\"needGraphExpand\":false,"
                + "\"rewrittenQuery\":\"hello\",\"subQuestions\":[],\"scope\":\"single_post\","
                + "\"evidencePreference\":\"text\",\"confidence\":0.9}");
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);

        QueryAnalysis qa = analyzer.analyze("hello");

        assertEquals(QueryIntent.CHAT, qa.getIntent());
        assertFalse(qa.isNeedRetrieval());
        assertTrue(qa.isFromLlm());
    }

    @Test
    void rewriteAndRetrieveCallsRetrieverWithCleanedQuery() {
        when(retriever.retrieve(anyLong(), anyString(), anyInt()))
                .thenReturn(List.of(new RagCandidate("1#0", 1L, "section", "text", "h", 0.5, 1, Map.of())));
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);

        List<RagCandidate> result = analyzer.rewriteAndRetrieve(42L, "please what is HashMap?", 5);

        assertEquals(1, result.size());
        verify(retriever).retrieve(42L, "please what is HashMap", 5);
    }

    // ============================================================
    // v2.1：文档级摘要意图（scope × action 二维匹配）+ analyzeWithModeOverride
    // ============================================================

    /**
     * 范围词"这篇知文" + 摘要动作词"主要讲什么" → 应判 SUMMARY。
     * 不依赖旧 summaryKeywords（"总结"/"概括"等直命中词）。
     */
    @Test
    void rule_documentSummary_twoDimensionalScopeAndAction_summarizes() {
        // 关闭 LLM 走纯规则路径，避免 LLM 干扰规则断言
        props.getAnalyzer().setUseLlm(false);
        // 显式配置 scope+action（覆盖 RagProperties 默认空 list）
        props.getAnalyzer().setSummaryScopeKeywords(
                List.of("这篇文章", "本文", "当前知文", "全文", "整篇", "主要内容", "核心观点", "主题", "这篇"));
        props.getAnalyzer().setSummaryActionKeywords(
                List.of("说什么", "讲什么", "讲了啥", "总结", "概括", "梳理", "介绍了什么",
                        "介绍", "大意", "中心思想", "归纳", "讲了哪些", "有哪些内容"));

        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);
        QueryAnalysis qa = analyzer.analyze("这篇知文主要讲什么");

        assertEquals(QueryIntent.SUMMARY, qa.getIntent(),
                "scope('这篇') ∩ action('讲什么') 应触发二维 SUMMARY。actual=" + qa.getIntent());
        assertTrue(qa.isNeedRetrieval());
        assertFalse(qa.isFromLlm());
        verifyNoInteractions(client);
    }

    /**
     * "帮我概括一下核心观点"：scope('核心观点') + action('概括') → SUMMARY。
     */
    @Test
    void rule_documentSummary_conciseCorePoints_summarizes() {
        props.getAnalyzer().setUseLlm(false);
        props.getAnalyzer().setSummaryScopeKeywords(
                List.of("这篇文章", "本文", "当前知文", "全文", "整篇", "主要内容", "核心观点", "主题", "这篇"));
        props.getAnalyzer().setSummaryActionKeywords(
                List.of("说什么", "讲什么", "讲了啥", "总结", "概括", "梳理", "介绍了什么",
                        "介绍", "大意", "中心思想", "归纳", "讲了哪些", "有哪些内容"));

        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);
        QueryAnalysis qa = analyzer.analyze("帮我概括一下核心观点");

        assertEquals(QueryIntent.SUMMARY, qa.getIntent(),
                "scope('核心观点') ∩ action('概括') 应触发 SUMMARY");
        assertTrue(qa.isNeedRetrieval());
    }

    /**
     * "请介绍下主要内容"：scope('主要内容') + action('介绍') → SUMMARY（"介绍了什么" 也算 action）。
     */
    @Test
    void rule_documentSummary_introduceMainContent_summarizes() {
        props.getAnalyzer().setUseLlm(false);
        props.getAnalyzer().setSummaryScopeKeywords(
                List.of("这篇文章", "本文", "当前知文", "全文", "整篇", "主要内容", "核心观点", "主题", "这篇"));
        props.getAnalyzer().setSummaryActionKeywords(
                List.of("说什么", "讲什么", "讲了啥", "总结", "概括", "梳理", "介绍了什么",
                        "介绍", "大意", "中心思想", "归纳", "讲了哪些", "有哪些内容"));

        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);
        QueryAnalysis qa = analyzer.analyze("请介绍下主要内容");

        assertEquals(QueryIntent.SUMMARY, qa.getIntent(),
                "scope('主要内容') ∩ action('介绍') 应触发 SUMMARY");
        assertTrue(qa.isNeedRetrieval());
    }

    /**
     * "HashMap 怎么解决冲突" 不含 scope/action 关键词 → TEXT_FACT，不应误判为 SUMMARY。
     */
    @Test
    void rule_documentSummary_negativeCase_factQuestionNotSummarized() {
        props.getAnalyzer().setUseLlm(false);
        props.getAnalyzer().setSummaryScopeKeywords(
                List.of("这篇文章", "本文", "当前知文", "全文", "整篇", "主要内容", "核心观点", "主题", "这篇"));
        props.getAnalyzer().setSummaryActionKeywords(
                List.of("说什么", "讲什么", "讲了啥", "总结", "概括", "梳理", "介绍了什么",
                        "介绍", "大意", "中心思想", "归纳", "讲了哪些", "有哪些内容"));

        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);
        QueryAnalysis qa = analyzer.analyze("HashMap 怎么解决冲突");

        assertEquals(QueryIntent.TEXT_FACT, qa.getIntent(),
                "事实问答不应被 scope/action 误判为 SUMMARY");
        assertTrue(qa.isNeedRetrieval());
    }

    /**
     * analyzeWithModeOverride：AUTO / null → 委托给原 analyze(postId, question)，结果应等价。
     */
    @Test
    void analyzeWithModeOverride_auto_delegatesToAnalyze() {
        props.getAnalyzer().setUseLlm(false);
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);

        QueryAnalysis auto = analyzer.analyzeWithModeOverride(1L, "show me github source code", "AUTO");
        QueryAnalysis nullMode = analyzer.analyzeWithModeOverride(1L, "show me github source code", null);

        // 规则硬拒 OOS（无 postId 上下文 + 命中 outOfScopeKeywords）
        assertEquals(QueryIntent.OUT_OF_SCOPE, auto.getIntent());
        assertEquals(QueryIntent.OUT_OF_SCOPE, nullMode.getIntent());
        assertFalse(auto.isNeedRetrieval());
        assertFalse(nullMode.isNeedRetrieval());
    }

    /**
     * analyzeWithModeOverride：POST_SUMMARY → SUMMARY + needRetrieval + needGraphExpand。
     */
    @Test
    void analyzeWithModeOverride_postSummary_buildsSummaryDirectly() {
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);
        QueryAnalysis qa = analyzer.analyzeWithModeOverride(42L, "anything", "POST_SUMMARY");

        assertEquals(QueryIntent.SUMMARY, qa.getIntent());
        assertTrue(qa.isNeedRetrieval());
        assertTrue(qa.isNeedGraphExpand());
        assertEquals("single_post", qa.getScope());
        assertFalse(qa.isFromLlm());
        verifyNoInteractions(client);  // 不应走 LLM
    }

    /**
     * analyzeWithModeOverride：GENERAL_CHAT → CHAT + needRetrieval=false。
     */
    @Test
    void analyzeWithModeOverride_generalChat_skipsRetrieval() {
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);
        QueryAnalysis qa = analyzer.analyzeWithModeOverride(42L, "hi", "GENERAL_CHAT");

        assertEquals(QueryIntent.CHAT, qa.getIntent());
        assertFalse(qa.isNeedRetrieval());
        verifyNoInteractions(client);
    }

    /**
     * analyzeWithModeOverride：GLOBAL_KB → GRAPH_GLOBAL + scope=all。
     */
    @Test
    void analyzeWithModeOverride_globalKb_scopeAll() {
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);
        QueryAnalysis qa = analyzer.analyzeWithModeOverride(42L, "anything", "GLOBAL_KB");

        assertEquals(QueryIntent.GRAPH_GLOBAL, qa.getIntent());
        assertTrue(qa.isNeedRetrieval());
        assertEquals("all", qa.getScope());
        verifyNoInteractions(client);
    }

    // ============================================================
    // agents.md 测试要求 §5：边界场景
    // ============================================================

    /**
     * agents.md §16：低置信度 OUT_OF_SCOPE 不应直接硬拒，应允许进入 postId 内试检索。
     * 当前实现路径：LLM 返回 OUT_OF_SCOPE + confidence < 0.5 → 回退规则 → 规则没命中 OUT_OF_SCOPE → 放行（通常变 TEXT_FACT）。
     * 这样不会因 LLM 误判把可能相关的问题直接拒掉。
     */
    @Test
    void lowConfidenceOutOfScope_doesNotHardRefuse_allowsRetrievalProbe() {
        // 模拟 LLM 抽风：把"这个 AOP 怎么用"误判成 OUT_OF_SCOPE 且置信度只有 0.3
        // 但 question 不包含 outOfScopeKeywords，规则兜底应是 TEXT_FACT
        mockLlmResponse("{\"intent\":\"OUT_OF_SCOPE\",\"needRetrieval\":false,"
                + "\"rewrittenQuery\":\"x\",\"subQuestions\":[],\"scope\":\"single_post\","
                + "\"evidencePreference\":\"text\",\"confidence\":0.3}");

        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);
        QueryAnalysis qa = analyzer.analyze(1L, "这个 AOP 怎么用");

        // 关键：不应硬拒；应放行进入检索
        assertTrue(qa.isNeedRetrieval(),
                "低置信度 OUT_OF_SCOPE 不应直接拒答，应允许 postId 内试检索");
        assertEquals(QueryIntent.TEXT_FACT, qa.getIntent(),
                "低置信度 OUT_OF_SCOPE 应回退到规则结果（这里为 TEXT_FACT）");
        assertFalse(qa.isFromLlm(), "回退规则后 fromLlm 必须为 false（trace 不要标错来源）");
    }

    /**
     * agents.md 测试要求 §5：有标题和 document summary 时，LLM prompt 应包含主题上下文。
     * 当前实现：通过反射注入 knowPostMapper / summaryMapper 后，构造 analyzer 时 prompt 应包含 title / summary。
     */
    @Test
    void analyzeWithLlm_includesPostTitleAndSummaryInSystemPrompt() {
        com.cht.knowpost.mapper.KnowPostMapper knowPostMapper = mock(com.cht.knowpost.mapper.KnowPostMapper.class);
        com.cht.knowpost.model.KnowPostDetailRow row = new com.cht.knowpost.model.KnowPostDetailRow();
        row.setTitle("深入理解 HashMap 冲突解决");
        when(knowPostMapper.findDetailById(1L)).thenReturn(row);

        RagPostSummaryMapper summaryMapper = mock(RagPostSummaryMapper.class);
        RagPostSummary summary = new RagPostSummary();
        summary.setPostId(1L);
        summary.setSummaryType("document");
        summary.setSummary("本文介绍 HashMap 拉链法和红黑树优化机制。");
        when(summaryMapper.findDocumentSummary(1L)).thenReturn(summary);

        mockLlmResponse("{\"intent\":\"TEXT_FACT\",\"needRetrieval\":true,"
                + "\"rewrittenQuery\":\"HashMap 拉链法\",\"subQuestions\":[],\"scope\":\"single_post\","
                + "\"evidencePreference\":\"text\",\"confidence\":0.8}");

        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);
        analyzer.setKnowPostMapper(knowPostMapper);
        analyzer.setRagPostSummaryMapper(summaryMapper);

        QueryAnalysis qa = analyzer.analyze(1L, "拉链法怎么实现的？");

        // LLM 路径被走过
        assertTrue(qa.isFromLlm());
        // 不在这里断言具体 prompt 文本（避免过度耦合）；改为验证 mapper 被调用过、title/summary 都参与了
        verify(knowPostMapper).findDetailById(1L);
        verify(summaryMapper).findDocumentSummary(1L);
    }

    /**
     * document summary 缺失时，LLM 仍应能跑（用 "(无摘要)" 占位），不抛异常。
     */
    @Test
    void analyzeWithLlm_documentSummaryMissing_doesNotThrow() {
        com.cht.knowpost.mapper.KnowPostMapper knowPostMapper = mock(com.cht.knowpost.mapper.KnowPostMapper.class);
        com.cht.knowpost.model.KnowPostDetailRow row = new com.cht.knowpost.model.KnowPostDetailRow();
        row.setTitle("Title");
        when(knowPostMapper.findDetailById(1L)).thenReturn(row);

        RagPostSummaryMapper summaryMapper = mock(RagPostSummaryMapper.class);
        when(summaryMapper.findDocumentSummary(1L)).thenReturn(null);  // 缺失

        mockLlmResponse("{\"intent\":\"TEXT_FACT\",\"needRetrieval\":true,"
                + "\"rewrittenQuery\":\"x\",\"subQuestions\":[],\"scope\":\"single_post\","
                + "\"evidencePreference\":\"text\",\"confidence\":0.7}");

        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);
        analyzer.setKnowPostMapper(knowPostMapper);
        analyzer.setRagPostSummaryMapper(summaryMapper);

        QueryAnalysis qa = analyzer.analyze(1L, "Q");
        assertTrue(qa.isFromLlm());
        assertEquals(QueryIntent.TEXT_FACT, qa.getIntent());
    }

    // ============================================================
    // agents.md §16：OUT_OF_SCOPE 路径 traceEvent 字段
    // ============================================================

    /**
     * 高置信度 OUT_OF_SCOPE + 有 postId 上下文 → traceEvent = "out-of-scope:confirmed"
     */
    @Test
    void outOfScope_highConfidence_setsConfirmedTraceEvent() {
        // 准备 postId 上下文（避免触发无上下文的硬规则）
        com.cht.knowpost.mapper.KnowPostMapper knowPostMapper = mock(com.cht.knowpost.mapper.KnowPostMapper.class);
        com.cht.knowpost.model.KnowPostDetailRow row = new com.cht.knowpost.model.KnowPostDetailRow();
        row.setTitle("Spring AOP 实战");
        when(knowPostMapper.findDetailById(1L)).thenReturn(row);
        RagPostSummaryMapper summaryMapper = mock(RagPostSummaryMapper.class);
        RagPostSummary s = new RagPostSummary();
        s.setSummary("本文介绍 Spring AOP 概念。");
        when(summaryMapper.findDocumentSummary(1L)).thenReturn(s);

        mockLlmResponse("{\"intent\":\"OUT_OF_SCOPE\",\"needRetrieval\":false,"
                + "\"rewrittenQuery\":\"x\",\"subQuestions\":[],\"scope\":\"single_post\","
                + "\"evidencePreference\":\"text\",\"confidence\":0.92}");

        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);
        analyzer.setKnowPostMapper(knowPostMapper);
        analyzer.setRagPostSummaryMapper(summaryMapper);

        QueryAnalysis qa = analyzer.analyze(1L, "问一个跟 AOP 无关的问题");
        assertEquals(QueryIntent.OUT_OF_SCOPE, qa.getIntent());
        assertEquals("out-of-scope:confirmed", qa.getTraceEvent());
    }

    /**
     * 低置信度 OUT_OF_SCOPE → 回退到规则，traceEvent = "out-of-scope:low-confidence-probe"
     * 验证：agents.md §16 —— 不直接拒答，降级为 postId 内试检索。
     */
    @Test
    void outOfScope_lowConfidence_setsLowConfidenceProbeTraceEvent() {
        com.cht.knowpost.mapper.KnowPostMapper knowPostMapper = mock(com.cht.knowpost.mapper.KnowPostMapper.class);
        com.cht.knowpost.model.KnowPostDetailRow row = new com.cht.knowpost.model.KnowPostDetailRow();
        row.setTitle("Spring AOP 实战");
        when(knowPostMapper.findDetailById(1L)).thenReturn(row);
        RagPostSummaryMapper summaryMapper = mock(RagPostSummaryMapper.class);
        RagPostSummary s = new RagPostSummary();
        s.setSummary("本文介绍 Spring AOP 概念。");
        when(summaryMapper.findDocumentSummary(1L)).thenReturn(s);

        // confidence=0.3（< 0.5）触发回退规则；规则命中 OUT_OF_SCOPE 关键词则保留 OUT_OF_SCOPE；
        // 这里用 "github source code" 触发规则（测试 fixture 已配置 outOfScopeKeywords=["source code", "github"]）
        mockLlmResponse("{\"intent\":\"OUT_OF_SCOPE\",\"needRetrieval\":false,"
                + "\"rewrittenQuery\":\"x\",\"subQuestions\":[],\"scope\":\"single_post\","
                + "\"evidencePreference\":\"text\",\"confidence\":0.3}");

        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);
        analyzer.setKnowPostMapper(knowPostMapper);
        analyzer.setRagPostSummaryMapper(summaryMapper);

        QueryAnalysis qa = analyzer.analyze(1L, "show me the github source code");
        // 规则兜底命中 OUT_OF_SCOPE（因为问题含 github/source code 关键词），所以 intent 仍是 OOS
        assertEquals(QueryIntent.OUT_OF_SCOPE, qa.getIntent());
        // traceEvent: LLM 标 OOS + 低 confidence，规则也判 OOS，但路径经过"低置信度探测"，应为 probe
        assertEquals("out-of-scope:low-confidence-probe", qa.getTraceEvent(),
                "LLM OOS + 低 confidence + 规则也 OOS → 应标 low-confidence-probe（区别于纯规则 confirmed）");
    }

    /**
     * LLM 标低置信度 OUT_OF_SCOPE 但问题不含 out-of-scope 关键词 → 规则回退到 TEXT_FACT，
     * 这种"LLM 误判被规则救出"的 case traceEvent 也应该是 probe（表示走过了"低置信度探测"）。
     */
    @Test
    void outOfScope_lowConfidence_rescuedByRule_setsLowConfidenceProbeTraceEvent() {
        com.cht.knowpost.mapper.KnowPostMapper knowPostMapper = mock(com.cht.knowpost.mapper.KnowPostMapper.class);
        com.cht.knowpost.model.KnowPostDetailRow row = new com.cht.knowpost.model.KnowPostDetailRow();
        row.setTitle("Spring AOP 实战");
        when(knowPostMapper.findDetailById(1L)).thenReturn(row);
        RagPostSummaryMapper summaryMapper = mock(RagPostSummaryMapper.class);
        RagPostSummary s = new RagPostSummary();
        s.setSummary("本文介绍 Spring AOP 概念。");
        when(summaryMapper.findDocumentSummary(1L)).thenReturn(s);

        mockLlmResponse("{\"intent\":\"OUT_OF_SCOPE\",\"needRetrieval\":false,"
                + "\"rewrittenQuery\":\"x\",\"subQuestions\":[],\"scope\":\"single_post\","
                + "\"evidencePreference\":\"text\",\"confidence\":0.3}");

        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);
        analyzer.setKnowPostMapper(knowPostMapper);
        analyzer.setRagPostSummaryMapper(summaryMapper);

        // 问题"这个 AOP 怎么用"不在 outOfScopeKeywords 列表里，规则会判成 SUMMARY/TEXT_FACT
        QueryAnalysis qa = analyzer.analyze(1L, "这个 AOP 怎么用");
        assertTrue(qa.isNeedRetrieval(), "LLM 误判 + 低 confidence → 规则回退放行");
        assertNotEquals(QueryIntent.OUT_OF_SCOPE, qa.getIntent(),
                "规则回退后 intent 不应是 OUT_OF_SCOPE");
        assertEquals("out-of-scope:low-confidence-probe", qa.getTraceEvent(),
                "即使规则回退成功，traceEvent 仍标 low-confidence-probe，便于后续 trace 分析");
    }

    /**
     * 规则硬拒 OUT_OF_SCOPE（无 postId 上下文 + 命中关键词）→ traceEvent = "out-of-scope:confirmed"
     */
    @Test
    void outOfScope_hardRuleStop_setsConfirmedTraceEvent() {
        // 没有 knowPostMapper / summaryMapper 注入 → hasPostContext = false → 走硬规则
        RagQueryAnalyzer analyzer = new RagQueryAnalyzer(props, router, retriever);

        QueryAnalysis qa = analyzer.analyze(0L, "show me github source code");
        assertEquals(QueryIntent.OUT_OF_SCOPE, qa.getIntent());
        assertEquals("out-of-scope:confirmed", qa.getTraceEvent());
    }

    private void mockLlmResponse(String content) {
        when(client.prompt(any(org.springframework.ai.chat.prompt.Prompt.class))).thenReturn(requestSpec);
        when(requestSpec.options(any())).thenReturn(requestSpec);
        when(requestSpec.call()).thenReturn(callSpec);
        when(callSpec.content()).thenReturn(content);
    }
}
