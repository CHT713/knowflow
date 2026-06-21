package com.cht.llm.rag;

import com.cht.common.exception.BusinessException;
import com.cht.common.exception.ErrorCode;
import com.cht.llm.rag.memory.RagConversationService;
import com.cht.llm.rag.memory.RagConversationTurn;
import com.cht.llm.rag.stream.RagStreamEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * RAG 问答查询服务（薄壳）。
 *
 * 真正的链路在 RagOrchestrator 里：
 *   Self-RAG 分析 → CRAG 检索/评估 → GraphRAG 扩展 → PromptBuilder → LLM → AnswerVerifier
 *
 * 这里只做参数入口和流式返回，方便 Controller 直接用。
 * topK / maxTokens 是请求级覆盖：
 *   - topK <= 0 时走 RagProperties 的默认值；
 *   - maxTokens <= 0 时走 RagProperties 的默认值。
 *
 * mode（v2 新增）：
 *   - null / 空白 / "AUTO" → 后端自动判断（推荐入口走 RagQueryAnalyzer.analyze）
 *   - 其他值 → 透传给 RagOrchestrator → RagQueryAnalyzer.analyzeWithModeOverride
 *   - 当前流上仅做"透传 + 默认值归一化"，真正决策由 analyzer / orchestrator 负责。
 */
@Service
@RequiredArgsConstructor
public class RagQueryService {

    public static final String DEFAULT_MODE = "AUTO";

    private final RagOrchestrator orchestrator;
    private final RagConversationService conversationService;

    public Flux<String> streamAnswerFlux(long postId, String question, int topK, int maxTokens) {
        return streamAnswerFlux(postId, question, null, topK, maxTokens);
    }

    public Flux<String> streamAnswerFlux(long postId, String question, String mode, int topK, int maxTokens) {
        return orchestrator.stream(postId, question, mode, topK, maxTokens);
    }

    public Flux<RagStreamEvent> streamAnswerEvents(long postId, String question, String mode, int topK, int maxTokens) {
        return orchestrator.streamEvents(postId, question, normalizeMode(mode), topK, maxTokens);
    }
    /**
     * 同步一次性问答：把流式输出的 token 全部收集后，作为完整 answer 返回。
     * 元数据字段（evidences / confidence / usedTools / notice）当前没有完整同步来源，
     * 一律给空值/默认值，避免前端 RagAnswerResponse 字段缺失报错。
     */
    public Map<String, Object> answer(long postId, String question, int topK, int maxTokens) {
        return answer(postId, question, null, topK, maxTokens);
    }

    public Map<String, Object> answer(long postId, String question, String mode, int topK, int maxTokens) {
        String effectiveMode = normalizeMode(mode);
        // v2 边界：单篇问答（同步 JSON 路径）拆 answer + debug 两层。
        //   - answer：用户可见正文（拼接自 token 事件，无 chunkId / References 段）
        //   - debug：开发诊断字段（traceId / retrievedChunks / supportScore / decision / verifierReason）
        // 流式回放只关心 token 事件（正文），其他事件（evidence / decision / verifier / meta）
        // 留给 debug 字段保留。
        List<RagStreamEvent> events = streamAnswerEvents(postId, question, effectiveMode, topK, maxTokens)
                .collectList()
                .block();
        if (events == null) events = List.of();

        StringBuilder ans = new StringBuilder();
        RagStreamEvent.Evidence lastEvidence = null;
        RagStreamEvent.Decision lastDecision = null;
        RagStreamEvent.Verifier lastVerifier = null;
        RagStreamEvent.Meta lastMeta = null;
        for (RagStreamEvent e : events) {
            if (e instanceof RagStreamEvent.Token t) ans.append(t.text());
            else if (e instanceof RagStreamEvent.Evidence ev) lastEvidence = ev;
            else if (e instanceof RagStreamEvent.Decision d) lastDecision = d;
            else if (e instanceof RagStreamEvent.Verifier v) lastVerifier = v;
            else if (e instanceof RagStreamEvent.Meta m) lastMeta = m;
        }
        String fullAnswer = ans.toString();
        List<String> retrievedChunks = lastEvidence == null ? List.of()
                : lastEvidence.items().stream().map(RagStreamEvent.EvidenceItem::chunkId).toList();
        Map<String, Object> debug = new java.util.LinkedHashMap<>();
        debug.put("traceId", lastMeta == null ? "" : lastMeta.traceId());
        debug.put("retrievedChunks", retrievedChunks);
        debug.put("supportScore", lastVerifier == null ? 0.0 : lastVerifier.score());
        debug.put("decision", lastDecision == null ? "" : lastDecision.decision());
        debug.put("verifierReason", lastVerifier == null ? "" : lastVerifier.reason());
        debug.put("intent", lastDecision == null ? "" : lastDecision.intent());
        debug.put("mode", lastDecision == null ? effectiveMode : lastDecision.mode());
        debug.put("candidateCount", lastDecision == null ? retrievedChunks.size() : lastDecision.candidateCount());

        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("answer", fullAnswer == null ? "" : fullAnswer);
        result.put("debug", debug);
        return result;
    }

    public Flux<String> streamConversationAnswerFlux(long userId,
                                                     long postId,
                                                     String conversationId,
                                                     String question,
                                                     int topK,
                                                     int maxTokens) {
        return streamConversationAnswerFlux(userId, postId, conversationId, question, null, topK, maxTokens);
    }

