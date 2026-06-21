package com.cht.llm.rag.memory;

import lombok.Data;

import java.time.Instant;

@Data
public class RagConversationSummary {
    private Long conversationId;
    private String summary;
    private Long lastMessageId;
    private Instant updatedAt;
}
