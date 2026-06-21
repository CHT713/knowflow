package com.cht.llm.rag.memory;

public record RagChatMessage(String role, String content) {

    public boolean isBlank() {
        return content == null || content.isBlank();
    }
}
