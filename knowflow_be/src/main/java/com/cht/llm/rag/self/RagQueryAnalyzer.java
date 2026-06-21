package com.cht.llm.rag.self;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cht.knowpost.mapper.KnowPostMapper;
import com.cht.knowpost.model.KnowPostDetailRow;
import com.cht.llm.LlmProviderRouter;
import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.memory.RagPostSummary;
import com.cht.llm.rag.memory.RagPostSummaryMapper;
import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.retrieve.RagRetrieverService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Self-RAG 的前置环节：判断问题类型，决定走哪条检索路径。
 *
 * ============================================================
 * 改造要点（v2，最终版，对齐用户描述）：
 *   1) 主方法签名：analyze(long postId, String question) — 由 RagOrchestrator.stream 把 postId 传进来。
 *   2) 主路径：Analyzer 自动从 KnowPostMapper 拿文章标题、从 RagPostSummaryMapper 拿文章摘要，
 *      把"用户问题 + 文章标题 + 文章摘要"一起喂给 LLM，让 LLM 看文章主题判断"问题是否与文章相关"。
 *   3) 上下文区分（改造重点）：
 *      - 有 postId 上下文（生产主路径）：OUT_OF_SCOPE 不再是硬规则，LLM 看主题判断。
 *      - 无 postId 上下文（RagEvalRunner 评测 / postId=0 / 测试场景）：保留 v1 老行为，
 *        OUT_OF_SCOPE 命中关键词就拒答，LLM 也不再翻案（向后兼容）。
 *   4) 规则兜底完全保留：useLlm=false / LLM 失败 / 超时 / 解析失败 / confidence < 0.5 一律回退规则。
 *   5) 兼容老调用：老构造方法 (props, router, retriever) 保留，老 analyze(String) 重载保留
 *      （内部委托 analyze(0L, String)，走纯规则路径）。
 *
 *   v2.1 增量（Analyzer + Verifier 改造）：
 *   6) 文档级摘要意图：ruleClassify 增加二维匹配（summaryScopeKeywords × summaryActionKeywords），
 *      覆盖"这篇文章主要讲什么"等"指向当前文章 + 摘要动作"的一类问法，而非硬编码具体问法。
 *   7) analyzeWithModeOverride(postId, question, mode)：给上游显式 mode 场景（如前端按钮 / MCP tool）
 *      提供跳过 LLM 的快路径；AUTO / null 委托原 analyze(postId, question)。
 * ============================================================
 */
@Slf4j
@Component
public class RagQueryAnalyzer {

    private final RagProperties props;
    private final LlmProviderRouter llmRouter;
    /** 注入是为了让 AnswerVerifier 之后的 rewrite 也能复用 retrieval */
    private final RagRetrieverService retrieverService;

    /** 可选依赖（setter 注入，生产环境 Spring 自动注入；测试环境不注入时主路径降级为纯规则）。 */
    private KnowPostMapper knowPostMapper;
    private RagPostSummaryMapper summaryMapper;

    /** 老构造方法（向后兼容，所有现有测试都用这个签名）。 */
    public RagQueryAnalyzer(RagProperties props, LlmProviderRouter llmRouter, RagRetrieverService retrieverService) {
        this.props = props;
        this.llmRouter = llmRouter;
        this.retrieverService = retrieverService;
    }

    @Autowired
    public void setKnowPostMapper(KnowPostMapper knowPostMapper) {
        this.knowPostMapper = knowPostMapper;
    }

    @Autowired
    public void setRagPostSummaryMapper(RagPostSummaryMapper summaryMapper) {
        this.summaryMapper = summaryMapper;
    }

    // ============================================================
    // System Prompt 模板
    // ============================================================

