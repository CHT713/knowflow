package com.cht.llm.rag.memory;

import lombok.Data;

import java.time.Instant;

@Data
public class RagPostSummary {
    private Long id;
    private Long postId;
    private String contentSha256;
    private String summaryType;
    private String headingPath;
    private String summary;
    private String modelName;
    private Instant createdAt;
    private Instant updatedAt;
}
