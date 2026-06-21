package com.cht.llm.rag.memory;

import lombok.Data;

import java.time.Instant;

@Data
public class RagUserMemory {
    /**
     * 记忆类型。枚举取值：
     *   - "preference"    用户偏好（我喜欢用中文、回答要简洁）
     *   - "profile_fact"  用户显式要求记住的事实（记住我叫小王）
     *   - "instruction"   用户对未来轮次的指令（以后请用 markdown）
     */
    private String memoryType;
    /**
     * 结构化键名，例如 "name" / "nickname" / "school" / "role" / "language"。
     * 仅 profile_fact / instruction 类型使用；preference 类型可空。
     */
    private String key;
    /**
     * 结构化值，例如 "小王" / "同济大学"。
     * 仅 profile_fact / instruction 类型使用；preference 类型可空。
     */
    private String value;
    /**
     * 冗余字段，向后兼容旧读路径。新写入时 = key + ":" + value（若 key 为空则仅取 value）。
     */
    private String content;
    private Long id;
    private Long userId;
    private Double confidence;
    private Long sourceConversationId;
    private Long sourceMessageId;
    private Instant expiresAt;
    private Instant createdAt;
    private Instant updatedAt;
}