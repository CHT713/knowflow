package com.cht.llm.rag.memory;

public record RagConversationTurn(
        Long conversationId,
        Long userMessageId,
        String originalQuestion,
        String standaloneQuestion,
        RagChatContext context
) {
}
