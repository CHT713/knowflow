package com.cht.llm;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class LlmConfigTest {

    @Test
    void chatClientIsCreatedFromDeepSeekChatModel() {
        LlmConfig config = new LlmConfig();
        ChatModel chatModel = mock(ChatModel.class);

        ChatClient chatClient = config.chatClient(chatModel);

        assertThat(chatClient).isNotNull();
    }
}
