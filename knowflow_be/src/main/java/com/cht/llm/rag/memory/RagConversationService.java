package com.cht.llm.rag.memory;

import com.cht.common.exception.BusinessException;
import com.cht.common.exception.ErrorCode;
import com.cht.knowpost.id.SnowflakeIdGenerator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class RagConversationService {

    private static final int RECENT_MESSAGE_LIMIT = 6;
    private static final int USER_MEMORY_LIMIT = 5;
    private static final int PREFERENCE_MEMORY_LIMIT = 3;
    private static final int PROFILE_FACT_LIMIT = 3;
    private static final int INSTRUCTION_LIMIT = 2;
    private static final int SUMMARY_AFTER_MESSAGES = 8;
    private static final int MAX_TITLE_CHARS = 60;
    private static final int MAX_SUMMARY_CHARS = 1200;
    private static final Pattern CITATION_PATTERN = Pattern.compile("\\[chunkId=([^\\]]+)]");

    private final RagMemoryMapper mapper;
    private final SnowflakeIdGenerator idGenerator;
    private final QuestionContextualizer contextualizer;
    private final RagUserMemoryService userMemoryService;

    // ============================================================
    // P1: conversationId 字符串入口（雪花 ID 防止 JS Number 精度丢失）
    // ============================================================

    /**
     * 多轮会话启动（字符串 conversationId）。
     * 雪花 ID 可能超过 JS Number.MAX_SAFE_INTEGER，前端用 Number 保存会丢精度；
     * 这里接受 String，到边界再 parseLong。空 / null → 首轮创建。
     */
    @Transactional
    public RagConversationTurn startTurn(long userId, long postId, String conversationId, String question) {
        long parsedCid = (conversationId == null || conversationId.isBlank()) ? -1L : Long.parseLong(conversationId.trim());
        return startTurn(userId, postId, parsedCid, question);
    }

    /**
     * 多轮会话启动（Long conversationId，保留兼容）。
     * 关键：conversationId == null OR conversationId <= 0 都视为"首轮创建"——
     * 之前用 == null 判首轮，但 parseConversationId 把 null/blank 转成 -1L（不是 null），
     * 导致 -1L 走 loadConversation 路径查不存在的会话，触发 "conversation not found"。
     */
    @Transactional
    public RagConversationTurn startTurn(long userId, long postId, Long conversationId, String question) {
        if (!StringUtils.hasText(question)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "question must not be blank");
        }
        boolean isFirstTurn = conversationId == null || conversationId <= 0L;
        RagConversation conversation = isFirstTurn
                ? createConversation(userId, postId, question)
                : loadConversation(userId, postId, conversationId);

        RagChatContext context = buildContext(userId, conversation.getId());
        String standaloneQuestion = contextualizer.toStandaloneQuestion(question, context);
        RagMessage userMessage = insertMessage(conversation.getId(), "user", question, null, null);
        return new RagConversationTurn(conversation.getId(), userMessage.getId(), question, standaloneQuestion, context);
    }

    // ============================================================
    // P3: completeTurn 新签名（displayAnswer + citationsJson 分离）
    // ============================================================

    /**
     * 写入助手消息并刷新会话摘要（新签名）：displayAnswer 是面向用户的正文（已剥离 chunkId 引用），
     * citationsJson 是已经结构化好的 chunkId 列表（JSON 数组字符串）；写入 rag_messages 的
     * content 字段是 displayAnswer（不包含 [chunkId=...]），rag_messages.citations_json 是
     * citationsJson 单独字段。
     */
    @Transactional
    public void completeTurn(long userId,
                             RagConversationTurn turn,
                             String displayAnswer,
                             String citationsJson,
                             String traceId) {
        if (turn == null || turn.conversationId() == null) {
            return;
        }
        RagMessage assistant = insertMessage(
                turn.conversationId(),
                "assistant",
                displayAnswer == null ? "" : displayAnswer,
                citationsJson == null || citationsJson.isBlank() ? "[]" : citationsJson,
                traceId);
        maybeRefreshSummary(turn.conversationId(), assistant.getId());
        userMemoryService.extractUserMemory(userId, turn.conversationId(), turn.userMessageId(), turn.originalQuestion());
    }

    /**
     * 写入助手消息（旧签名，保留兼容）：从 assistantAnswer 文本里抽 [chunkId=...] 作为 citations_json。
     * 推荐用新签名（displayAnswer + citationsJson 分离）。
     */
    @Transactional
    public void completeTurn(long userId, RagConversationTurn turn, String assistantAnswer, String traceId) {
        completeTurn(userId, turn, assistantAnswer, citationsJsonFromText(assistantAnswer), traceId);
    }

    private RagConversation createConversation(long userId, long postId, String question) {
        RagConversation conversation = new RagConversation();
        conversation.setId(idGenerator.nextId());
        conversation.setUserId(userId);
        conversation.setPostId(postId);
        conversation.setTitle(titleFromQuestion(question));
        conversation.setStatus("active");
        mapper.insertConversation(conversation);
        return conversation;
    }

    private RagConversation loadConversation(long userId, long postId, long conversationId) {
        RagConversation conversation = mapper.findConversationForUser(conversationId, userId, postId);
        if (conversation == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "conversation not found for current user and post");
        }
        return conversation;
    }

    private RagChatContext buildContext(long userId, long conversationId) {
        RagConversationSummary summary = mapper.findSummary(conversationId);
        List<RagChatMessage> recent = mapper.listRecentMessages(conversationId, RECENT_MESSAGE_LIMIT).stream()
                .map(m -> new RagChatMessage(m.getRole(), m.getContent()))
                .toList();
        List<String> memories = userMemoryService.recentMemoryTextsByType(
                userId, RagUserMemoryService.TYPE_PREFERENCE, PREFERENCE_MEMORY_LIMIT);
        List<String> profileFacts = userMemoryService.recentMemoryTextsByType(
                userId, RagUserMemoryService.TYPE_PROFILE_FACT, PROFILE_FACT_LIMIT);
        List<String> instructions = userMemoryService.recentMemoryTextsByType(
                userId, RagUserMemoryService.TYPE_INSTRUCTION, INSTRUCTION_LIMIT);
        return new RagChatContext(conversationId,
                summary == null ? "" : summary.getSummary(),
                recent, memories, profileFacts, instructions);
    }

    private RagMessage insertMessage(long conversationId, String role, String content, String citationsJson, String traceId) {
        RagMessage message = new RagMessage();
        message.setId(idGenerator.nextId());
        message.setConversationId(conversationId);
        message.setRole(role);
        message.setContent(content == null ? "" : content);
        message.setCitationsJson(citationsJson);
        message.setTraceId(traceId);
        Integer sequence = mapper.nextSequenceNo(conversationId);
        message.setSequenceNo(sequence == null ? 1 : sequence);
        mapper.insertMessage(message);
        return message;
    }

    private void maybeRefreshSummary(long conversationId, long lastMessageId) {
        int count = mapper.countMessages(conversationId);
        if (count < SUMMARY_AFTER_MESSAGES) {
            return;
        }
        RagConversationSummary existing = mapper.findSummary(conversationId);
        String previous = existing == null ? "" : existing.getSummary();
        List<RagMessage> recent = mapper.listRecentMessages(conversationId, SUMMARY_AFTER_MESSAGES);
        StringBuilder summary = new StringBuilder(previous == null ? "" : previous.trim());
        for (RagMessage message : recent) {
            if (message.getContent() == null || message.getContent().isBlank()) {
                continue;
            }
            if (!summary.isEmpty()) {
                summary.append('\n');
            }
            summary.append(message.getRole()).append(": ").append(message.getContent().trim());
        }
        RagConversationSummary entity = new RagConversationSummary();
        entity.setConversationId(conversationId);
        entity.setSummary(truncate(summary.toString(), MAX_SUMMARY_CHARS));
        entity.setLastMessageId(lastMessageId);
        mapper.upsertSummary(entity);
    }

    private String citationsJsonFromText(String answer) {
        if (answer == null || answer.isBlank()) {
            return "[]";
        }
        Matcher matcher = CITATION_PATTERN.matcher(answer);
        StringBuilder json = new StringBuilder("[");
        boolean first = true;
        while (matcher.find()) {
            if (!first) {
                json.append(',');
            }
            json.append('"').append(escapeJson(matcher.group(1))).append('"');
            first = false;
        }
        json.append(']');
        return json.toString();
    }

    /**
     * 把 List<String> chunkId 序列化成 JSON 数组字符串（rag_messages.citations_json 入库用）。
     */
    public static String toCitationsJson(List<String> chunkIds) {
        if (chunkIds == null || chunkIds.isEmpty()) {
            return "[]";
        }
        StringBuilder json = new StringBuilder("[");
        boolean first = true;
        for (String id : chunkIds) {
            if (id == null || id.isBlank()) continue;
            if (!first) json.append(',');
            json.append('"').append(escapeJson(id)).append('"');
            first = false;
        }
        json.append(']');
        return json.toString();
    }

    private String titleFromQuestion(String question) {
        String normalized = question == null ? "RAG conversation" : question.replaceAll("\\s+", " ").trim();
        if (normalized.isBlank()) {
            return "RAG conversation";
        }
        if (normalized.length() <= MAX_TITLE_CHARS) {
            return normalized;
        }
        return normalized.substring(0, MAX_TITLE_CHARS);
    }

    private static String truncate(String value, int maxChars) {
        if (value == null || value.length() <= maxChars) {
            return value == null ? "" : value;
        }
        return value.substring(Math.max(0, value.length() - maxChars));
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

}