    /**
     * 多轮问答（字符串 conversationId）。
     * 雪花 ID 直接用 long 安全范围之外，前端用 Number 保存会丢精度；
     * 这里约定字符串透传到 RagConversationService 边界再 parseLong，避免前端丢精度。
     */
    public Flux<String> streamConversationAnswerFlux(long userId,
                                                     long postId,
                                                     String conversationId,
                                                     String question,
                                                     String mode,
                                                     int topK,
                                                     int maxTokens) {
        return streamConversationAnswerEventsRaw(userId, postId, conversationId, question, mode, topK, maxTokens)
                .flatMap(event -> {
                    if (event instanceof RagStreamEvent.Meta meta) {
                        return Flux.just(metaEvent(meta.conversationId()));
                    }
                    if (event instanceof RagStreamEvent.Token token) {
                        return Flux.just(token.text());
                    }
                    return Flux.empty();
                });
    }

    public Flux<RagStreamEvent> streamConversationAnswerEvents(long userId,
                                                               long postId,
                                                               String conversationId,
                                                               String question,
                                                               String mode,
                                                               int topK,
                                                               int maxTokens) {
        return streamConversationAnswerEventsRaw(userId, postId, conversationId, question, mode, topK, maxTokens)
                // P2: SSE 顶层兜底——任何 RagConversationService / Orchestrator 漏捕获的异常，
                // 都包成 Error SSE 事件 + Done，避免 GlobalExceptionHandler 返回 JSON 触发
                // "406 No acceptable representation"。
                .onErrorResume(t -> Flux.just(
                        RagStreamEvent.error(errorCodeFromThrowable(t), safeMessage(t), conversationId),
                        RagStreamEvent.done()));
    }

    /**
     * 单篇问答事件流（SSE）。P2: 同样包 onErrorResume 兜底。
     */
    public Flux<RagStreamEvent> streamAnswerEventsWithErrorHandling(long postId,
                                                                    String question,
                                                                    String mode,
                                                                    int topK,
                                                                    int maxTokens) {
        return streamAnswerEvents(postId, question, mode, topK, maxTokens)
                .onErrorResume(t -> Flux.just(
                        RagStreamEvent.error(errorCodeFromThrowable(t), safeMessage(t), null),
                        RagStreamEvent.done()));
    }

    /**
     * 多轮问答事件流（不包兜底层，供 Controller 再包一层；保留命名 Raw 表明这是内核）。
     * 之所以拆成两个方法：让 Controller 也能再 onErrorResume 一次，双层保护。
     *
     * P2 关键修复：把 startTurn（可能同步抛 BusinessException）包到 Flux.defer(...) 里，
     * 这样异常在订阅时（流内）才抛出，外层 onErrorResume 才能拦截。
     * 如果直接 return Flux.concat(...) 而 startTurn 同步抛，onErrorResume 是拦不到的——
     * 异常会直接逃到 GlobalExceptionHandler，被它返回 JSON，触发 SSE 路径的
     * "No acceptable representation" 406 错。
     */
    Flux<RagStreamEvent> streamConversationAnswerEventsRaw(long userId,
                                                           long postId,
                                                           String conversationId,
                                                           String question,
                                                           String mode,
                                                           int topK,
                                                           int maxTokens) {
        return Flux.defer(() -> {
            long parsedCid = parseConversationId(conversationId);
            RagConversationTurn turn = conversationService.startTurn(userId, postId, parsedCid, question);
            String effectiveMode = normalizeMode(mode);
            StringBuilder answer = new StringBuilder();
            List<String> citations = new ArrayList<>();
            Flux<RagStreamEvent> answerFlux = orchestrator
                    .streamEvents(postId, turn.standaloneQuestion(), effectiveMode, topK, maxTokens, turn.context())
                    .doOnNext(event -> {
                        if (event instanceof RagStreamEvent.Token token) {
                            answer.append(token.text());
                        } else if (event instanceof RagStreamEvent.Decision decision
                                && decision.citations() != null
                                && !decision.citations().isEmpty()) {
                            citations.clear();
                            citations.addAll(decision.citations());
                        }
                    })
                    .doOnComplete(() -> conversationService.completeTurn(
                            userId,
                            turn,
                            answer.toString(),
                            RagConversationService.toCitationsJson(citations),
                            null));
            return Flux.concat(Flux.<RagStreamEvent>just(RagStreamEvent.metaString(
                            turn.conversationId() == null ? null : String.valueOf(turn.conversationId()),
                            null)), answerFlux);
        });
    }

    /**
     * 把字符串 conversationId 安全 parse 成 long；null/空白 → -1L 表示"首轮创建"。
     */
    static long parseConversationId(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            return -1L;
        }
        try {
            return Long.parseLong(conversationId.trim());
        } catch (NumberFormatException ex) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "conversationId 格式错误（必须为纯数字字符串）");
        }
    }

    /**
     * mode 归一化：null / 空白 → "AUTO"；否则 trim + 大写。
     * 真正合法值校验在 RagQueryAnalyzer.analyzeWithModeOverride 内部完成，
     * 这里只做"安全默认值"兜底，避免下游 NPE。
     */
    static String normalizeMode(String mode) {
        if (mode == null) return DEFAULT_MODE;
        String trimmed = mode.trim();
        if (trimmed.isEmpty()) return DEFAULT_MODE;
        return trimmed.toUpperCase();
    }

    private String metaEvent(Long conversationId) {
        return metaEvent(conversationId == null ? "" : String.valueOf(conversationId));
    }

    private String metaEvent(String conversationId) {
        return "{\"type\":\"meta\",\"conversationId\":\"" + (conversationId == null ? "" : conversationId) + "\"}\n";
    }

    private static String errorCodeFromThrowable(Throwable t) {
        if (t instanceof BusinessException be && be.getErrorCode() != null) {
            return be.getErrorCode().getCode();
        }
        return "INTERNAL_ERROR";
    }

    private static String safeMessage(Throwable t) {
        if (t == null) return "unknown error";
        String msg = t.getMessage();
        return msg == null ? t.getClass().getSimpleName() : msg;
    }
}