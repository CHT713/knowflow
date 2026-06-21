package com.cht.llm.rag.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.concurrent.Executor;

/**
 * 显式开启 @ConfigurationProperties 绑定，避免漏写 @Component 时不生效。
 * 同时集中管理 RAG 模块自用的 HTTP 客户端 + 异步执行器。
 */
@Configuration
@EnableConfigurationProperties(RagProperties.class)
public class RagConfig {

    /**
     * RAG 模块专用 RestTemplate：拉文章内容用，带超时 + 重试。
     *
     * 超时策略（防止 CDN 慢导致 ensureIndexed 阻塞整条问答）：
     *   - connect-timeout: 3s（连不上 CDN 直接放弃）
     *   - read-timeout   : 10s（读 10s 没响应也放弃）
     *
     * 未来可替换为 OkHttp / Apache HttpClient 进一步提升性能。
     */
    @Bean("ragFetchRestTemplate")
    public RestTemplate ragFetchRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) Duration.ofSeconds(3).toMillis());
        factory.setReadTimeout((int) Duration.ofSeconds(10).toMillis());
        return new RestTemplate(factory);
    }

    /**
     * RAG 索引预热专用线程池（IO 密集型）。
     * RagIndexService.prewarmAsync(postId) 用这个 executor，避免占用业务线程。
     *
     * 参数依据：
     *   - core 2 / max 8：预热是低频操作（按文章访问），不需要太大
     *   - queue 50：缓冲突发，满了走 CallerRuns 降级（保底同步执行，不丢任务）
     */
    @Bean("ragIndexExecutor")
    public Executor ragIndexExecutor() {
        ThreadPoolTaskExecutor exec = new ThreadPoolTaskExecutor();
        exec.setCorePoolSize(2);
        exec.setMaxPoolSize(8);
        exec.setQueueCapacity(50);
        exec.setThreadNamePrefix("rag-index-");
        exec.setRejectedExecutionHandler(new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
        exec.initialize();
        return exec;
    }
}
