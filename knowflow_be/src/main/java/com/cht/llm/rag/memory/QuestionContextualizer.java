package com.cht.llm.rag.memory;

import org.springframework.stereotype.Component;

@Component
public class QuestionContextualizer {

    private static final int MAX_CONTEXT_CHARS = 900;

    public String toStandaloneQuestion(String question, RagChatContext context) {
        if (question == null) {
            return "";
        }
        String cleanedQuestion = question.trim();
        if (cleanedQuestion.isEmpty() || context == null || context.isEmpty()) {
            return cleanedQuestion;
        }
        if (!looksLikeFollowUp(cleanedQuestion)) {
            return cleanedQuestion;
        }
        String contextText = truncate(context.compactText(), MAX_CONTEXT_CHARS);
        if (contextText.isBlank()) {
            return cleanedQuestion;
        }
        return "Conversation context:\n"
                + contextText
                + "\n\nStandalone follow-up question:\n"
                + cleanedQuestion;
    }

    private boolean looksLikeFollowUp(String question) {
        String lower = question.toLowerCase();
        if (question.length() <= 18) {
            return true;
        }
        return lower.contains("it")
                || lower.contains("that")
                || lower.contains("this")
                || lower.contains("second point")
                || lower.contains("continue")
                || question.contains("它")
                || question.contains("这个")
                || question.contains("上述")
                || question.contains("第二点")
                || question.contains("继续")
                || question.contains("那");
    }

    private static String truncate(String value, int maxChars) {
        if (value == null || value.length() <= maxChars) {
            return value == null ? "" : value;
        }
        return value.substring(0, maxChars);
    }
}