    /** 带文章主题上下文的 System Prompt（用于 analyze(long, String) 主路径）。
     *  注意：用 __TITLE__ / __SUMMARY__ 显式占位符，不走 String.format——
     *  title/summary 是不可信数据（DB 来源），含 `%s` / `%` 会破坏 format 模板甚至触发意外替换。 */
    private static final String ANALYZER_SYSTEM_PROMPT_TEMPLATE = """
            你是 RAG 系统的 Query Understanding 模块。当前用户正在阅读一篇文章，文章信息如下：
              - 标题：__TITLE__
              - 摘要：__SUMMARY__
            任务：判断用户问题是否需要基于这篇文章做检索才能回答。
            你必须只输出一个合法 JSON 对象，不要包含任何解释、Markdown 代码块、注释或多余文本。

            可选 intent：
              - TEXT_FACT    : 事实型（定义/字段/原因/API 用法），需要从文章找证据
              - SUMMARY      : 摘要型（总结/概括/整篇），需要把文章内容汇总
              - IMAGE        : 需要图/表里的证据
              - GRAPH_GLOBAL : 跨段对比/关系/主题
              - CHAT         : 寒暄/感谢/实时天气，不依赖任何文章
              - OUT_OF_SCOPE : 问题与当前文章主题无关（如问 GitHub 源码/部署细节/其他无关话题）

            判别标准：
              1. CHAT 永远是闲聊，直接判 CHAT
              2. OUT_OF_SCOPE 要看"问题是否与当前文章主题相关"（关键）：
                 - 问 Kafka 配置 → 文章是 Kafka 实战 → 合法（TEXT_FACT）
                 - 问 Kafka 配置 → 文章是 Spring 教程 → 离题（OUT_OF_SCOPE）
                 关键看问题主题与文章标题/摘要的匹配度
                 不要因为问题里出现某个技术词就直接判 OUT_OF_SCOPE，必须结合文章主题判断
              3. SUMMARY/IMAGE/GRAPH_GLOBAL 看用户问题的"动作词"和"范围词"
              4. 拿不准时倾向 TEXT_FACT + confidence 调低

            输出 schema：
            {
              "intent": "TEXT_FACT | SUMMARY | IMAGE | GRAPH_GLOBAL | CHAT | OUT_OF_SCOPE",
              "needRetrieval": true,
              "needImageEvidence": false,
              "needGraphExpand": false,
              "rewrittenQuery": "规范化后的检索问题，去掉口语词，保留核心实体",
              "subQuestions": [],
              "scope": "single_post | all",
              "evidencePreference": "text | image | table | mixed",
              "confidence": 0.0,
              "reasoning": "一句话说明判断依据（结合文章主题）"
            }
            """;

    /** 无文章上下文的 System Prompt（用于向后兼容的老 analyze(String) / postId=0）。 */
    private static final String ANALYZER_SYSTEM_PROMPT_NO_CONTEXT = """
            你是 RAG 系统的 Query Understanding 模块。任务：把用户问题分类成 JSON。
            你必须只输出一个合法 JSON 对象，不要包含任何解释、Markdown 代码块、注释或多余文本。

            可选 intent 及其判别标准：
              - TEXT_FACT     : 事实型，需要从单点/小段文本中直接找到答案
              - SUMMARY       : 摘要型
              - IMAGE         : 需要图片/图表/表格里的证据
              - GRAPH_GLOBAL  : 跨段落/跨章节的主题、关系、对比
              - CHAT          : 寒暄、感谢、简单交互、实时天气
              - OUT_OF_SCOPE  : 明显超出当前文档可回答范围（如问源码、问 GitHub、问项目部署细节）

            输出 schema：
            {
              "intent": "TEXT_FACT | SUMMARY | IMAGE | GRAPH_GLOBAL | CHAT | OUT_OF_SCOPE",
              "needRetrieval": true,
              "needImageEvidence": false,
              "needGraphExpand": false,
              "rewrittenQuery": "规范化后的检索问题",
              "subQuestions": [],
              "scope": "single_post",
              "evidencePreference": "text",
              "confidence": 0.0
            }

            注意：
              1) 分类不确定时倾向 TEXT_FACT，confidence < 0.6
              2) CHAT 和 OUT_OF_SCOPE 时 needRetrieval = false
            """;

    // ============================================================
    // 主入口
    // ============================================================

