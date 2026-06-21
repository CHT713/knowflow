package com.cht.llm.rag.graph;

import com.cht.llm.rag.config.RagProperties;
import com.cht.llm.rag.retrieve.RagCandidate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Neo4j GraphRAG Adapter（升级规划，当前未接入 Neo4j 依赖）。
 *
 * ============================================================
 * 当前真实情况（面试要诚实说）：
 *   - pom.xml 里没有 spring-data-neo4j 依赖；
 *   - Neo4jTemplate Bean 永远不会出现在 Spring 容器里；
 *   - 这个类只是"如果未来加 Neo4j 依赖就按这个形状接入"的完整骨架。
 *   - 即便 rag.graph.adapter=neo4j 被打开：
 *     a) Spring 容器里没有 Neo4jTemplate → getIfAvailable() 返回 null
 *     b) 自动 fallback 到 NoopGraphAdapter 的轻量扩展
 *   - 生产环境实际跑的仍是 NoopGraphAdapter
 *
 * ============================================================
 * 真接 Neo4j 时的接入步骤（完整清单）：
 *
 * 1) pom.xml 加依赖：
 *    <pre>
 *    &lt;dependency&gt;
 *      &lt;groupId&gt;org.springframework.boot&lt;/groupId&gt;
 *      &lt;artifactId&gt;spring-boot-starter-data-neo4j&lt;/artifactId&gt;
 *    &lt;/dependency&gt;
 *    </pre>
 *
 * 2) application.yml 加 Neo4j 配置：
 *    <pre>
 *    spring:
 *      neo4j:
 *        uri: bolt://localhost:7687
 *        authentication:
 *          username: neo4j
 *          password: xxx
 *    rag:
 *      graph:
 *        adapter: neo4j   # 切到这个 adapter
 *    </pre>
 *
 * 3) 实体节点定义（包 com.cht.llm.rag.graph.entity）：
 *    <pre>
 *    @Node("Chunk")      public class ChunkNode { @Id String chunkId; @Property String postId; @Property String headingPath; @Property String text; }
 *    @Node("Heading")    public class HeadingNode { @Id String headingId; @Property String headingPath; @Property Long postId; }
 *    @Node("Entity")     public class EntityNode { @Id String entity; @Property String type; }
 *    </pre>
 *
 * 4) 关系定义：
 *    <pre>
 *    HAS_NEXT      : Chunk → Chunk      (同 postId, position 邻接)
 *    IN_SECTION    : Chunk → Heading    (chunk 属于哪个 heading 小节)
 *    MENTIONS      : Chunk → Entity     (chunk 提到哪些实体)
 *    </pre>
 *
 * 5) 写入阶段（RagIndexService.refreshDocumentSummary 时）：
 *    把每个 chunk / heading / entity 写入 Neo4j 一次（用 MERGE 幂等）
 *
 * 6) 查询阶段（本文件 expand 方法）：
 *    用 Cypher 从种子 chunk 出发扩 1-2 跳
 *
 * 完整 Cypher 模板（查询阶段）：
 * <pre>
 *   // 邻接扩展：找种子的前/后 chunk
 *   MATCH (seed:Chunk)-[:HAS_NEXT]-(adj:Chunk)
 *   WHERE seed.chunkId IN $seedIds AND adj.postId = $postId
 *   RETURN adj.chunkId AS chunkId, adj.text AS text, adj.headingPath AS headingPath, 0.8 AS score
 *
 *   // 同小节扩展：找同 headingPath 下的所有 chunk
 *   MATCH (seed:Chunk)-[:IN_SECTION]->(h:Heading)<-[:IN_SECTION]-(sibling:Chunk)
 *   WHERE seed.chunkId IN $seedIds AND sibling.postId = $postId AND NOT sibling.chunkId IN $seedIds
 *   RETURN sibling.chunkId AS chunkId, sibling.text AS text, sibling.headingPath AS headingPath, 0.7 AS score
 *
 *   // 实体扩展：找种子提到实体的同 postId 其他 chunk
 *   MATCH (seed:Chunk)-[:MENTIONS]->(e:Entity)<-[:MENTIONS]-(related:Chunk)
 *   WHERE seed.chunkId IN $seedIds AND related.postId = $postId AND NOT related.chunkId IN $seedIds
 *   RETURN related.chunkId AS chunkId, related.text AS text, related.headingPath AS headingPath, 0.6 AS score
 *
 *   // 一次性三跳合并（Union All）：
 *   MATCH path = (seed:Chunk)-[r:HAS_NEXT|IN_SECTION|MENTIONS]-(related:Chunk)
 *   WHERE seed.chunkId IN $seedIds AND related.postId = $postId AND NOT related.chunkId IN $seedIds
 *   RETURN related.chunkId AS chunkId, related.text AS text, related.headingPath AS headingPath,
 *          CASE type(r)
 *            WHEN 'HAS_NEXT' THEN 0.8
 *            WHEN 'IN_SECTION' THEN 0.7
 *            WHEN 'MENTIONS' THEN 0.6
 *          END AS score
 *   LIMIT 10
 * </pre>
 *
 * 真接 Neo4j 后 expand() 实现示例：
 * <pre>
 *   Map&lt;String, Object&gt; params = Map.of(
 *       "seedIds", initial.stream().map(RagCandidate::chunkId).toList(),
 *       "postId", String.valueOf(postId));
 *   Result result = neo4jTemplate.queryExecutor().query(
 *       "MATCH (seed:Chunk)-[r:HAS_NEXT|IN_SECTION|MENTIONS]-(related:Chunk) " +
 *       "WHERE seed.chunkId IN $seedIds AND related.postId = $postId AND NOT related.chunkId IN $seedIds " +
 *       "RETURN related.chunkId AS chunkId, related.text AS text, related.headingPath AS headingPath, " +
 *       "       CASE type(r) WHEN 'HAS_NEXT' THEN 0.8 WHEN 'IN_SECTION' THEN 0.7 WHEN 'MENTIONS' THEN 0.6 END AS score " +
 *       "LIMIT 10",
 *       params);
 *
 *   List&lt;RagCandidate&gt; merged = new ArrayList&lt;&gt;(initial);
 *   for (Record record : result) {
 *       String chunkId = record.get("chunkId").asString();
 *       if (seen.contains(chunkId)) continue;
 *       merged.add(new RagCandidate(chunkId, postId,
 *               record.get("text").asString(),
 *               "text",
 *               record.get("headingPath").asString(),
 *               record.get("score").asDouble(),
 *               0,
 *               Map.of("__source", "neo4j", "__relation", record.get("r").asString())));
 *       seen.add(chunkId);
 *   }
 *   return merged;
 * </pre>
 *
 * 为什么不强加 Neo4j 运行时依赖：
 *   - MVP 阶段 NoopGraphAdapter 的 Java 端轻量扩展够用
 *   - 加 Neo4j 依赖会让 docker-compose / 部署复杂度上升
 *   - 真接 Neo4j 是 P3 优化项，文档化占位即可
 *
 * 何时该升级到 Neo4j：
 *   - 文章量 > 10 万，邻接 + 同标题扩展召回率明显下降时
 *   - 需要"跨文章实体关系"（比如用户问"Spring 和 Spring Boot 的关系"）
 *   - 部署架构里已经有 Neo4j 集群
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "rag.graph.adapter", havingValue = "neo4j")
public class Neo4jGraphAdapter implements GraphAdapter {

