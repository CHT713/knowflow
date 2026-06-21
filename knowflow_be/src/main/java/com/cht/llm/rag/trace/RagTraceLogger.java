package com.cht.llm.rag.trace;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * RAG 链路 trace 日志。
 * 写一份结构化 JSON 到日志（也可对接 ELK / Loki / 自建 trace 平台），
 * 每次 QA 一条，便于面试时复盘"为什么这次答错了"。
 */
@Slf4j
@Component
public class RagTraceLogger {

    @Resource
    private ObjectMapper objectMapper;

    public String newTraceId() {
        return "rag-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    public void log(String traceId, Map<String, Object> record) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("traceId", traceId);
        body.put("component", "rag");
        body.put("ts", System.currentTimeMillis());
        if (record != null) body.putAll(record);
        try {
            log.info("rag_trace {}", objectMapper.writeValueAsString(body));
        } catch (Exception e) {
            log.info("rag_trace {}", body);
        }
    }

    public void logDecision(String traceId, long postId, String intent, List<String> chunks, String decision, double score, String action) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("postId", postId);
        r.put("intent", intent);
        r.put("retrievedChunks", chunks);
        r.put("decision", decision);
        r.put("answerSupportScore", score);
        r.put("finalAction", action);
        log(traceId, r);
    }
}