    /**
     * 主路径：判断用户问题是否需要基于 postId 这篇文章做检索。
     *
     * @param postId 文章 id；<=0 表示"无文章上下文"，降级为纯规则路径（保留 v1 老行为）
     * @param question 用户原始问题
     */
    public QueryAnalysis analyze(long postId, String question) {
        if (question == null || question.isBlank()) {
            QueryAnalysis qa = new QueryAnalysis();
            qa.setIntent(QueryIntent.OUT_OF_SCOPE);
            qa.setNeedRetrieval(false);
            return qa;
        }

        boolean hasPostContext = postId > 0 && knowPostMapper != null && summaryMapper != null;

        // === Step 1: 规则先挡明显情况 ===
        RuleResult rule = ruleClassify(question.toLowerCase(Locale.ROOT));

        // 上下文区分（改造重点）：
        //   - 无 postId 上下文：OUT_OF_SCOPE 硬规则，不再调 LLM（v1 老行为，向后兼容）
        //   - 有 postId 上下文：OUT_OF_SCOPE 不再硬规则，统一交给 LLM 看主题判断
        if (!hasPostContext && rule == RuleResult.OUT_OF_SCOPE) {
            log.debug("[RagQueryAnalyzer] 无 postId 上下文 + 命中 OUT_OF_SCOPE 关键词 → 硬规则拒答");
            QueryAnalysis qa = new QueryAnalysis();
            qa.setIntent(QueryIntent.OUT_OF_SCOPE);
            qa.setNeedRetrieval(false);
            qa.setRewrittenQuery(question);
            qa.setFromLlm(false);
            qa.setTraceEvent("out-of-scope:confirmed");
            return qa;
        }

        // === Step 2: 关闭 LLM 开关 → 走规则 ===
        if (!props.getAnalyzer().isUseLlm()) {
            QueryAnalysis qa = fromRule(rule, question);
            if (qa.getIntent() == QueryIntent.OUT_OF_SCOPE) {
                qa.setTraceEvent("out-of-scope:confirmed");
            }
            return qa;
        }

        // === Step 3: 调 LLM 做精细分类 + query rewrite + 子问题拆解 ===
        String postTitle = null;
        String postSummary = null;
        if (hasPostContext) {
            postTitle = loadPostTitle(postId);
            postSummary = loadPostSummary(postId);
            log.debug("[RagQueryAnalyzer] 主路径：postId={}, title={}, summary.len={}",
                    postId, postTitle, postSummary == null ? 0 : postSummary.length());
        } else {
            log.debug("[RagQueryAnalyzer] 兼容路径：postId={}，无 postId 上下文，走无主题 prompt", postId);
        }

        Optional<QueryAnalysis> llmResult = analyzeWithLlm(question, postTitle, postSummary);
        if (llmResult.isPresent()) {
            QueryAnalysis qa = llmResult.get();
            // 防御：LLM 输出 intent 为空 → 回退规则
            if (qa.getIntent() == null) {
                log.warn("[RagQueryAnalyzer] LLM 返回 intent 为空，回退规则。question={}", question);
                QueryAnalysis fallback = fromRule(rule, question);
                if (fallback.getIntent() == QueryIntent.OUT_OF_SCOPE) {
                    fallback.setTraceEvent("out-of-scope:confirmed");
                }
                return fallback;
            }
            // 防御：CHAT / OUT_OF_SCOPE 时 needRetrieval = false
            if (qa.getIntent() == QueryIntent.CHAT || qa.getIntent() == QueryIntent.OUT_OF_SCOPE) {
                qa.setNeedRetrieval(false);
            }
            // 置信度 < 0.5 → 回退规则（防止 LLM 抽风把 SUMMARY 标成 TEXT_FACT）
            // agents.md §16：低置信度 OUT_OF_SCOPE 不直接硬拒，应允许 postId 内试检索一次
            //   - 当 LLM 抽风把"看起来相关"的问题标成 OOS + 低 confidence 时，
            //     落到规则兜底；规则可能返回 TEXT_FACT（"被规则救出"，可继续检索探测），
            //     也可能返回 OUT_OF_SCOPE（规则也认 OOS，问题确实不像本文）。
            //   - 两种 case 都应标 "out-of-scope:low-confidence-probe"，因为路径经过了
            //     "LLM 抽风 → 低置信度 → 规则兜底"这一探测过程；与硬规则 / 高置信度的 confirmed 区分开。
            if (qa.getConfidence() != null && qa.getConfidence() < 0.5) {
                log.debug("[RagQueryAnalyzer] LLM confidence={} 偏低，回退规则", qa.getConfidence());
                QueryAnalysis fallback = fromRule(rule, question);
                fallback.setFromLlm(false);
                if (qa.getIntent() == QueryIntent.OUT_OF_SCOPE) {
                    fallback.setTraceEvent("out-of-scope:low-confidence-probe");
                }
                return fallback;
            }
            qa.setFromLlm(true);
            // 高置信度 OUT_OF_SCOPE → confirmed
            if (qa.getIntent() == QueryIntent.OUT_OF_SCOPE) {
                qa.setTraceEvent("out-of-scope:confirmed");
            }
            return qa;
        }

        // === Step 4: LLM 失败 → 规则兜底 ===
        log.debug("[RagQueryAnalyzer] LLM 不可用，回退规则。question={}", question);
        QueryAnalysis qa = fromRule(rule, question);
        if (qa.getIntent() == QueryIntent.OUT_OF_SCOPE) {
            qa.setTraceEvent("out-of-scope:confirmed");
        }
        return qa;
    }

