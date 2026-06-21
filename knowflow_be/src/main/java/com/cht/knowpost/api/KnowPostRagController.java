package com.cht.knowpost.api;

import com.cht.auth.token.JwtService;
import com.cht.knowpost.api.dto.RagConversationStreamRequest;
import com.cht.llm.rag.RagIndexService;
import com.cht.llm.rag.RagQueryService;
import com.cht.llm.rag.stream.RagStreamEvent;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Flux;

@Slf4j
@RestController
@RequestMapping("/api/v1/knowposts")
@Validated
@RequiredArgsConstructor
public class KnowPostRagController {

    private final RagIndexService indexService;
    private final RagQueryService ragQueryService;
    private final JwtService jwtService;

    /**
     * 单篇知文 RAG 问答（WebFlux + Flux 流式输出）。
     * 示例：GET /api/v1/knowposts/{id}/qa/stream?question=...&topK=5&maxTokens=1024&mode=AUTO
     */
    @GetMapping(value = "/{id}/qa/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<RagStreamEvent>> qaStream(@PathVariable("id") long id,
                                 @RequestParam("question") String question,
                                 @RequestParam(value = "topK", defaultValue = "5") int topK,
                                 @RequestParam(value = "maxTokens", defaultValue = "1024") int maxTokens,
                                 @RequestParam(value = "mode", required = false) String mode) {
        log.info("[qaStream] postId={}, mode={}, topK={}, maxTokens={}", id, mode, topK, maxTokens);
        // P2: 出口再包一层 onErrorResume 兜底，防止 RagQueryService 漏捕获的异常走到 GlobalExceptionHandler
        // 返回 application/problem+json，触发前端 "406 No acceptable representation"。
        return ragQueryService.streamAnswerEventsWithErrorHandling(id, question, mode, topK, maxTokens)
                .map(this::toSse);
    }

    /**
     * 单篇知文 RAG 问答（同步一次性 JSON 响应，兼容前端非流式调用）。
     * 示例：GET /api/v1/knowposts/{id}/qa/answer?question=...&topK=5&maxTokens=1024&mode=AUTO
     */
    @GetMapping("/{id}/qa/answer")
    public java.util.Map<String, Object> qaAnswer(@PathVariable("id") long id,
                                                  @RequestParam("question") String question,
                                                  @RequestParam(value = "topK", defaultValue = "5") int topK,
                                                  @RequestParam(value = "maxTokens", defaultValue = "1024") int maxTokens,
                                                  @RequestParam(value = "mode", required = false) String mode) {
        log.info("[qaAnswer] postId={}, mode={}, topK={}, maxTokens={}", id, mode, topK, maxTokens);
        return ragQueryService.answer(id, question, mode, topK, maxTokens);
    }

    @PostMapping(value = {"/{id}/qa/stream", "/{id}/qa/conversations/stream"},
            consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<RagStreamEvent>> qaConversationStream(@PathVariable("id") long id,
                                             @Valid @RequestBody RagConversationStreamRequest request,
                                             @AuthenticationPrincipal Jwt jwt) {
        long userId = jwtService.extractUserId(jwt);
        log.info("[qaConversationStream] postId={}, userId={}, mode={}, conversationId={}, topK={}, maxTokens={}",
                id, userId, request.mode(), request.conversationId(),
                request.effectiveTopK(), request.effectiveMaxTokens());
        // P2: 出口再包一层 onErrorResume 兜底——即便 RagQueryService 内部某条链路忘了包，
        // Controller 这里仍然把它转成 Error SSE 事件 + Done，不让异常逃出。
        return ragQueryService.streamConversationAnswerEvents(
                userId,
                id,
                request.conversationId(),
                request.question(),
                request.mode(),
                request.effectiveTopK(),
                request.effectiveMaxTokens())
                .onErrorResume(t -> {
                    log.error("[qaConversationStream] uncaught error, converted to SSE error event: {}", t.getMessage(), t);
                    return Flux.just(
                            RagStreamEvent.error(
                                    errorCodeFromThrowable(t),
                                    safeMessage(t),
                                    request.conversationId()),
                            RagStreamEvent.done());
                })
                .map(this::toSse);
    }

    /**
     * 手动触发单篇索引重建（返回重建的切片数）。
     */
    @PostMapping("/{id}/rag/reindex")
    public int reindex(@PathVariable("id") long id) {
        return indexService.reindexSinglePost(id);
    }
    private ServerSentEvent<RagStreamEvent> toSse(RagStreamEvent event) {
        return ServerSentEvent.<RagStreamEvent>builder()
                .event(event.type())
                .data(event)
                .build();
    }

    private static String errorCodeFromThrowable(Throwable t) {
        if (t instanceof com.cht.common.exception.BusinessException be && be.getErrorCode() != null) {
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