package com.cht.llm.rag;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.memory.RagChatContext;
import com.cht.llm.rag.prompt.RagPromptBuilder;
import com.cht.llm.rag.retrieve.RagEvidenceResult;
import com.cht.llm.rag.retrieve.RagEvidenceWorkflow;
import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.self.AnswerVerifier;
import com.cht.llm.rag.self.QueryAnalysis;
import com.cht.llm.rag.self.QueryIntent;
import com.cht.llm.rag.self.RagQueryAnalyzer;
import com.cht.llm.rag.stream.RagStreamEvent;
import com.cht.llm.rag.trace.RagTraceLogger;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.deepseek.DeepSeekChatOptions;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * RAG 总编排器（v2 瘦身版）。
 *
 * ============================================================
 * 改造（v2，按用户方案）：
 *   RagOrchestrator.stream() 不再写"召回、评估、改写、扩展、拒答"的 if-else 大泥球，
 *   这部分逻辑全部委托给 RagEvidenceWorkflow。Orchestrator 只保留总流程：
 *
 *   1) trace 初始化
 *   2) 意图分析（RagQueryAnalyzer.analyze）→ 决定要不要走检索
 *   3) needRetrieval=false 分支：
 *      - CHAT       → 走 streamDirectAnswer 用普通 LLM 直接答
 *      - OUT_OF_SCOPE → 拒答
 *   4) needRetrieval=true：
 *      - ensureIndexed(postId) 索引保障
 *      - RagEvidenceWorkflow.run(...) 拿最终 evidence
 *      - evidence 为空 → 拒答
 *      - evidence 非空 → PromptBuilder 构建 prompt → LLM 流式生成 → AnswerVerifier 校验
 * ============================================================
 *
 * 好处：
 *   - stream() 从 280 行缩到 100 行以内
 *   - 证据链路改动只影响 RagEvidenceWorkflow,不影响 Orchestrator
 *   - 证据链路可以独立测试、独立开关
 *
 * v2 改造（用户最终决定）：
 *   LLM prompt 不再要求输出 [chunkId=...] / References 段，token 流本身就是用户可见正文。
 *   引用 chunkId 列表改由 evidence 候选（RagCandidate）提供，作为开发诊断字段：
 *     - RagStreamEvent.Decision.citations 携带 evidence 命中 chunkId
 *     - RagStreamEvent.Evidence 携带 chunkId/score/source/text
 *     - RagStreamEvent.Verifier 携带校验原因
 *     - RagStreamEvent.Meta.traceId 携带追踪 ID
 *   用户答案（流 token 拼接）和诊断字段严格分离：
 *     - 答：仅 RagStreamEvent.Token 事件
 *     - 诊断：Evidence / Decision / Verifier / Meta 事件
 *   前端默认只渲染 token 拼成 answer；调试模式（开发 / 排查时）才显示诊断字段。
 *
 * P4 改造：
 *   SUMMARY / GRAPH_GLOBAL intent 时 effectiveMaxTokens 取 props.summaryMaxTokens，
 *   TEXT_FACT / IMAGE / CHAT 等仍走 maxTokens。
 * ============================================================
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagOrchestrator {

    private static final String OUT_OF_SCOPE_REFUSAL =
            "\u5f53\u524d\u95ee\u9898\u4e0d\u5728\u672c\u77e5\u6587\u53ef\u56de\u7b54\u8303\u56f4\u5185\u3002";
    private static final String NO_EVIDENCE_REFUSAL =
            "\u5f53\u524d\u77e5\u6587\u6ca1\u6709\u8db3\u591f\u4f9d\u636e\u3002";

    /**
     * v2 移除：P3 时代用来从 References 段抽 chunkId 的两个 Pattern。
     * 现在 LLM prompt 不要求输出 chunkId / References 段，token 流本身就是用户可见正文，
     * 引用 chunkId 列表改由 evidence 候选（RagCandidate）提供。
     */

    private final RagIndexService indexService;
    private final RagQueryAnalyzer queryAnalyzer;
    private final RagEvidenceWorkflow evidenceWorkflow;
    private final RagPromptBuilder promptBuilder;
    private final AnswerVerifier verifier;
    private final RagTraceLogger trace;
    private final ChatClient chatClient;
    private final RagProperties props;

    public Flux<String> stream(long postId, String question) {
        return stream(postId, question, (String) null, -1, -1);
    }

    public Flux<String> stream(long postId, String question, int topK, int maxTokens) {
        return stream(postId, question, (String) null, topK, maxTokens);
    }

    public Flux<String> stream(long postId, String question, String modeOverride, int topK, int maxTokens) {
        return stream(postId, question, modeOverride, topK, maxTokens, RagChatContext.empty());
    }

    public Flux<String> stream(long postId, String question, int topK, int maxTokens, RagChatContext chatContext) {
        return stream(postId, question, null, topK, maxTokens, chatContext);
    }

    public Flux<RagStreamEvent> streamEvents(long postId, String question, String modeOverride, int topK, int maxTokens) {
        return streamEvents(postId, question, modeOverride, topK, maxTokens, RagChatContext.empty());
    }

    public Flux<RagStreamEvent> streamEvents(long postId,
                                             String question,
                                             String modeOverride,
                                             int topK,
                                             int maxTokens,
                                             RagChatContext chatContext) {
        String traceId = trace.newTraceId();
        trace.log(traceId, Map.of(
                "stage", "start",
                "postId", postId,
                "question", question,
                "modeOverride", modeOverride == null ? "" : modeOverride,
                "conversationId", chatContext == null ? "" : String.valueOf(chatContext.conversationId()),
                "requestTopK", topK,
                "requestMaxTokens", maxTokens));

        QueryAnalysis analysis;
        if (modeOverride != null && !modeOverride.trim().isEmpty()) {
            log.info("[RagOrchestrator] using modeOverride={} for postId={}", modeOverride, postId);
            analysis = queryAnalyzer.analyzeWithModeOverride(postId, question, modeOverride);
        } else {
            analysis = queryAnalyzer.analyze(postId, question);
        }

        if (!analysis.isNeedRetrieval()) {
            if (analysis.getIntent() == QueryIntent.OUT_OF_SCOPE) {
                trace.logDecision(traceId, postId, intentName(analysis), List.of(),
                        "REFUSE_OUT_OF_SCOPE", 0.0, "REFUSE");
                return Flux.just(
                        RagStreamEvent.token(OUT_OF_SCOPE_REFUSAL),
                        decisionEventData(analysis, modeOverride, "REFUSE_OUT_OF_SCOPE", 0, "intent=OUT_OF_SCOPE"),
                        RagStreamEvent.done());
            }
            return streamDirectAnswerEvents(traceId, postId, question, analysis, maxTokens, chatContext, modeOverride);
        }

        try {
            indexService.ensureIndexed(postId);
        } catch (Exception e) {
            log.warn("ensureIndexed failed: {}", e.getMessage());
        }

        RagEvidenceResult evidence = evidenceWorkflow.run(postId, question, analysis, topK);
        trace.log(traceId, Map.of(
                "stage", "evidence-workflow",
                "decision", evidence.decision().name(),
                "confidence", evidence.confidence(),
                "reason", evidence.reason(),
                "trace", evidence.trace(),
                "chunkIds", evidence.chunkIds()
        ));

        if (evidence.isRefuse()) {
            int candidateCount = evidence.chunkIds() == null ? 0 : evidence.chunkIds().size();
            String reason = evidence.reason() == null ? "" : evidence.reason();
            trace.logDecision(traceId, postId, intentName(analysis), List.of(),
                    "REFUSE_NO_EVIDENCE", evidence.confidence(), "REFUSE");
            return Flux.just(
                    RagStreamEvent.evidence(List.of()),
                    RagStreamEvent.token(NO_EVIDENCE_REFUSAL),
                    decisionEventData(analysis, modeOverride, "REFUSE_NO_EVIDENCE", candidateCount, reason),
                    RagStreamEvent.done());
        }

        List<RagCandidate> candidates = evidence.candidates() == null ? List.of() : evidence.candidates();
        return Flux.concat(
                Flux.<RagStreamEvent>just(RagStreamEvent.evidence(candidates)),
                streamGenerateEvents(traceId, postId, question, analysis, candidates, maxTokens, chatContext, modeOverride));
    }

    public Flux<String> stream(long postId,
                               String question,
                               String modeOverride,
                               int topK,
                               int maxTokens,
                               RagChatContext chatContext) {
        String traceId = trace.newTraceId();
        trace.log(traceId, Map.of(
                "stage", "start",
                "postId", postId,
                "question", question,
                "modeOverride", modeOverride == null ? "" : modeOverride,
                "conversationId", chatContext == null ? "" : String.valueOf(chatContext.conversationId()),
                "requestTopK", topK,
                "requestMaxTokens", maxTokens));

        // ==================== Stage 1: 意图分析 ====================
        QueryAnalysis analysis;
        if (modeOverride != null && !modeOverride.trim().isEmpty()) {
            log.info("[RagOrchestrator] using modeOverride={} for postId={}", modeOverride, postId);
            analysis = queryAnalyzer.analyzeWithModeOverride(postId, question, modeOverride);
        } else {
            analysis = queryAnalyzer.analyze(postId, question);
        }
        if (!analysis.isNeedRetrieval()) {
            if (analysis.getIntent() == QueryIntent.OUT_OF_SCOPE) {
                trace.logDecision(traceId, postId, intentName(analysis), List.of(),
                        "REFUSE_OUT_OF_SCOPE", 0.0, "REFUSE");
                return Flux.concat(
                        Flux.just(OUT_OF_SCOPE_REFUSAL),
                        Flux.just(decisionEvent(analysis, modeOverride, "REFUSE_OUT_OF_SCOPE", 0, "intent=OUT_OF_SCOPE"))
                );
            }
            return streamDirectAnswer(traceId, postId, question, analysis, maxTokens, chatContext);
        }

        // ==================== Stage 2: 索引保障 ====================
        try {
            indexService.ensureIndexed(postId);
        } catch (Exception e) {
            log.warn("ensureIndexed failed: {}", e.getMessage());
        }

        // ==================== Stage 3: 证据链路（委托给 RagEvidenceWorkflow）====================
        RagEvidenceResult evidence = evidenceWorkflow.run(postId, question, analysis, topK);

        trace.log(traceId, Map.of(
                "stage", "evidence-workflow",
                "decision", evidence.decision().name(),
                "confidence", evidence.confidence(),
                "reason", evidence.reason(),
                "trace", evidence.trace(),
                "chunkIds", evidence.chunkIds()
        ));

        if (evidence.isRefuse()) {
            trace.logDecision(traceId, postId, intentName(analysis), List.of(),
                    "REFUSE_NO_EVIDENCE", evidence.confidence(), "REFUSE");
            return Flux.concat(
                    Flux.just(NO_EVIDENCE_REFUSAL),
                    Flux.just(decisionEvent(analysis, modeOverride, "REFUSE_NO_EVIDENCE",
                            evidence.chunkIds() == null ? 0 : evidence.chunkIds().size(),
                            evidence.reason() == null ? "" : evidence.reason()))
            );
        }

        // ==================== Stage 4: Prompt 构建 + LLM 流式生成 ====================
        return streamGenerate(traceId, postId, question, analysis, evidence.candidates(), maxTokens, chatContext, modeOverride);
    }

    // ============================================================
    // 私有：直接答（不走检索）
    // ============================================================

    private Flux<String> streamDirectAnswer(String traceId,
                                            long postId,
                                            String question,
                                            QueryAnalysis analysis,
                                            int maxTokens,
                                            RagChatContext chatContext) {
        int effectiveMaxTokens = resolveMaxTokens(analysis, maxTokens);
        Flux<String> stream = chatClient
                .prompt()
                .system(promptBuilder.buildDirectSystemPrompt())
                .user(promptBuilder.buildDirectUserPrompt(
                        analysis,
                        question,
                        chatContext == null ? RagChatContext.empty() : chatContext))
                .options(DeepSeekChatOptions.builder()
                        .model(props.getGeneration().getModelName())
                        .temperature(props.getGeneration().getTemperature())
                        .maxTokens(effectiveMaxTokens)
                        .build())
                .stream()
                .content();

        return userVisibleTokenStream(stream).collectList().flatMapMany(chunks -> {
            trace.logDecision(traceId, postId, intentName(analysis), List.of(),
                    "DIRECT_ANSWER", 1.0, "ANSWER");
            return Flux.fromIterable(chunks);
        });
    }

    private Flux<RagStreamEvent> streamDirectAnswerEvents(String traceId,
                                                          long postId,
                                                          String question,
                                                          QueryAnalysis analysis,
                                                          int maxTokens,
                                                          RagChatContext chatContext,
                                                          String modeOverride) {
        int effectiveMaxTokens = resolveMaxTokens(analysis, maxTokens);
        Flux<String> stream = chatClient
                .prompt()
                .system(promptBuilder.buildDirectSystemPrompt())
                .user(promptBuilder.buildDirectUserPrompt(
                        analysis,
                        question,
                        chatContext == null ? RagChatContext.empty() : chatContext))
                .options(DeepSeekChatOptions.builder()
                        .model(props.getGeneration().getModelName())
                        .temperature(props.getGeneration().getTemperature())
                        .maxTokens(effectiveMaxTokens)
                        .build())
                .stream()
                .content();

        return userVisibleTokenStream(stream)
                .map(text -> (RagStreamEvent) RagStreamEvent.token(text))
                .concatWith(Flux.defer(() -> {
                    trace.logDecision(traceId, postId, intentName(analysis), List.of(),
                            "DIRECT_ANSWER", 1.0, "ANSWER");
                    return Flux.just(
                            decisionEventData(analysis, modeOverride, "DIRECT_ANSWER", 0, ""),
                            RagStreamEvent.done());
                }));
    }

    // ============================================================
    // 私有：走检索后的生成 + 引用校验
    // ============================================================

    private Flux<String> streamGenerate(String traceId,
                                        long postId,
                                        String question,
                                        QueryAnalysis analysis,
                                        List<RagCandidate> candidates,
                                        int maxTokens,
                                        RagChatContext chatContext,
                                        String modeOverride) {
        final String system = promptBuilder.buildSystemPrompt();
        final String user = promptBuilder.buildUserPrompt(analysis, question, candidates,
                chatContext == null ? RagChatContext.empty() : chatContext);

        int effectiveMaxTokens = resolveMaxTokens(analysis, maxTokens);
        Flux<String> llmStream = chatClient
                .prompt()
                .system(system)
                .user(user)
                .options(DeepSeekChatOptions.builder()
                        .model(props.getGeneration().getModelName())
                        .temperature(props.getGeneration().getTemperature())
                        .maxTokens(effectiveMaxTokens)
                        .build())
                .stream()
                .content();

        // v2 边界：LLM 输出纯自然语言（无 chunkId / 无 References 段），所以 full = displayAnswer = 用户正文。
        // 末尾追加 verifier event（明文 + JSON 双格式）—— 仅当不通过时；通过时返回空流。
        StringBuilder answer = new StringBuilder();
        return userVisibleTokenStream(llmStream)
                .doOnNext(answer::append)
                .concatWith(Flux.defer(() -> tailVerifierEvent(
                        traceId, postId, analysis, candidates, answer.toString())))
                .concatWith(Flux.defer(() -> Flux.just(
                        diagnosticEvent(analysis, modeOverride, "ANSWER", candidates.size(), ""))));
    }

    private Flux<RagStreamEvent> streamGenerateEvents(String traceId,
                                                      long postId,
                                                      String question,
                                                      QueryAnalysis analysis,
                                                      List<RagCandidate> candidates,
                                                      int maxTokens,
                                                      RagChatContext chatContext,
                                                      String modeOverride) {
        final String system = promptBuilder.buildSystemPrompt();
        final String user = promptBuilder.buildUserPrompt(analysis, question, candidates,
                chatContext == null ? RagChatContext.empty() : chatContext);

        int effectiveMaxTokens = resolveMaxTokens(analysis, maxTokens);
        Flux<String> llmStream = chatClient
                .prompt()
                .system(system)
                .user(user)
                .options(DeepSeekChatOptions.builder()
                        .model(props.getGeneration().getModelName())
                        .temperature(props.getGeneration().getTemperature())
                        .maxTokens(effectiveMaxTokens)
                        .build())
                .stream()
                .content();

        // v2 边界（关键）：
        //   - LLM 输出 = 纯自然语言正文（prompt 不再要求 chunkId / References 段）
        //   - 边推边 emit Token 事件（保证首 token 延迟）—— token 就是用户正文
        //   - 流末尾追加：verifier event（如不通过）→ decision event（携带 evidence 命中 chunkId 列表）→ done
        //   - decision.citations 来自 evidence 候选的 chunkId（不是从 LLM 文本抽）
        //   - evidence / decision / verifier 都是开发诊断字段，前端默认不渲染，开调试模式才显示
        List<String> retrievedChunkIds = candidates.stream()
                .map(RagCandidate::chunkId)
                .toList();
        StringBuilder answer = new StringBuilder();
        return userVisibleTokenStream(llmStream)
                .doOnNext(answer::append)
                .map(text -> (RagStreamEvent) RagStreamEvent.token(text))
                .concatWith(Flux.defer(() -> tailVerifierEventData(
                        traceId, postId, analysis, candidates, answer.toString())))
                .concatWith(Flux.defer(() -> Flux.just(
                        decisionEventData(analysis, modeOverride, "ANSWER",
                                candidates.size(), "", retrievedChunkIds),
                        RagStreamEvent.done())));
    }

    private static final Pattern CHUNK_ID_MARKER = Pattern.compile("\\s*\\[chunkId=[^\\]]+]");
    private static final Pattern INLINE_REFERENCE_CHUNK = Pattern.compile("(?i)\\s*\\[[0-9]+]\\s*chunkId=[^\\s\\]]+");
    private static final Pattern REFERENCES_SECTION = Pattern.compile("(?is)(?:^|\\R)\\s*References\\s*:.*$");
    private static final int SANITIZER_HOLD_CHARS = 96;

    private static Flux<String> userVisibleTokenStream(Flux<String> rawStream) {
        return Flux.defer(() -> {
            UserVisibleAnswerSanitizer sanitizer = new UserVisibleAnswerSanitizer();
            return rawStream
                    .map(sanitizer::accept)
                    .filter(text -> !text.isEmpty())
                    .concatWith(Flux.defer(() -> {
                        String tail = sanitizer.finish();
                        return tail.isEmpty() ? Flux.empty() : Flux.just(tail);
                    }));
        });
    }

    static String sanitizeUserVisibleAnswer(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String cleaned = REFERENCES_SECTION.matcher(text).replaceFirst("");
        cleaned = CHUNK_ID_MARKER.matcher(cleaned).replaceAll("");
        cleaned = INLINE_REFERENCE_CHUNK.matcher(cleaned).replaceAll("");
        return cleaned;
    }

    private static final class UserVisibleAnswerSanitizer {
        private final StringBuilder raw = new StringBuilder();
        private int emittedLength;

        String accept(String token) {
            if (token != null) {
                raw.append(token);
            }
            String cleaned = sanitizeUserVisibleAnswer(raw.toString());
            int safeLength = Math.max(0, cleaned.length() - SANITIZER_HOLD_CHARS);
            if (safeLength <= emittedLength) {
                return "";
            }
            String delta = cleaned.substring(emittedLength, safeLength);
            emittedLength = safeLength;
            return delta;
        }

        String finish() {
            String cleaned = sanitizeUserVisibleAnswer(raw.toString());
            if (cleaned.length() <= emittedLength) {
                return "";
            }
            String delta = cleaned.substring(emittedLength);
            emittedLength = cleaned.length();
            return delta;
        }
    }
    /**
     * P4: SUMMARY / GRAPH_GLOBAL intent 用 summaryMaxTokens；其他 intent 用 maxTokens。
     * 这是 SUMMARY 专属 token 上限，避免 1024 截断长文总结。
     */
    private int resolveMaxTokens(QueryAnalysis analysis, int requestedMaxTokens) {
        if (analysis != null
                && (analysis.getIntent() == QueryIntent.SUMMARY
                    || analysis.getIntent() == QueryIntent.GRAPH_GLOBAL)) {
            if (requestedMaxTokens > 0) return requestedMaxTokens;
            int summaryMax = props.getGeneration().getSummaryMaxTokens();
            return summaryMax > 0 ? summaryMax : props.getGeneration().getMaxTokens();
        }
        return requestedMaxTokens > 0 ? requestedMaxTokens : props.getGeneration().getMaxTokens();
    }

    /**
     * v2 移除：P3 时代的 extractReferences / DisplayAnswer 已废弃。
     *
     * 原因：LLM prompt 不再要求输出 chunkId / References 段，token 流本身就是用户可见正文。
     * 引用 chunkId 列表改由 evidence 候选（RagCandidate）提供，作为开发诊断字段（decision.citations），
     * 不再从 LLM 输出文本里抽。
     *
     * 如果以后 LLM 又开始输出 chunkId 标记，verifier 会自动检测到非法引用并判 invalid。
     */

    private static RagStreamEvent.Decision decisionEventData(QueryAnalysis analysis,
                                                            String modeOverride,
                                                            String decision,
                                                            int candidateCount,
                                                            String reason) {
        return decisionEventData(analysis, modeOverride, decision, candidateCount, reason, List.of());
    }

    /**
     * P3: Decision 事件带 citations 字段。
     */
    private static RagStreamEvent.Decision decisionEventData(QueryAnalysis analysis,
                                                            String modeOverride,
                                                            String decision,
                                                            int candidateCount,
                                                            String reason,
                                                            List<String> citations) {
        return RagStreamEvent.decision(
                intentName(analysis),
                (modeOverride == null || modeOverride.isBlank()) ? "AUTO" : modeOverride,
                decision,
                candidateCount,
                reason,
                citations);
    }

    /**
     * 生成 decision_event（REFUSE/OUT_OF_SCOPE 时由 stream() 主方法拼到流末尾）：
     *   {"type":"decision","intent":"...","mode":"...","decision":"...","candidateCount":N,"reason":"..."}\n
     * 前端按行解析：先看到答案主体，再看到 [decision_event] {...} 一行。
     */
    private static String decisionEvent(QueryAnalysis analysis,
                                       String modeOverride,
                                       String decision,
                                       int candidateCount,
                                       String reason) {
        String intent = analysis == null || analysis.getIntent() == null ? "" : analysis.getIntent().name();
        String mode = (modeOverride == null || modeOverride.isBlank()) ? "AUTO" : modeOverride;
        StringBuilder sb = new StringBuilder();
        sb.append("\n[decision_event]{\"type\":\"decision\",\"intent\":\"").append(intent)
                .append("\",\"mode\":\"").append(mode)
                .append("\",\"decision\":\"").append(decision)
                .append("\",\"candidateCount\":").append(candidateCount)
                .append(",\"reason\":\"").append(escapeJsonField(reason))
                .append("\"}\n");
        return sb.toString();
    }

    /**
     * 流末尾追加 diagnostic_event（正常生成路径）：跟 decision_event 同 schema，
     * decision="ANSWER"，reason 留空（verifier 事件另行携带支持度分数）。
     */
    private static String diagnosticEvent(QueryAnalysis analysis,
                                         String modeOverride,
                                         String decision,
                                         int candidateCount,
                                         String reason) {
        return decisionEvent(analysis, modeOverride, decision, candidateCount, reason);
    }

    /**
     * 字段级 JSON 转义：用于 decision_event 里 reason 等不可信字段嵌入 JSON 字符串字面量。
     */
    private static String escapeJsonField(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }

    /**
     * v2 改造：verifier 接收 answer 字符串 + candidates，citations 从 candidates 派生。
     * LLM 不再输出 chunkId，所以"非法引用"几乎不可能发生；verifier 主要校验"答案非空" +
     * "答案覆盖了 evidence"两个基本点。
     */
    private Flux<RagStreamEvent> tailVerifierEventData(String traceId,
                                                       long postId,
                                                       QueryAnalysis analysis,
                                                       List<RagCandidate> candidates,
                                                       String fullAnswer) {
        List<String> retrievedChunkIds = candidates.stream()
                .map(RagCandidate::chunkId)
                .toList();
        AnswerVerifier.VerifyResult v;
        try {
            v = verifier.verify(fullAnswer, candidates, analysis, retrievedChunkIds);
        } catch (Exception e) {
            log.error("[RagOrchestrator] verifier exception, refusing: {}", e.getMessage(), e);
            v = new AnswerVerifier.VerifyResult(false, 0.0, List.of(), List.of(),
                    "verifier-exception: " + e.getClass().getSimpleName());
        }
        trace.logDecision(traceId, postId, intentName(analysis),
                retrievedChunkIds,
                v.isValid() ? "ANSWER" : "REFUSE_VERIFIER",
                v.getSupportScore(), v.isValid() ? "ANSWER" : "REFUSE");

        if (v.isValid()) {
            return Flux.empty();
        }
        String reason = v.getReason() == null ? "support-insufficient" : v.getReason().replace("\n", " ");
        return Flux.just(RagStreamEvent.verifier(false, v.getSupportScore(), reason));
    }

    /**
     * 流末尾追加 verifier event（v3 异步校验，字符串版给同步 path 用）。
     * @return 通过 → 空流；不通过 → 一行明文 + JSON 双格式，前端可 substring 检测或解析
     */
    private Flux<String> tailVerifierEvent(String traceId,
                                           long postId,
                                           QueryAnalysis analysis,
                                           List<RagCandidate> candidates,
                                           String full) {
        List<String> retrievedChunkIds = candidates.stream()
                .map(RagCandidate::chunkId)
                .toList();
        AnswerVerifier.VerifyResult v;
        try {
            v = verifier.verify(full, candidates, analysis, retrievedChunkIds);
        } catch (Exception e) {
            log.error("[RagOrchestrator] verifier exception, refusing: {}", e.getMessage(), e);
            v = new AnswerVerifier.VerifyResult(false, 0.0, List.of(), List.of(),
                    "verifier-exception: " + e.getClass().getSimpleName());
        }
        trace.logDecision(traceId, postId, intentName(analysis),
                retrievedChunkIds,
                v.isValid() ? "ANSWER" : "REFUSE_VERIFIER",
                v.getSupportScore(), v.isValid() ? "ANSWER" : "REFUSE");

        if (v.isValid()) {
            return Flux.empty();
        }
        String reason = v.getReason() == null ? "support-insufficient" : v.getReason().replace("\n", " ");
        String event = "\n\n[verifier] supportScore=" + String.format("%.2f", v.getSupportScore())
                + " reason=" + reason
                + "\n[verifier_event]{\"type\":\"verifier\",\"valid\":false,\"score\":"
                + v.getSupportScore() + ",\"reason\":\"" + escapeJson(reason) + "\"}\n";
        return Flux.just(event);
    }

    /**
     * 最小化 JSON 字符串转义：覆盖 \ " 控制字符。
     */
    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"'  -> out.append("\\\"");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    private static String intentName(QueryAnalysis analysis) {
        if (analysis == null || analysis.getIntent() == null) {
            return QueryIntent.OUT_OF_SCOPE.name();
        }
        return analysis.getIntent().name();
    }
}