    /**
     * 向后兼容的老方法：postId = 0，走纯规则路径。
     * RagEvalRunner / 现有测试如果调这个方法，行为与 v1 完全等价。
     */
    public QueryAnalysis analyze(String question) {
        return analyze(0L, question);
    }

    /**
     * 按外部指定 mode 直接构造 QueryAnalysis，跳过 LLM。
     * 给上游 Orchestrator 在已知用户意图的场景（如前端显式选了"总结这篇"按钮、或 MCP tool call 显式指定模式）使用。
     *
     * mode 映射：
     *   - POST_SUMMARY  → SUMMARY, needRetrieval=true,  needGraphExpand=true
     *   - STRICT_POST   → TEXT_FACT, needRetrieval=true, scope=single_post（严格单篇事实问答）
     *   - GLOBAL_KB     → GRAPH_GLOBAL, needRetrieval=true, scope=all（跨文章主题）
     *   - MCP_TOOL      → TEXT_FACT（待 MCP 接入；现在跟 STRICT_POST 一致）
     *   - GENERAL_CHAT  → CHAT, needRetrieval=false
     *   - AUTO / null   → 委托给 analyze(postId, question) 走规则+LLM 主路径
     *   - 其它 / 空白   → 同样委托 AUTO
     */
    public QueryAnalysis analyzeWithModeOverride(long postId, String question, String mode) {
        if (mode == null) {
            return analyze(postId, question);
        }
        String m = mode.trim().toUpperCase(Locale.ROOT);
        QueryAnalysis qa = new QueryAnalysis();
        qa.setRewrittenQuery(question);
        qa.setFromLlm(false);
        switch (m) {
            case "POST_SUMMARY" -> {
                qa.setIntent(QueryIntent.SUMMARY);
                qa.setNeedRetrieval(true);
                qa.setNeedGraphExpand(true);
                qa.setNeedImageEvidence(false);
                qa.setScope("single_post");
                qa.setEvidencePreference("text");
            }
            case "STRICT_POST" -> {
                qa.setIntent(QueryIntent.TEXT_FACT);
                qa.setNeedRetrieval(true);
                qa.setNeedGraphExpand(false);
                qa.setNeedImageEvidence(false);
                qa.setScope("single_post");
                qa.setEvidencePreference("text");
            }
            case "GLOBAL_KB" -> {
                qa.setIntent(QueryIntent.GRAPH_GLOBAL);
                qa.setNeedRetrieval(true);
                qa.setNeedGraphExpand(true);
                qa.setNeedImageEvidence(false);
                qa.setScope("all");
                qa.setEvidencePreference("mixed");
            }
            case "MCP_TOOL" -> {
                qa.setIntent(QueryIntent.TEXT_FACT);
                qa.setNeedRetrieval(true);
                qa.setNeedGraphExpand(false);
                qa.setNeedImageEvidence(false);
                qa.setScope("single_post");
                qa.setEvidencePreference("text");
            }
            case "GENERAL_CHAT" -> {
                qa.setIntent(QueryIntent.CHAT);
                qa.setNeedRetrieval(false);
                qa.setNeedGraphExpand(false);
                qa.setNeedImageEvidence(false);
                qa.setScope("single_post");
                qa.setEvidencePreference("text");
            }
            case "AUTO" -> {
                return analyze(postId, question);
            }
            default -> {
                log.debug("[RagQueryAnalyzer] analyzeWithModeOverride 收到未知 mode={}，委托 AUTO 路径", mode);
                return analyze(postId, question);
            }
        }
        return qa;
    }

