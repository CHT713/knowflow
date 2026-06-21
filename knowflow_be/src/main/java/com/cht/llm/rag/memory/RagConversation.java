package com.cht.llm.rag.memory;

import lombok.Data;

import java.time.Instant;

@Data
public class RagConversation {
    private Long id;
    private Long userId;
    private Long postId;
    private String title;
    private String status;
    private Instant createdAt;
    private Instant updatedAt;
}
