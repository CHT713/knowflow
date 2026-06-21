package com.cht.llm.rag.memory;

import java.util.List;

public record RagChatContext(
        Long conversationId,
        String summary,
        List<RagChatMessage> recentMessages,
        List<String> userMemories,
        List<String> profileFacts,
        List<String> instructions
) {

    public RagChatContext {
        recentMessages = recentMessages == null ? List.of() : List.copyOf(recentMessages);
        userMemories = userMemories == null ? List.of() : List.copyOf(userMemories);
        profileFacts = profileFacts == null ? List.of() : List.copyOf(profileFacts);
        instructions = instructions == null ? List.of() : List.copyOf(instructions);
    }

    /**
     * 向后兼容：旧调用方只填 4 个字段时，profile_fact / instruction 默认为空列表。
     */
    public RagChatContext(Long conversationId,
                          String summary,
                          List<RagChatMessage> recentMessages,
                          List<String> userMemories) {
        this(conversationId, summary, recentMessages, userMemories, List.of(), List.of());
    }

    public static RagChatContext empty() {
        return new RagChatContext(null, "", List.of(), List.of(), List.of(), List.of());
    }

    public boolean isEmpty() {
        return isBlank(summary)
                && recentMessages.isEmpty()
                && userMemories.isEmpty()
                && profileFacts.isEmpty()
                && instructions.isEmpty();
    }

    public String compactText() {
        StringBuilder sb = new StringBuilder();
        if (!isBlank(summary)) {
            sb.append(summary.trim());
        }
        for (RagChatMessage message : recentMessages) {
            if (message != null && !message.isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append('\n');
                }
                sb.append(message.role()).append(": ").append(message.content().trim());
            }
        }
        return sb.toString();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}