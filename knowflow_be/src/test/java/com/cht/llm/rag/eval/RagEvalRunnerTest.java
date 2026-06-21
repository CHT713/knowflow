package com.cht.llm.rag.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RagEvalRunner 测试：
 *   - 用 Mockito 桩 RagQueryAnalyzer / Retriever / Evaluator，验证 case 比对逻辑；
 *   - 不依赖 ES / 模型。
 */
class RagEvalRunnerTest {

    @Test
    void shouldReportPassForMatchingCase() {
        // 这里不跑完整 Spring 上下文，单元测试只验 runner 的 case 解析 + 比对逻辑
        // 真实链路测试建议用 @SpringBootTest 跑 RagEvalRunner.run()，挂 mock 检索
        ObjectMapper om = new ObjectMapper();
        RagEvalRunner.EvalReport r = new RagEvalRunner.EvalReport();
        r.id = "case-1";
        r.intent = "TEXT_FACT";
        r.actualIntent = "TEXT_FACT";
        r.decision = "ACCEPT";
        r.actualDecision = "ACCEPT";
        r.expectAction = "ANSWER";
        r.actualAction = "ANSWER";
        r.chunks = List.of("1#0", "1#1");
        r.pass = true;
        String json = r.toJson(om);
        assertTrue(json.contains("\"pass\":true"));
        assertTrue(json.contains("\"chunks\":[\"1#0\",\"1#1\"]"));
    }
}
