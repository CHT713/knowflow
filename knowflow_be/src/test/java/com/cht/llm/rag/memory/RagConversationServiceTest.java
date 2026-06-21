package com.cht.llm.rag.memory;

import com.cht.common.exception.BusinessException;
import com.cht.knowpost.id.SnowflakeIdGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * RagConversationService 多轮会话测试。
 *
 * 对应 agents.md 测试要求 §9：
 *   1) 首轮创建 conversation 并返回 conversationId
 *   2) 后续轮次校验 userId + postId + conversationId
 *   3) 最近消息、会话摘要、用户记忆能组装成 RagChatContext
 *   4) 助手回答中的 chunkId 能写入 citations_json
 *   5) 消息数量达到阈值后刷新 conversation summary
 *
 * 设计原则：
 *   - 单测不依赖 Spring 上下文；用 Mockito 模拟 RagMemoryMapper / SnowflakeIdGenerator
 *   - 不依赖具体业务字段（"preference" / "user" / "assistant"）以外的私有常量
 *   - 断言行为不依赖 Spring 注入顺序
 */
class RagConversationServiceTest {

    private RagMemoryMapper mapper;
    private SnowflakeIdGenerator idGenerator;
    private QuestionContextualizer contextualizer;
    private RagUserMemoryService userMemoryService;
    private RagConversationService service;

    @BeforeEach
    void setup() {
        mapper = mock(RagMemoryMapper.class);
        // 雪花 ID 自增：每次 nextId 分配一个不同的 long
        idGenerator = mock(SnowflakeIdGenerator.class);
        when(idGenerator.nextId()).thenReturn(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L,
                11L, 12L, 13L, 14L, 15L, 16L, 17L, 18L, 19L, 20L);
        contextualizer = new QuestionContextualizer();
        userMemoryService = mock(RagUserMemoryService.class);
        when(userMemoryService.recentMemoryTextsByType(anyLong(), anyString(), anyInt())).thenReturn(List.of());
        service = new RagConversationService(mapper, idGenerator, contextualizer, userMemoryService);
    }

    // ============================================================
    // 1) 首轮创建 conversation 并返回 conversationId
    // ============================================================

    @Test
    void startTurn_firstCall_createsConversationAndReturnsItsId() {
        // first call: conversationId == null → 创建 conversation
        when(mapper.findConversationForUser(anyLong(), anyLong(), anyLong())).thenReturn(null);

        RagConversationTurn turn = service.startTurn(7L, 100L, (Long) null, "Hello");

        assertNotNull(turn.conversationId(), "首轮必须返回非 null conversationId");
        assertNotNull(turn.userMessageId(), "首轮必须返回 user message id");
        assertEquals("Hello", turn.originalQuestion());

        // 校验：插入了一条 conversation + 一条 user 消息
        ArgumentCaptor<RagConversation> convCaptor = ArgumentCaptor.forClass(RagConversation.class);
        verify(mapper).insertConversation(convCaptor.capture());
        RagConversation created = convCaptor.getValue();
        assertEquals(7L, created.getUserId());
        assertEquals(100L, created.getPostId());
        assertEquals("active", created.getStatus());
        assertEquals("Hello", created.getTitle());

        // user 消息已插入
        ArgumentCaptor<RagMessage> msgCaptor = ArgumentCaptor.forClass(RagMessage.class);
        verify(mapper).insertMessage(msgCaptor.capture());
        RagMessage userMsg = msgCaptor.getValue();
        assertEquals("user", userMsg.getRole());
        assertEquals("Hello", userMsg.getContent());
    }

