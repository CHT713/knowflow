package com.cht.knowpost.api.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record RagConversationStreamRequest(
        /**
         * 会话 id（雪花 ID 字符串形式，避免前端 JS Number 精度丢失）。
         * null 表示首轮创建新会话；非 null 表示续接已有会话。
         * 必须为纯数字字符串（最长 20 位，覆盖 64-bit long 范围）。
         */
        @Pattern(regexp = "\\d{1,20}", message = "conversationId must be a numeric string (max 20 digits)")
        String conversationId,
        @NotBlank String question,
        Integer topK,
        Integer maxTokens,
        /**
         * 可选的检索 / 回答模式覆盖。
         * 取值（大小写不敏感，后端统一转大写）：
         *   AUTO          - 后端自动判断（默认，null 时等同此值）
         *   STRICT_POST   - 严格限定本篇知文，无证据拒答
         *   POST_SUMMARY  - 本篇知文总结
         *   POST_EXTEND   - 本篇知文扩展（GraphRAG / 实体扩展）
         *   GLOBAL_KB     - 全局知识库检索（跨知文）
         *   MCP_TOOL      - 调用 MCP 工具
         *   GENERAL_CHAT  - 走通用对话（不检索）
         * null 表示由后端 RagQueryAnalyzer 自动判断 mode。
         */
        String mode
) {
    public int effectiveTopK() {
        return topK == null ? 5 : topK;
    }

    public int effectiveMaxTokens() {
        return maxTokens == null ? 1024 : maxTokens;
    }
}