package com.cht.llm.rag.memory;

import lombok.Data;

import java.time.Instant;

@Data
public class RagMessage {
    private Long id;
    private Long conversationId;
    private String role;
    private String content;
    private String citationsJson;
    private String traceId;
    private Integer sequenceNo;
    private Instant createdAt;
}
