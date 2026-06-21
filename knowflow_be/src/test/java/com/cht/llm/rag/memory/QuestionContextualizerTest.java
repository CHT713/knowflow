package com.cht.llm.rag.memory;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuestionContextualizerTest {

    @Test
    void returnsOriginalQuestionWhenContextIsEmpty() {
        QuestionContextualizer contextualizer = new QuestionContextualizer();

        String out = contextualizer.toStandaloneQuestion("How does HashMap resolve collision?", RagChatContext.empty());

        assertEquals("How does HashMap resolve collision?", out);
    }

    @Test
    void followUpQuestionUsesSummaryAndRecentTurns() {
        QuestionContextualizer contextualizer = new QuestionContextualizer();
        RagChatContext context = new RagChatContext(
                100L,
                "The conversation is about HashMap collision handling.",
                List.of(
                        new RagChatMessage("user", "How does HashMap resolve collision?"),
                        new RagChatMessage("assistant", "HashMap uses linked lists and tree bins.")
                ),
                List.of("The user prefers concise backend explanations.")
        );

        String out = contextualizer.toStandaloneQuestion("What about the second point?", context);

        assertTrue(out.contains("HashMap collision handling"));
        assertTrue(out.contains("What about the second point?"));
        assertTrue(out.contains("tree bins"));
    }
}
