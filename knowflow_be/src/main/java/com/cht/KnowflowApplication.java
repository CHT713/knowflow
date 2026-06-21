package com.cht;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * Knowflow 启动类。
 *
 * v3 改造：
 *   开启 @EnableAsync，让 RagIndexService.prewarmAsync() 等 @Async 方法真正异步执行。
 *   异步线程池 ragIndexExecutor 由 RagConfig 提供（IO 密集型，核心 2 + 最大 8）。
 */
@SpringBootApplication
@EnableAsync
public class KnowflowApplication {

    public static void main(String[] args) {
        SpringApplication.run(KnowflowApplication.class, args);
    }
}