    // ============================================================
    // 私有辅助方法：加载文章主题上下文
    // ============================================================

    private String loadPostTitle(long postId) {
        if (knowPostMapper == null) return null;
        try {
            KnowPostDetailRow row = knowPostMapper.findDetailById(postId);
            return row == null || row.getTitle() == null ? null : row.getTitle();
        } catch (Exception e) {
            log.warn("[RagQueryAnalyzer] 加载文章标题失败 postId={}: {}", postId, e.getMessage());
            return null;
        }
    }

    private String loadPostSummary(long postId) {
        if (summaryMapper == null) return null;
        try {
            RagPostSummary s = summaryMapper.findDocumentSummary(postId);
            return s == null || s.getSummary() == null ? null : s.getSummary();
        } catch (Exception e) {
            log.warn("[RagQueryAnalyzer] 加载文章摘要失败 postId={}: {}", postId, e.getMessage());
            return null;
        }
    }

    // ============================================================
    // LLM 调用
    // ============================================================

    /** 老方法（向后兼容）：不带主题上下文调 LLM。 */
    public Optional<QueryAnalysis> analyzeWithLlm(String question) {
        return analyzeWithLlm(question, null, null);
    }

    /** 带主题上下文的 LLM 调用。 */
    public Optional<QueryAnalysis> analyzeWithLlm(String question, String postTitle, String postSummary) {
        String provider = props.getAnalyzer().getLlmProvider();
        ChatClient client = llmRouter.client(provider);
        if (client == null) {
            log.warn("[RagQueryAnalyzer] llm provider={} 拿不到 client，跳过 LLM。", provider);
            return Optional.empty();
        }
        RagProperties.Analyzer a = props.getAnalyzer();

        String systemPrompt;
        if (postTitle != null || postSummary != null) {
            String title = postTitle == null ? "(无标题)" : postTitle;
            String summary = postSummary == null ? "(无摘要)" : postSummary;
            // 截断摘要（防御：postSummary 可能很长，prompt token 太贵）
            if (summary.length() > 800) {
                summary = summary.substring(0, 800) + "...";
            }
            // 用显式占位符替换（不走 String.format）——title/summary 是不可信数据，
            // 含 `%` 会破坏 format 模板甚至触发意外替换。
            systemPrompt = ANALYZER_SYSTEM_PROMPT_TEMPLATE
                    .replace("__TITLE__", title)
                    .replace("__SUMMARY__", summary);
        } else {
            systemPrompt = ANALYZER_SYSTEM_PROMPT_NO_CONTEXT;
        }

        Prompt prompt = new Prompt(
                java.util.List.of(
                        new org.springframework.ai.chat.messages.SystemMessage(systemPrompt),
                        new org.springframework.ai.chat.messages.UserMessage(question)
                )
        );
        try {
            int timeoutMs = a.getLlmTimeoutMs() > 0 ? a.getLlmTimeoutMs() : 8000;
            CompletableFuture<String> future = CompletableFuture.supplyAsync(() ->
                    client.prompt(prompt)
                            .options(buildOptions(provider))
                            .call()
                            .content()
            );
            String content = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            return parseLlmJson(content, question);
        } catch (TimeoutException te) {
            log.warn("[RagQueryAnalyzer] LLM 调用超时 ({} ms)", a.getLlmTimeoutMs());
            return Optional.empty();
        } catch (Exception e) {
            log.warn("[RagQueryAnalyzer] LLM 调用失败：{}", e.getMessage());
            return Optional.empty();
        }
    }

    private org.springframework.ai.chat.prompt.ChatOptions buildOptions(String provider) {
        return org.springframework.ai.openai.OpenAiChatOptions.builder()
                .temperature(props.getAnalyzer().getLlmTemperature())
                .maxTokens(props.getAnalyzer().getLlmMaxTokens())
                .build();
    }

