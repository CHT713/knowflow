package com.cht.knowpost.api;

import com.cht.knowpost.api.dto.RagConversationStreamRequest;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;

import java.lang.reflect.Method;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertTrue;

class KnowPostRagControllerMappingTest {

    @Test
    void postQaStreamIsCanonicalConversationEntryAndOldConversationPathRemainsAlias() throws Exception {
        Method method = KnowPostRagController.class.getMethod(
                "qaConversationStream",
                long.class,
                RagConversationStreamRequest.class,
                Jwt.class);

        PostMapping mapping = method.getAnnotation(PostMapping.class);

        assertTrue(Arrays.asList(mapping.value()).contains("/{id}/qa/stream"));
        assertTrue(Arrays.asList(mapping.value()).contains("/{id}/qa/conversations/stream"));
    }
}
