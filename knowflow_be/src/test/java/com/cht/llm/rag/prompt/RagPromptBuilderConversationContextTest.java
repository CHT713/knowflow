package com.cht.llm.rag.prompt;

import com.cht.llm.rag.memory.RagChatContext;
import com.cht.llm.rag.memory.RagChatMessage;
import com.cht.llm.rag.retrieve.RagCandidate;
import com.cht.llm.rag.self.QueryAnalysis;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

class RagPromptBuilderConversationContextTest {

    @Test
    void userPromptIncludesConversationContextWhenProvided() {
        RagPromptBuilder b = new RagPromptBuilder();
        RagCandidate c = new RagCandidate("1#4", 1L, "HashMap uses tree bins.", "text", "Java/HashMap", 0.8, 1, Map.of());
        RagChatContext context = new RagChatContext(
                9L,
                "The user is asking about HashMap collision handling.",
                List.of(new RagChatMessage("user", "How does HashMap handle collision?")),
                List.of("The user prefers concise backend explanations.")
        );

        String prompt = b.buildUserPrompt(new QueryAnalysis(), "What about the second point?", List.of(c), context);

        assertTrue(prompt.contains("Conversation summary"));
        assertTrue(prompt.contains("HashMap collision handling"));
        assertTrue(prompt.contains("Recent conversation"));
        assertTrue(prompt.contains("prefers concise"));
        assertTrue(prompt.contains("1#4"));
    }
}
