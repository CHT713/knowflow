package com.cht.llm.rag.graph;

import com.cht.llm.rag.retrieve.RagCandidate;

import java.util.List;

/**
 * Graph Adapter 抽象（规划）。
 *
 * 当前真实情况：GraphContextExpander 不是 Neo4j 类知识图谱，
 *              只是 prevChunkId/nextChunkId + headingPath + 粗糙实体片段的轻量上下文扩展。
 *              抽取实体也用 4 字 n-gram 抓，根本不是真正的实体识别。
 *
 * 升级规划：
 *   - NoopGraphAdapter ：原行为，default 实现（rag.graph.adapter = noop）
 *   - Neo4jGraphAdapter：走 Spring Data Neo4j 实体关系图（规划，未接入）
 *
 * Neo4j 设计草图：
 *   节点类型：Post / Chunk / Entity / Topic / Image / Table / Author / Tag
 *   边类型：HAS_CHUNK / NEXT / UNDER_HEADING / MENTIONS / RELATED_TO / HAS_IMAGE / HAS_TABLE
 *
 *   检索流程：
 *     初召回 topN chunk
 *     -> 抽 chunk 里的实体
 *     -> Neo4j 查一跳/两跳相关 chunk（同 postId + 同 headingPath + entity type 过滤）
 *     -> 与向量/BM25 结果一起 RRF 融合
 *     -> 送 cross-encoder rerank
 *
 * 因为项目当前没有 Spring Data Neo4j 依赖，Neo4jGraphAdapter 只是骨架占位，
 * 用 ObjectProvider 注入时如果容器里没 Neo4jTemplate 就走 noop，不会启动失败。
 */
public interface GraphAdapter {
    /**
     * 在初召回的 candidates 之外，扩展更多"相关"候选。
     * 实现要保证：去重、不引入非 postId 的 chunk、分数衰减。
     */
    List<RagCandidate> expand(List<RagCandidate> initial, List<RagCandidate> allInPost);
}
