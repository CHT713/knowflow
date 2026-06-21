package com.cht.llm.rag.stream;

import com.cht.llm.rag.retrieve.RagCandidate;

import java.util.List;

public sealed interface RagStreamEvent permits
        RagStreamEvent.Meta,
        RagStreamEvent.Evidence,
        RagStreamEvent.Token,
        RagStreamEvent.Decision,
        RagStreamEvent.Verifier,
        RagStreamEvent.Done,
        RagStreamEvent.Error {

    String type();

    static Meta meta(Long conversationId, String traceId) {
        return new Meta("meta", conversationId == null ? "" : String.valueOf(conversationId),
                traceId == null ? "" : traceId,
                null, null, null, null, null, null, null);
    }

    /**
     * P1: 直接接受 String conversationId（雪花 ID 字符串形式，避免精度丢失）。
     */
    static Meta metaString(String conversationId, String traceId) {
        return new Meta("meta", conversationId == null ? "" : conversationId,
                traceId == null ? "" : traceId,
                null, null, null, null, null, null, null);
    }

    static Evidence evidence(List<RagCandidate> candidates) {
        List<EvidenceItem> items = candidates == null
                ? List.of()
                : candidates.stream().map(EvidenceItem::from).toList();
        return new Evidence("evidence", items);
    }

    static Token token(String text) {
        return new Token("token", text == null ? "" : text);
    }

    /**
     * Decision record 现在多带一个 citations 字段（P3）：把 LLM 生成的引用 chunkId 列表
     * 结构化传给前端，避免前端从正文里反解析 / strip。
     */
    static Decision decision(String intent,
                             String mode,
                             String decision,
                             int candidateCount,
                             String reason) {
        return new Decision("decision",
                intent == null ? "" : intent,
                mode == null || mode.isBlank() ? "AUTO" : mode,
                decision == null ? "" : decision,
                candidateCount,
                reason == null ? "" : reason,
                List.of());
    }

    static Decision decision(String intent,
                             String mode,
                             String decision,
                             int candidateCount,
                             String reason,
                             List<String> citations) {
        return new Decision("decision",
                intent == null ? "" : intent,
                mode == null || mode.isBlank() ? "AUTO" : mode,
                decision == null ? "" : decision,
                candidateCount,
                reason == null ? "" : reason,
                citations == null ? List.of() : List.copyOf(citations));
    }

    static Verifier verifier(boolean valid, double score, String reason) {
        return new Verifier("verifier", valid, score, reason == null ? "" : reason);
    }

    static Done done() {
        return new Done("done");
    }

    /**
     * P2: SSE Error 事件。code 是稳定错误码（CONVERSATION_NOT_FOUND / INTERNAL_ERROR / ...），
     * message 是人类可读消息，conversationId 是出错时的会话上下文（可为 null）。
     */
    static Error error(String code, String message, String conversationId) {
        return new Error("error",
                code == null || code.isBlank() ? "INTERNAL_ERROR" : code,
                message == null ? "" : message,
                conversationId == null ? "" : conversationId);
    }

    record Meta(String type,
                String conversationId,
                String traceId,
                String intent,
                String mode,
                Integer evidenceCount,
                Integer candidateCount,
                Integer memoryProfileCount,
                Integer memoryPreferenceCount,
                String decision) implements RagStreamEvent {
    }

    record Evidence(String type, List<EvidenceItem> items) implements RagStreamEvent {
    }

    record EvidenceItem(String chunkId,
                        String title,
                        double score,
                        String text,
                        String source) {
        static EvidenceItem from(RagCandidate candidate) {
            return new EvidenceItem(
                    candidate.chunkId(),
                    candidate.headingPath(),
                    candidate.score(),
                    candidate.text(),
                    candidate.sourceType());
        }
    }

    record Token(String type, String text) implements RagStreamEvent {
    }

    /**
     * Decision 事件：P3 增加 citations 字段（LLM 生成的 chunkId 列表，独立于正文）。
     * 这样 rag_messages.citations_json 入库字段直接来自 Decision，不需要从文本里抽。
     */
    record Decision(String type,
                    String intent,
                    String mode,
                    String decision,
                    int candidateCount,
                    String reason,
                    List<String> citations) implements RagStreamEvent {
    }

    record Verifier(String type, boolean valid, double score, String reason) implements RagStreamEvent {
    }

    record Done(String type) implements RagStreamEvent {
    }

    /**
     * P2: SSE Error 事件（详见 RagStreamEvent.error(...) 静态工厂）。
     */
    record Error(String type, String code, String message, String conversationId) implements RagStreamEvent {
    }
}