    private final ObjectProvider<?> neo4jTemplateProvider;  // 泛型擦除防强依赖
    private final RagProperties props;

    public Neo4jGraphAdapter(ObjectProvider<?> neo4jTemplateProvider,
                             RagProperties props) {
        this.neo4jTemplateProvider = neo4jTemplateProvider;
        this.props = props;
    }

    @Override
    public List<RagCandidate> expand(List<RagCandidate> initial, List<RagCandidate> allInPost) {
        // 探针：Spring 容器里没有 Neo4jTemplate Bean（因为没加依赖）→ 自动 fallback
        Object neo4jTemplate = neo4jTemplateProvider.getIfAvailable();
        if (neo4jTemplate == null) {
            log.warn("[Neo4jGraphAdapter] Neo4jTemplate Bean 不存在（pom 没加 spring-data-neo4j 依赖），" +
                    "自动 fallback 到 NoopGraphAdapter 行为。当前 expand() 返回 initial 不变。");
            return initial;
        }

        // 真接 Neo4j 的代码路径（占位，等接入时填充）
        // 详见类注释的 Cypher 模板 + 实现示例
        log.warn("[Neo4jGraphAdapter] 占位实现：Neo4jTemplate Bean 存在但 expand() 暂未实现，" +
                "请按类注释的 Cypher 模板完成。");
        return initial;
    }
}