    /** 把 LLM 返回的字符串解析成 QueryAnalysis。 */
    private Optional<QueryAnalysis> parseLlmJson(String raw, String fallbackQuery) {
        if (raw == null || raw.isBlank()) return Optional.empty();
        String content = raw.trim();
        if (content.startsWith("```")) {
            int firstNewline = content.indexOf('\n');
            if (firstNewline > 0) content = content.substring(firstNewline + 1);
            if (content.endsWith("```")) content = content.substring(0, content.length() - 3);
            content = content.trim();
        }
        int firstBrace = content.indexOf('{');
        int lastBrace = content.lastIndexOf('}');
        if (firstBrace < 0 || lastBrace <= firstBrace) {
            log.warn("[RagQueryAnalyzer] LLM 返回找不到 JSON 对象：{}", abbreviate(content));
            return Optional.empty();
        }
        String json = content.substring(firstBrace, lastBrace + 1);

        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode node = mapper.readTree(json);
            QueryAnalysis qa = new QueryAnalysis();
            qa.setIntent(parseIntent(node.path("intent").asText(null)));
            if (node.has("needRetrieval")) {
                qa.setNeedRetrieval(node.path("needRetrieval").asBoolean(true));
            } else {
                QueryIntent i = qa.getIntent();
                qa.setNeedRetrieval(i != QueryIntent.CHAT && i != QueryIntent.OUT_OF_SCOPE);
            }
            qa.setNeedImageEvidence(node.path("needImageEvidence").asBoolean(false));
            qa.setNeedGraphExpand(node.path("needGraphExpand").asBoolean(false));
            String rewritten = node.path("rewrittenQuery").asText(null);
            qa.setRewrittenQuery((rewritten == null || rewritten.isBlank()) ? fallbackQuery : rewritten);
            List<String> subs = new ArrayList<>();
            JsonNode subsNode = node.path("subQuestions");
            if (subsNode.isArray()) {
                Iterator<JsonNode> it = subsNode.elements();
                while (it.hasNext()) {
                    String s = it.next().asText(null);
                    if (s != null && !s.isBlank()) subs.add(s.trim());
                }
            }
            qa.setSubQuestions(subs);
            String scope = node.path("scope").asText("single_post");
            qa.setScope(scope.isBlank() ? "single_post" : scope);
            String pref = node.path("evidencePreference").asText("text");
            qa.setEvidencePreference(pref.isBlank() ? "text" : pref);
            JsonNode conf = node.path("confidence");
            qa.setConfidence(conf.isNumber() ? conf.asDouble() : null);
            // reasoning 字段
            String reasoning = node.path("reasoning").asText(null);
            if (reasoning != null && !reasoning.isBlank()) {
                log.debug("[RagQueryAnalyzer] LLM reasoning: {}", reasoning);
            }
            return Optional.of(qa);
        } catch (Exception e) {
            log.warn("[RagQueryAnalyzer] LLM JSON 解析失败：{}，原始内容：{}", e.getMessage(), abbreviate(json));
            return Optional.empty();
        }
    }

    private static QueryIntent parseIntent(String s) {
        if (s == null) return null;
        try {
            return QueryIntent.valueOf(s.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String abbreviate(String s) {
        if (s == null) return "";
        return s.length() > 200 ? s.substring(0, 200) + "..." : s;
    }

    // ====================== 规则兜底部分（保持原 MVP 行为） ======================

    private enum RuleResult { OUT_OF_SCOPE, CHAT, SUMMARY, IMAGE, GRAPH_GLOBAL, TEXT_FACT }

    private RuleResult ruleClassify(String qLower) {
        if (isDirectNoRetrievalQuestion(qLower)) {
            return RuleResult.CHAT;
        }
        if (containsAnyFromList(qLower, props.getAnalyzer().getOutOfScopeKeywords())) {
            return RuleResult.OUT_OF_SCOPE;
        }
        // 文档级摘要意图：范围词 × 摘要动作词 二维匹配。
        // 与下方 getSummaryKeywords() 是 OR 兜底关系：
        //   - 旧路径（summaryKeywords）：动作词直接命中（"总结一下"）→ SUMMARY
        //   - 新路径（scope × action）："这篇文章主要讲什么" 这类"指向当前文章"+"摘要动作"的组合也 → SUMMARY
        // 这样覆盖"一类问法"（任何 范围词 ∈ scope ∩ 动作词 ∈ action）而非硬编码具体问法。
        if (isDocumentSummaryIntent(qLower)) {
            return RuleResult.SUMMARY;
        }
        if (containsAnyFromList(qLower, props.getAnalyzer().getSummaryKeywords())) {
            return RuleResult.SUMMARY;
        }
        if (containsAnyFromList(qLower, props.getAnalyzer().getImageKeywords())) {
            return RuleResult.IMAGE;
        }
        if (containsAnyFromList(qLower, props.getAnalyzer().getGraphKeywords())) {
            return RuleResult.GRAPH_GLOBAL;
        }
        return RuleResult.TEXT_FACT;
    }

    /**
     * 文档级摘要意图判定：question 同时命中"范围词"（指向当前文章/全文）+ "摘要动作词"（讲/介绍/总结/概括…）。
     * 两个集合任一项命中即可，二维匹配设计：调任一边集合都能扩展覆盖一类问法。
     */
    private boolean isDocumentSummaryIntent(String qLower) {
        if (qLower == null) return false;
        RagProperties.Analyzer a = props.getAnalyzer();
        return containsAnyFromList(qLower, a.getSummaryScopeKeywords())
                && containsAnyFromList(qLower, a.getSummaryActionKeywords());
    }

    private static boolean isDirectNoRetrievalQuestion(String qLower) {
        if (qLower == null) {
            return true;
        }
        String q = qLower.trim();
        if (q.isEmpty()) {
            return true;
        }
        if (q.matches("(?i)^(hi|hello|hey|thanks|thank you|ok|test)$")) {
            return true;
        }
        if (q.contains("weather")) {
            return true;
        }
        return q.equals("你好")
                || q.equals("您好")
                || q.equals("嗨")
                || q.equals("在吗")
                || q.contains("今天天气")
                || q.contains("天气怎么样");
    }

    private static QueryAnalysis fromRule(RuleResult r, String question) {
        return switch (r) {
            case SUMMARY -> withRewrite(QueryIntent.SUMMARY, true, false, true, question);
            case IMAGE -> withRewrite(QueryIntent.IMAGE, true, true, false, question);
            case GRAPH_GLOBAL -> withRewrite(QueryIntent.GRAPH_GLOBAL, true, false, true, question);
            case CHAT -> withRewrite(QueryIntent.CHAT, false, false, false, question);
            case TEXT_FACT -> withRewrite(QueryIntent.TEXT_FACT, true, false, false, question);
            default -> {
                QueryAnalysis a = new QueryAnalysis();
                a.setIntent(QueryIntent.OUT_OF_SCOPE);
                a.setNeedRetrieval(false);
                a.setRewrittenQuery(question);
                yield a;
            }
        };
    }

    /** 二次检索：CRAG 决定 REWRITE_AND_RETRY 时使用。 */
    public List<RagCandidate> rewriteAndRetrieve(long postId, String original) {
        return rewriteAndRetrieve(postId, original, -1);
    }

    public List<RagCandidate> rewriteAndRetrieve(long postId, String original, int topK) {
        String cleaned = original
                .replace("请问", "")
                .replace("帮我", "")
                .replace("什么是", "")
                .replace("?", "")
                .replace("？", "")
                .trim();
        return retrieverService.retrieve(postId, cleaned, topK);
    }

    private static QueryAnalysis withRewrite(QueryIntent intent, boolean need, boolean img, boolean graph, String q) {
        QueryAnalysis a = new QueryAnalysis();
        a.setIntent(intent);
        a.setNeedRetrieval(need);
        a.setNeedImageEvidence(img);
        a.setNeedGraphExpand(graph);
        a.setRewrittenQuery(q);
        return a;
    }

    private static boolean containsAnyFromList(String s, List<String> keys) {
        if (keys == null) return false;
        for (String k : keys) {
            if (k == null) continue;
            if (s.contains(k.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }
}
