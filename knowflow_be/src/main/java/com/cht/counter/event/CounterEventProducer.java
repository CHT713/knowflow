package com.cht.counter.event;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

/**
 * 计数事件生产者。
 *  充当业务系统和 Kafka 消息队列之间的桥梁。
 * <p>职责：将业务产生的计数增量事件异步发送到 Kafka 主题，供聚合消费者处理。</p>
 */
@Service
public class CounterEventProducer {
    private final KafkaTemplate<String, String> kafka;
    // 这是 Jackson 库的核心类，专门用来做序列化（把 Java 对象变成 JSON 字符串）和反序列化。
    private final ObjectMapper objectMapper;

    // 构造器注入 (Constructor Injection)
    public CounterEventProducer(KafkaTemplate<String, String> kafka, ObjectMapper objectMapper) {
        this.kafka = kafka;
        this.objectMapper = objectMapper;
    }

    /**
     * 发布计数事件到 Kafka。
     * @param event 计数事件（实体类型、ID、指标、delta 等）
     */
    public void publish(CounterEvent event) {
        try {
            // // 1. 序列化：将 Java 对象转换成 JSON 字符串
            String payload = objectMapper.writeValueAsString(event);
            // // 2. 发送消息：发送到指定的 Kafka Topic
            kafka.send(CounterTopics.EVENTS, payload); // 异步写入计数事件主题（幂等生产已在配置启用）
        } catch (JsonProcessingException e) {
            // 生产异常不抛出影响主流程；可接入告警

           /* 意图：假设用户点赞成功了，写入了数据库，但是在发送 Kafka 统计数据时，因为某种奇葩原因 JSON 转换报错了。如果不 catch 并吞掉这个异常，异常会向上抛出，导致用户的“点赞”操作报错甚至事务回滚。

            代价：这属于“降级策略”，宁可丢弃少量的统计数据，也要保证核心业务（用户点赞）的可用性。正如注释所说，这里最好的做法是在 catch 里加上 log.error 打印日志并接入告警系统。*/
        }
    }
}