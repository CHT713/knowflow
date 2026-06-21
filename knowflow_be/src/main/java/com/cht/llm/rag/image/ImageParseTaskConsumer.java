package com.cht.llm.rag.image;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * 图片解析任务消费者（异步入索引）。
 *
 * 触发时机：
 *   - KnowPostService 在 confirmContent / publish 后，把图片列表写 Outbox；
 *   - Canal 同步到 Kafka，本消费者拿到后调 ImageRagIndexService.indexOne。
 *
 * MVP 可以直接同步调，演示架构时再切异步。
 */
@Slf4j
@Component
@ConditionalOnProperty(prefix = "rag.image", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class ImageParseTaskConsumer {

    private final ImageRagIndexService imageRagIndexService;

    @KafkaListener(topics = "image-parse-tasks", groupId = "rag-image", containerFactory = "kafkaListenerContainerFactory")
    public void onMessage(String payload) {
        // payload 形如 {"postId":1,"imageId":1001,"imageUrl":"...","objectKey":"...","sha256":"..."}
        // 这里用最简 JSON 切分（生产里换成 Jackson）
        try {
            long postId = extractLong(payload, "postId");
            long imageId = extractLong(payload, "imageId");
            String imageUrl = extractString(payload, "imageUrl");
            String objectKey = extractString(payload, "objectKey");
            String sha256 = extractString(payload, "sha256");
            imageRagIndexService.indexOne(postId, imageId, imageUrl, objectKey, sha256);
        } catch (Exception e) {
            log.warn("image parse task failed: {}, payload={}", e.getMessage(), payload);
        }
    }

    private static long extractLong(String json, String key) {
        String v = extractString(json, key);
        return v == null ? 0L : Long.parseLong(v);
    }

    private static String extractString(String json, String key) {
        String pattern = "\"" + key + "\":";
        int i = json.indexOf(pattern);
        if (i < 0) return null;
        int s = i + pattern.length();
        if (s >= json.length()) return null;
        if (json.charAt(s) == '"') {
            int e = json.indexOf('"', s + 1);
            return e < 0 ? null : json.substring(s + 1, e);
        }
        int e = json.length();
        for (int k = s; k < json.length(); k++) {
            char c = json.charAt(k);
            if (c == ',' || c == '}') { e = k; break; }
        }
        return json.substring(s, e).trim();
    }
}