    @Test
    void startTurn_blankQuestion_rejected() {
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.startTurn(1L, 1L, (Long) null, "  "));
        assertTrue(ex.getMessage().contains("question"),
                "blank question 应抛 BusinessException，actual=" + ex.getMessage());
    }

    /**
     * P1 修复：parseConversationId 把 null/blank 转成 -1L（不是 null）。
     * 之前用 == null 判首轮会让 -1L 走 loadConversation(-1) 查不存在的会话，抛 "conversation not found"。
     * 现在改用 <= 0 判首轮，-1L 直接走 createConversation。
     */
    @Test
    void startTurn_negativeConversationId_createsNewConversationInsteadOfLoading() {
        // 传 -1L（等于 parseConversationId(null) 的返回值）→ 应走首轮创建
        when(mapper.findConversationForUser(anyLong(), anyLong(), anyLong())).thenReturn(null);

        RagConversationTurn turn = service.startTurn(7L, 100L, -1L, "first question");

        assertNotNull(turn.conversationId(), "-1L 应走首轮创建，返回非 null conversationId");
        // 关键：不调 loadConversation 路径（即 findConversationForUser 不应被调用）
        verify(mapper, never()).findConversationForUser(anyLong(), anyLong(), anyLong());
        // 反而调了 insertConversation
        verify(mapper).insertConversation(any());
    }

    /**
     * P1 修复：同样，0L 也应走首轮创建（防御性）。
     */
    @Test
    void startTurn_zeroConversationId_createsNewConversationInsteadOfLoading() {
        when(mapper.findConversationForUser(anyLong(), anyLong(), anyLong())).thenReturn(null);

        RagConversationTurn turn = service.startTurn(7L, 100L, 0L, "first question");

        assertNotNull(turn.conversationId());
        verify(mapper, never()).findConversationForUser(anyLong(), anyLong(), anyLong());
        verify(mapper).insertConversation(any());
    }

    // ============================================================
    // 2) 后续轮次校验 userId + postId + conversationId
    // ============================================================

    @Test
    void startTurn_followUp_loadsConversationByIdAndValidatesOwnership() {
        // 已有 conversation，且属于当前 user/post
        RagConversation existing = new RagConversation();
        existing.setId(99L);
        existing.setUserId(7L);
        existing.setPostId(100L);
        existing.setStatus("active");
        when(mapper.findConversationForUser(eq(99L), eq(7L), eq(100L))).thenReturn(existing);

        RagConversationTurn turn = service.startTurn(7L, 100L, 99L, "follow up?");

        assertEquals(99L, turn.conversationId(), "后续轮次应复用同一个 conversationId");
        // 不应再创建新 conversation
        verify(mapper, never()).insertConversation(any());
    }

    @Test
    void startTurn_followUp_butWrongUserOrPost_refused() {
        // 查到 conversation 但 userId/postId 不匹配
        when(mapper.findConversationForUser(anyLong(), anyLong(), anyLong())).thenReturn(null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.startTurn(7L, 100L, 99L, "follow up?"));
        assertTrue(ex.getMessage().toLowerCase().contains("conversation"),
                "userId+postId 不匹配必须拒绝，actual=" + ex.getMessage());
    }

    // ============================================================
    // 3) 最近消息、会话摘要、用户记忆能组装成 RagChatContext
    // ============================================================

    @Test
    void startTurn_buildsChatContextFromSummaryRecentMessagesAndUserMemories() {
        // 准备：会话摘要 + 最近消息 + 用户记忆
        RagConversationSummary summary = new RagConversationSummary();
        summary.setConversationId(99L);
        summary.setSummary("The user is asking about HashMap collision.");
        when(mapper.findSummary(99L)).thenReturn(summary);

        List<RagMessage> recent = new ArrayList<>();
        recent.add(msg("user", "How does HashMap resolve collision?", 1));
        recent.add(msg("assistant", "HashMap uses linked list and tree bins.", 2));
        when(mapper.listRecentMessages(eq(99L), anyInt())).thenReturn(recent);
        when(userMemoryService.recentMemoryTextsByType(eq(7L), eq("preference"), anyInt()))
                .thenReturn(List.of("User prefers concise answers."));
        when(userMemoryService.recentMemoryTextsByType(eq(7L), eq("profile_fact"), anyInt()))
                .thenReturn(List.of("name:小王"));
        when(userMemoryService.recentMemoryTextsByType(eq(7L), eq("instruction"), anyInt()))
                .thenReturn(List.of("format:markdown"));

        // 已有 conversation，直接走 follow-up 路径
        RagConversation existing = new RagConversation();
        existing.setId(99L);
        existing.setUserId(7L);
        existing.setPostId(100L);
        existing.setStatus("active");
        when(mapper.findConversationForUser(eq(99L), eq(7L), eq(100L))).thenReturn(existing);

        RagConversationTurn turn = service.startTurn(7L, 100L, 99L, "What about the second point?");

        // 校验 RagChatContext 三个字段都被填入
        RagChatContext ctx = turn.context();
        assertEquals("The user is asking about HashMap collision.", ctx.summary());
        assertEquals(2, ctx.recentMessages().size());
        assertEquals("user", ctx.recentMessages().get(0).role());
        assertEquals("HashMap uses linked list and tree bins.", ctx.recentMessages().get(1).content());
        assertEquals(List.of("User prefers concise answers."), ctx.userMemories());
        assertEquals(List.of("name:小王"), ctx.profileFacts());
        assertEquals(List.of("format:markdown"), ctx.instructions());
    }

    // ============================================================
    // 4) 助手回答中的 chunkId 能写入 citations_json
    // ============================================================

    @Test
    void completeTurn_writesCitationsJsonFromChunkIds() {
        // 准备一个 turn
        RagConversationTurn turn = new RagConversationTurn(
                99L, 10L, "Q",
                "Q", RagChatContext.empty());
        when(mapper.nextSequenceNo(99L)).thenReturn(2);

        String answer = "HashMap 解决冲突用拉链法 [chunkId=100#0]，树化阈值是 8 [chunkId=100#5]";
        service.completeTurn(7L, turn, answer, "trace-001");

        ArgumentCaptor<RagMessage> captor = ArgumentCaptor.forClass(RagMessage.class);
        verify(mapper, atLeastOnce()).insertMessage(captor.capture());

        // 找到 assistant 消息
        RagMessage assistantMsg = captor.getAllValues().stream()
                .filter(m -> "assistant".equals(m.getRole()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("assistant 消息未写入"));

        // citations_json 应包含两个 chunkId（顺序保留）
        String json = assistantMsg.getCitationsJson();
        assertNotNull(json);
        assertTrue(json.contains("100#0"), "citations_json 必须包含 chunkId=100#0，实际=" + json);
        assertTrue(json.contains("100#5"), "citations_json 必须包含 chunkId=100#5，实际=" + json);
        assertTrue(json.startsWith("[") && json.endsWith("]"), "citations_json 必须是 JSON 数组");
        assertEquals("trace-001", assistantMsg.getTraceId());
    }

    /**
     * P3 新增：completeTurn 新签名（displayAnswer + citationsJson 分离）。
     * displayAnswer 不含 [chunkId=...]，chunkId 列表以 JSON 数组形式独立写入 citations_json。
     */
    @Test
    void completeTurn_separatesDisplayAnswerAndCitationsJson() {
        RagConversationTurn turn = new RagConversationTurn(
                99L, 10L, "Q",
                "Q", RagChatContext.empty());
        when(mapper.nextSequenceNo(99L)).thenReturn(2);

        String displayAnswer = "HashMap 解决冲突用拉链法；树化阈值是 8。";
        String citationsJson = "[\"100#0\",\"100#5\"]";
        service.completeTurn(7L, turn, displayAnswer, citationsJson, "trace-002");

        ArgumentCaptor<RagMessage> captor = ArgumentCaptor.forClass(RagMessage.class);
        verify(mapper, atLeastOnce()).insertMessage(captor.capture());

        RagMessage assistantMsg = captor.getAllValues().stream()
                .filter(m -> "assistant".equals(m.getRole()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("assistant 消息未写入"));

        // P3: 写入 rag_messages.content 的是 displayAnswer（不带 chunkId 标记）
        assertEquals(displayAnswer, assistantMsg.getContent(),
                "content 字段应是 displayAnswer（不带 [chunkId=...]）");
        assertFalse(assistantMsg.getContent().contains("[chunkId="),
                "displayAnswer 不应含 [chunkId=...]");

        // P3: 写入 rag_messages.citations_json 的是结构化的 chunkId 列表
        assertEquals(citationsJson, assistantMsg.getCitationsJson(),
                "citations_json 字段应是结构化 JSON 数组");
        assertEquals("trace-002", assistantMsg.getTraceId());
    }

    /**
     * P3 新增：completeTurn 新签名——citationsJson 为 null 时规范化为 "[]"。
     */
    @Test
    void completeTurn_nullCitationsJson_writesEmptyJsonArray() {
        RagConversationTurn turn = new RagConversationTurn(
                99L, 10L, "Q",
                "Q", RagChatContext.empty());
        when(mapper.nextSequenceNo(99L)).thenReturn(2);

        service.completeTurn(7L, turn, "plain answer without citations", null, "trace-003");

        ArgumentCaptor<RagMessage> captor = ArgumentCaptor.forClass(RagMessage.class);
        verify(mapper, atLeastOnce()).insertMessage(captor.capture());

        RagMessage assistantMsg = captor.getAllValues().stream()
                .filter(m -> "assistant".equals(m.getRole()))
                .findFirst()
                .orElseThrow();
        assertEquals("[]", assistantMsg.getCitationsJson(),
                "citationsJson 为 null 时应规范化为空数组");
    }

    @Test
    void completeTurn_answerWithoutCitations_writesEmptyJson() {
        RagConversationTurn turn = new RagConversationTurn(99L, 10L, "Q", "Q", RagChatContext.empty());
        when(mapper.nextSequenceNo(99L)).thenReturn(2);

        service.completeTurn(7L, turn, "just some plain answer with no citations.", null);

        ArgumentCaptor<RagMessage> captor = ArgumentCaptor.forClass(RagMessage.class);
        verify(mapper, atLeastOnce()).insertMessage(captor.capture());
        RagMessage msg = captor.getAllValues().stream()
                .filter(m -> "assistant".equals(m.getRole()))
                .findFirst()
                .orElseThrow();
        assertEquals("[]", msg.getCitationsJson(), "无引用时 citations_json 必须是空数组");
    }

    @Test
    void completeTurn_nullAnswer_writesEmptyContentSafely() {
        RagConversationTurn turn = new RagConversationTurn(99L, 10L, "Q", "Q", RagChatContext.empty());
        when(mapper.nextSequenceNo(99L)).thenReturn(2);

        // 不抛异常
        assertDoesNotThrow(() -> service.completeTurn(7L, turn, null, null));
        ArgumentCaptor<RagMessage> captor = ArgumentCaptor.forClass(RagMessage.class);
        verify(mapper, atLeastOnce()).insertMessage(captor.capture());
        RagMessage msg = captor.getAllValues().stream()
                .filter(m -> "assistant".equals(m.getRole()))
                .findFirst()
                .orElseThrow();
        assertEquals("", msg.getContent(), "null answer 应规范化为空串");
        assertEquals("[]", msg.getCitationsJson());
    }

    // ============================================================
    // 5) 消息数量达到阈值后刷新 conversation summary
    // ============================================================

    @Test
    void completeTurn_belowThreshold_skipsSummaryRefresh() {
        RagConversationTurn turn = new RagConversationTurn(99L, 10L, "Q", "Q", RagChatContext.empty());
        when(mapper.nextSequenceNo(99L)).thenReturn(2);
        when(mapper.countMessages(99L)).thenReturn(4);  // < SUMMARY_AFTER_MESSAGES 阈值

        service.completeTurn(7L, turn, "answer", null);

        verify(mapper, never()).upsertSummary(any());
    }

    @Test
    void completeTurn_meetsThreshold_refreshesConversationSummary() {
        RagConversationTurn turn = new RagConversationTurn(99L, 10L, "Q", "Q", RagChatContext.empty());
        when(mapper.nextSequenceNo(99L)).thenReturn(10);
        when(mapper.countMessages(99L)).thenReturn(10);  // 触发阈值
        when(mapper.findSummary(99L)).thenReturn(null);
        List<RagMessage> recent = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            recent.add(msg(i % 2 == 0 ? "user" : "assistant",
                    "msg-" + i + " content " + i, i + 1));
        }
        when(mapper.listRecentMessages(eq(99L), anyInt())).thenReturn(recent);

        service.completeTurn(7L, turn, "final answer [chunkId=100#0]", "trace-summary");

        ArgumentCaptor<RagConversationSummary> captor = ArgumentCaptor.forClass(RagConversationSummary.class);
        verify(mapper).upsertSummary(captor.capture());
        RagConversationSummary s = captor.getValue();
        assertNotNull(s.getSummary());
        assertTrue(s.getSummary().contains("msg-0"),
                "summary 应包含至少部分最近消息内容。actual=" + s.getSummary());
        assertEquals(99L, s.getConversationId());
        assertNotNull(s.getLastMessageId());
    }

    @Test
    void completeTurn_meetsThreshold_appendsToExistingSummary() {
        RagConversationTurn turn = new RagConversationTurn(99L, 10L, "Q", "Q", RagChatContext.empty());
        when(mapper.nextSequenceNo(99L)).thenReturn(15);
        when(mapper.countMessages(99L)).thenReturn(15);  // 触发阈值
        RagConversationSummary existing = new RagConversationSummary();
        existing.setConversationId(99L);
        existing.setSummary("Prior summary about HashMap.");
        when(mapper.findSummary(99L)).thenReturn(existing);
        List<RagMessage> recent = List.of(
                msg("user", "follow-up question", 14),
                msg("assistant", "follow-up answer", 15)
        );
        when(mapper.listRecentMessages(eq(99L), anyInt())).thenReturn(recent);

        service.completeTurn(7L, turn, "new answer", null);

        ArgumentCaptor<RagConversationSummary> captor = ArgumentCaptor.forClass(RagConversationSummary.class);
        verify(mapper).upsertSummary(captor.capture());
        RagConversationSummary s = captor.getValue();
        assertTrue(s.getSummary().contains("Prior summary about HashMap."),
                "新 summary 应拼接旧 summary。actual=" + s.getSummary());
        assertTrue(s.getSummary().contains("follow-up question"),
                "新 summary 应包含新消息。actual=" + s.getSummary());
    }

    // ============================================================
    // 辅助
    // ============================================================

    private static RagMessage msg(String role, String content, int sequence) {
        RagMessage m = new RagMessage();
        m.setId((long) sequence);
        m.setRole(role);
        m.setContent(content);
        m.setSequenceNo(sequence);
        return m;
    }
}
