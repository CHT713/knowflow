package com.cht.llm.rag.retrieve;

import com.cht.llm.rag.evidence.EvidencePipeline;
import com.cht.llm.rag.self.QueryAnalysis;
import com.cht.llm.rag.self.QueryIntent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RagEvidenceWorkflow 现在是 thin wrapper（v3 改造后），全部逻辑在 EvidencePipeline 里。
 * 本测试只验证 RagEvidenceWorkflow 正确委托给 EvidencePipeline，
 * 详细链路逻辑由 EvidencePipelineTest + EvidenceStateMachineTest 覆盖。
 *
 * @see com.cht.llm.rag.evidence.EvidencePipelineTest
 * @see com.cht.llm.rag.evidence.EvidenceStateMachineTest
 */
class RagEvidenceWorkflowTest {

    @Test
    void runDelegatesToPipeline() {
        EvidencePipeline pipeline = mock(EvidencePipeline.class);
        RagEvidenceResult expected = new RagEvidenceResult(
                java.util.List.of(), RetrievalDecision.ACCEPT, 0.9, "ok",
                java.util.List.of("1#0"), java.util.List.of("INIT", "EVAL_PENDING", "ACCEPTED"));
        when(pipeline.run(any())).thenReturn(expected);

        RagEvidenceWorkflow workflow = new RagEvidenceWorkflow(pipeline);

        QueryAnalysis analysis = new QueryAnalysis();
        analysis.setIntent(QueryIntent.TEXT_FACT);
        RagEvidenceResult actual = workflow.run(1L, "Q", analysis, 5);

        assertSame(expected, actual);
        verify(pipeline).run(any());
    }
}
