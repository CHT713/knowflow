package com.cht.llm.rag.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * RAG 工程的统一配置入口。
 *
 * 设计原则：所有可调参数都不能在代码里硬编码，必须落在这里，方便：
 *   1) 面试时直接调参对比实验；
 *   2) 不同业务场景（图片 / 长文 / 短答）走不同 profile；
 *   3) 后续接 Self-RAG / CRAG 的阈值也可以动态调整。
 */
@ConfigurationProperties(prefix = "rag")
public class RagProperties {

    private Chunk chunk = new Chunk();
    private Retrieval retrieval = new Retrieval();
    private Quality quality = new Quality();
    private Generation generation = new Generation();
    private Image image = new Image();
    private Analyzer analyzer = new Analyzer();
    private InPost inPost = new InPost();
    /** SUMMARY / GRAPH_GLOBAL 证据选择策略预算（agents.md §18）。 */
    private Summary summary = new Summary();
    /** LLM provider 路由：主生成 / 意图识别都从这里取。 */
    private Llm llm = new Llm();
    /** Cross-Encoder Rerank 升级（当前实现是 noop，规划中接入） */
    private Rerank rerank = new Rerank();
    /** Query Rewrite 升级（multi-query / step-back / hyde；当前实现是 none） */
    private Rewrite rewrite = new Rewrite();
    /** Graph Adapter 升级（当前实现是 noop / 沿用旧 GraphContextExpander） */
    private Graph graph = new Graph();
    /** AnswerVerifier LLM judge 钩子配置 */
    private Verifier verifier = new Verifier();

    public Chunk getChunk() { return chunk; }
    public void setChunk(Chunk chunk) { this.chunk = chunk; }
    public Retrieval getRetrieval() { return retrieval; }
    public void setRetrieval(Retrieval retrieval) { this.retrieval = retrieval; }
    public Quality getQuality() { return quality; }
    public void setQuality(Quality quality) { this.quality = quality; }
    public Generation getGeneration() { return generation; }
    public void setGeneration(Generation generation) { this.generation = generation; }
    public Image getImage() { return image; }
    public void setImage(Image image) { this.image = image; }
    public Analyzer getAnalyzer() { return analyzer; }
    public void setAnalyzer(Analyzer analyzer) { this.analyzer = analyzer; }
    public InPost getInPost() { return inPost; }
    public void setInPost(InPost inPost) { this.inPost = inPost; }
    public Summary getSummary() { return summary; }
    public void setSummary(Summary summary) { this.summary = summary; }
    public Llm getLlm() { return llm; }
    public void setLlm(Llm llm) { this.llm = llm; }
    public Rerank getRerank() { return rerank; }
    public void setRerank(Rerank rerank) { this.rerank = rerank; }
    public Rewrite getRewrite() { return rewrite; }
    public void setRewrite(Rewrite rewrite) { this.rewrite = rewrite; }
    public Graph getGraph() { return graph; }
    public void setGraph(Graph graph) { this.graph = graph; }
    public Verifier getVerifier() { return verifier; }
    public void setVerifier(Verifier verifier) { this.verifier = verifier; }

    /**
     * 切片参数：长度、重叠、最小长度、策略。
     *
     * 设计意图（**注意：maxChars 不绑特定 embedding 模型**）：
     *   - maxChars = 800       控制两个目标：① embedding 粒度（chunk 太大向量偏离主题，太小语义不完整）；
     *                            ② prompt 上下文长度（topK 个 chunk 拼起来不能爆 LLM 上下文）。
     *                            不直接对齐任何 embedding 模型的 token 上限——
     *                            实际生产用的 embedding 模型是 text-embedding-v4（1536 维），
     *                            字符切块粒度主要由"召回精度 + prompt 容量"两个目标决定，不是 token 上限。
     *   - overlapChars = 100   防切断：相邻 chunk 重叠 100 字符，避免一句话横跨两个 chunk。
     *   - minChars = 80        过滤短碎块：小于 80 字符的 chunk 没有独立语义，召回时容易误命中。
     *
     * 重要：headingPath 是结构信息，**不是检索过滤条件**。
     *        真正的检索范围过滤靠 metadata.postId（在 VectorRetriever / Bm25Retriever 里下推到 ES）。
     *        headingPath 的用途：① BM25 字段命中（metadata.headingPath^2）；
     *                          ② 同标题上下文扩展（GraphContextExpander）；
     *                          ③ PromptBuilder 展示给 LLM 看结构；
     *                          ④ RetrievalEvaluator 集中度评分。
     */
    public static class Chunk {
        /**
         * 单 chunk 最大字符数（800 是经验值，主要控制 embedding 粒度和 prompt 长度）。
         * 不绑定特定 embedding 模型——token 上限取决于具体部署的 embedding 服务。
         */
        private int maxChars = 800;
        /**
         * 相邻 chunk 重叠字符数（防切断：超长段被滑窗切时，边界内容同时出现在两个 chunk 里）。
         */
        private int overlapChars = 100;
        /**
         * 单 chunk 最小字符数（小于此长度的 chunk 直接丢弃，避免短碎块污染向量召回）。
         * 注意：heading-window 模式下，仅"整段本来就短"的情况会被丢；
         *       超长段被滑窗切出来的最小块都 ≥ 700 字符，不会触发此过滤。
         */
        private int minChars = 80;
        /**
         * 切块策略：
         *   - heading-window        ：原 MVP 行为（H1/H2/H3 分段 + 字符滑窗）；
         *   - structural            ：结构优先（标题/段落/列表/代码块/表格/图片各自成块；超长段落用 sentence-window 滑窗）；
         *   - structural-parent-child：结构优先 + parent-child（小 chunk 精召回 + 大 parent chunk 补上下文）。
         *                              注意：当前实现仅"把 parent 也写进同一索引 + 用 headingPath PARENT/ 前缀和 sourceType 区分"，
         *                                    没有 parentId / childId 映射、没有召时过滤、没有取父联动——
         *                                    不是完整的 parent-child retrieval，仅是接口形态预留。
         *
         * 默认 heading-window 保持现有所有调用方行为不变。
         */
        private String strategy = "heading-window";
        /** structural-parent-child 模式下，大 parent chunk 的目标 token 上限（粗略 1 token ≈ 1.5 字符中文） */
        private int parentMaxChars = 2400;

        public int getMaxChars() { return maxChars; }
        public void setMaxChars(int maxChars) { this.maxChars = maxChars; }
        public int getOverlapChars() { return overlapChars; }
        public void setOverlapChars(int overlapChars) { this.overlapChars = overlapChars; }
        public int getMinChars() { return minChars; }
        public void setMinChars(int minChars) { this.minChars = minChars; }
        public String getStrategy() { return strategy; }
        public void setStrategy(String strategy) { this.strategy = strategy; }
        public int getParentMaxChars() { return parentMaxChars; }
        public void setParentMaxChars(int parentMaxChars) { this.parentMaxChars = parentMaxChars; }
    }

    /** 检索参数：向量 / BM25 / 融合 / 图扩展开关 */
    public static class Retrieval {
        private int vectorTopK = 20;
        private int bm25TopK = 20;
        private int finalTopK = 5;
        private boolean enableBm25 = true;
        private boolean enableGraphExpand = true;
        private String fusionMethod = "rrf";
        private double vectorWeight = 0.6;
        private double bm25Weight = 0.4;
        private int rrfK = 60;
        /** ES knn fallback 用的向量字段名；Spring AI ElasticsearchVectorStore 默认 "embedding" */
        private String embeddingField = "embedding";

        public int getVectorTopK() { return vectorTopK; }
        public void setVectorTopK(int vectorTopK) { this.vectorTopK = vectorTopK; }
        public int getBm25TopK() { return bm25TopK; }
        public void setBm25TopK(int bm25TopK) { this.bm25TopK = bm25TopK; }
        public int getFinalTopK() { return finalTopK; }
        public void setFinalTopK(int finalTopK) { this.finalTopK = finalTopK; }
        public boolean isEnableBm25() { return enableBm25; }
        public void setEnableBm25(boolean enableBm25) { this.enableBm25 = enableBm25; }
        public boolean isEnableGraphExpand() { return enableGraphExpand; }
        public void setEnableGraphExpand(boolean enableGraphExpand) { this.enableGraphExpand = enableGraphExpand; }
        public String getFusionMethod() { return fusionMethod; }
        public void setFusionMethod(String fusionMethod) { this.fusionMethod = fusionMethod; }
        public double getVectorWeight() { return vectorWeight; }
        public void setVectorWeight(double vectorWeight) { this.vectorWeight = vectorWeight; }
        public double getBm25Weight() { return bm25Weight; }
        public void setBm25Weight(double bm25Weight) { this.bm25Weight = bm25Weight; }
        public int getRrfK() { return rrfK; }
        public void setRrfK(int rrfK) { this.rrfK = rrfK; }
        public String getEmbeddingField() { return embeddingField; }
        public void setEmbeddingField(String embeddingField) { this.embeddingField = embeddingField; }
    }

    /**
     * Cross-Encoder Rerank 配置。
     *
     * 当前真实情况：项目里没有真正的 cross-encoder rerank；
     *              HybridFusion 做的只是向量+BM25 通道的 RRF 融合，不是 query-doc 相关性重排。
     * 升级规划：把 RRF 之后的 topN 候选送进 Reranker，按 query-doc 语义相关性重新打分。
     *
     * 字段说明：
     *   - enabled  : 总开关；关闭时 Reranker 是 Noop（直接返回原顺序），不破现有行为
     *   - mode     : noop | http | llm-judge；默认 noop（保持 MVP 行为）
     *   - http     : BGE-reranker / Cohere Rerank / Jina reranker 这类 HTTP 服务
     *   - llm-judge: 用 LLM 给 (query, chunk) 打分；本项目里走 OpenAI 兼容 ChatClient
     *   - topK     : rerank 截断；<=0 时不截断
     *   - llmProvider: llm-judge 模式用哪个 LLM provider（跟 rag.llm.providers 复用）
     */
    public static class Rerank {
        private boolean enabled = false;
        private String mode = "noop";
        private int topK = 5;
        private int timeoutMs = 6000;
        /** http 模式：自建 cross-encoder 服务的 endpoint */
        private String httpEndpoint = "";
        private String httpApiKey = "";
        private String httpModel = "";
        /** llm-judge 模式：跟 rag.llm.providers.* 里的某一项对齐 */
        private String llmProvider = "deepseek";

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getMode() { return mode; }
        public void setMode(String mode) { this.mode = mode; }
        public int getTopK() { return topK; }
        public void setTopK(int topK) { this.topK = topK; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
        public String getHttpEndpoint() { return httpEndpoint; }
        public void setHttpEndpoint(String httpEndpoint) { this.httpEndpoint = httpEndpoint; }
        public String getHttpApiKey() { return httpApiKey; }
        public void setHttpApiKey(String httpApiKey) { this.httpApiKey = httpApiKey; }
        public String getHttpModel() { return httpModel; }
        public void setHttpModel(String httpModel) { this.httpModel = httpModel; }
        public String getLlmProvider() { return llmProvider; }
        public void setLlmProvider(String llmProvider) { this.llmProvider = llmProvider; }
    }

    /**
     * Query Rewrite 升级配置（multi-query / step-back / HyDE）。
     *
     * 当前真实情况：RagQueryAnalyzer.rewriteAndRetrieve() 只做口语词去除，没接 LLM rewrite。
     * 升级规划：在 RRF 之前对同一个问题生成多路 query，分别检索再融合。
     *
     *   - enabled  : 总开关；关闭时走原 rewriteAndRetrieve
     *   - mode     : none | multi-query | step-back | hyde；默认 none
     *   - multi-query: 对同一个问题生成 N 个变体分别检索再融合
     *   - step-back  : 用户问很细的问题但检索不到时，先抽象成"整体流程"再检索背景
     *   - hyde       : 先让模型生成假设答案，用假设答案做向量检索
     *   - 注意：HyDE 的假设答案只用于召回，不进入最终 prompt，避免引入幻觉
     */
    public static class Rewrite {
        private boolean enabled = false;
        private String mode = "none";
        private int multiQueryCount = 3;
        private int timeoutMs = 6000;
        private String llmProvider = "deepseek";

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getMode() { return mode; }
        public void setMode(String mode) { this.mode = mode; }
        public int getMultiQueryCount() { return multiQueryCount; }
        public void setMultiQueryCount(int multiQueryCount) { this.multiQueryCount = multiQueryCount; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
        public String getLlmProvider() { return llmProvider; }
        public void setLlmProvider(String llmProvider) { this.llmProvider = llmProvider; }
    }

    /**
     * Graph Adapter 升级配置。
     *
     * 当前真实情况：GraphContextExpander 不是 Neo4j 类知识图谱，只是
     *              prevChunkId/nextChunkId + headingPath + 粗糙实体片段的轻量上下文扩展。
     * 升级规划：把 graph adapter 抽成接口，默认实现保留原行为（NoopGraphAdapter / 沿用旧实现），
     *          接 Neo4j 时由另一个实现走真实图查询。
     */
    public static class Graph {
        /**
         * 适配器类型：none | noop | neo4j
         *   - none : 不做任何图扩展（仅靠向量+BM25+RRF）
         *   - noop : 沿用 GraphContextExpander 当前的轻量实现（默认）
         *   - neo4j: 走 Spring Data Neo4j 实体关系图（规划中，未接入）
         */
        private String adapter = "noop";
        private String neo4jUri = "";
        private String neo4jUser = "";
        private String neo4jPassword = "";
        private int maxHops = 2;
        private int maxExtra = 8;

        public String getAdapter() { return adapter; }
        public void setAdapter(String adapter) { this.adapter = adapter; }
        public String getNeo4jUri() { return neo4jUri; }
        public void setNeo4jUri(String neo4jUri) { this.neo4jUri = neo4jUri; }
        public String getNeo4jUser() { return neo4jUser; }
        public void setNeo4jUser(String neo4jUser) { this.neo4jUser = neo4jUser; }
        public String getNeo4jPassword() { return neo4jPassword; }
        public void setNeo4jPassword(String neo4jPassword) { this.neo4jPassword = neo4jPassword; }
        public int getMaxHops() { return maxHops; }
        public void setMaxHops(int maxHops) { this.maxHops = maxHops; }
        public int getMaxExtra() { return maxExtra; }
        public void setMaxExtra(int maxExtra) { this.maxExtra = maxExtra; }
    }

    /** 质量阈值：CRAG / Self-RAG 拒答用 */
    public static class Quality {
        private double minEvidenceScore = 0.45;
        private double minAnswerSupportScore = 0.6;
        private double acceptTop1Score = 0.75;
        /**
         * SUMMARY 类问题最低 chunk 覆盖数（agents.md §10 + §3）：
         *   摘要合成至少需要 N 个 chunk 才算"有覆盖"。
         *   低于此阈值走 EXPAND / REFUSE，不再继续往下游 verifier 阶段。
         *   与事实问答的 min-answer-support-score 含义不同，必须分开配置。
         *   默认 3：开头 + 1 个中段 + 结尾 的最小可用组合。
         */
        private int minSummaryCoverage = 3;
        /**
         * 升级规划：是否启用 evaluateRich() 启发式决策。
         * 关闭时走老 evaluate()（纯阈值），行为完全等价于 MVP。
         * 打开后综合：top1 分数 + top1-top2 margin + 子问题覆盖 + evidence preference。
         */
        private boolean richEvaluator = false;
        /**
         * 升级规划：是否启用 AnswerVerifier 的 LLM judge 钩子。
         * 关闭时走 MVP（base+lexical）路径；打开后叠加 LLM judge 分数（权重 0.4）。
         */
        private boolean verifierLlmJudge = false;

        public double getMinEvidenceScore() { return minEvidenceScore; }
        public void setMinEvidenceScore(double minEvidenceScore) { this.minEvidenceScore = minEvidenceScore; }
        public double getMinAnswerSupportScore() { return minAnswerSupportScore; }
        public void setMinAnswerSupportScore(double minAnswerSupportScore) { this.minAnswerSupportScore = minAnswerSupportScore; }
        public double getAcceptTop1Score() { return acceptTop1Score; }
        public void setAcceptTop1Score(double acceptTop1Score) { this.acceptTop1Score = acceptTop1Score; }
        public int getMinSummaryCoverage() { return minSummaryCoverage; }
        public void setMinSummaryCoverage(int minSummaryCoverage) { this.minSummaryCoverage = minSummaryCoverage; }
        public boolean isRichEvaluator() { return richEvaluator; }
        public void setRichEvaluator(boolean richEvaluator) { this.richEvaluator = richEvaluator; }
        public boolean isVerifierLlmJudge() { return verifierLlmJudge; }
        public void setVerifierLlmJudge(boolean verifierLlmJudge) { this.verifierLlmJudge = verifierLlmJudge; }
    }

    /**
     * AnswerVerifier 升级配置（LLM judge 钩子）。
     *
     * 当前真实情况：项目 AnswerVerifier 是规则版（base + lexical）；
     *              verifier.llm-judge 默认 false，不调 LLM。
     * 升级规划：打开后用 LLM 给"答案句 vs 对应 evidence"打分，叠加在 MVP 分数上。
     */
    public static class Verifier {
        private String llmProvider = "deepseek";
        private int timeoutMs = 6000;

        public String getLlmProvider() { return llmProvider; }
        public void setLlmProvider(String llmProvider) { this.llmProvider = llmProvider; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
    }

    /** 生成参数：模型名 / 温度 / token 上限 */
    public static class Generation {
        private String modelName = "deepseek-chat";
        private double temperature = 0.2;
        private int maxTokens = 1024;
        /**
         * P4: SUMMARY / GRAPH_GLOBAL 专属 token 上限。
         * 长文总结默认 maxTokens=1024 不够（经常被截断成"未完待续"），单独配 2048。
         * TEXT_FACT / IMAGE / CHAT 等仍走 maxTokens，不受影响。
         */
        private int summaryMaxTokens = 2048;

        public String getModelName() { return modelName; }
        public void setModelName(String modelName) { this.modelName = modelName; }
        public double getTemperature() { return temperature; }
        public void setTemperature(double temperature) { this.temperature = temperature; }
        public int getMaxTokens() { return maxTokens; }
        public void setMaxTokens(int maxTokens) { this.maxTokens = maxTokens; }
        public int getSummaryMaxTokens() { return summaryMaxTokens; }
        public void setSummaryMaxTokens(int summaryMaxTokens) { this.summaryMaxTokens = summaryMaxTokens; }
    }

    /** 图片 RAG 开关：避免没接入 OCR 时强行启动 */
    public static class Image {
        private boolean enabled = false;
        private String modelVersion = "v1";
        private int maxPerPost = 1000;
        /** OCR 最小置信度，低于此值的图片直接丢弃不入索引 */
        private double minConfidence = 0.3;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public String getModelVersion() { return modelVersion; }
        public void setModelVersion(String modelVersion) { this.modelVersion = modelVersion; }
        public int getMaxPerPost() { return maxPerPost; }
        public void setMaxPerPost(int maxPerPost) { this.maxPerPost = maxPerPost; }
        public double getMinConfidence() { return minConfidence; }
        public void setMinConfidence(double minConfidence) { this.minConfidence = minConfidence; }
    }

    /**
     * RagQueryAnalyzer 规则兜底的关键词集合。
     * 进阶方案是 LLM JSON，这里给可配置的回退路径：
     *   - 含 summaryKeywords   -> SUMMARY
     *   - 含 imageKeywords     -> IMAGE
     *   - 含 graphKeywords     -> GRAPH_GLOBAL
     *   - 含 outOfScopeKeywords-> OUT_OF_SCOPE
     *
     * 走 LLM 路径时：
     *   1) 先跑规则：命中 OUT_OF_SCOPE 直接拒；命中 SUMMARY/IMAGE/GRAPH_GLOBAL 仍继续走 LLM 做"二次确认 + query rewrite"；
     *   2) 规则没命中或 LLM 关闭时，直接 LLM 分类；
     *   3) LLM 失败 / 超时统一回退到规则结果，保证不把请求打挂。
     */
    public static class Analyzer {
        /** 是否启用大模型意图识别（关掉就回到纯规则） */
        private boolean useLlm = true;
        /** 意图识别用哪个 provider；空 = 跟随 rag.llm.active */
        private String llmProvider = "deepseek";
        private double llmTemperature = 0.0;
        private int llmMaxTokens = 256;
        private int llmTimeoutMs = 8000;

        private List<String> summaryKeywords = new ArrayList<>(List.of("总结", "概括", "整篇", "全文", "summary", "summarize"));
        private List<String> imageKeywords = new ArrayList<>(List.of("图", "截图", "图片", "表格", "表格里", "image", "picture", "chart"));
        private List<String> graphKeywords = new ArrayList<>(List.of("对比", "关系", "主题", "全局", "跨段落", "跨章"));
        private List<String> outOfScopeKeywords = new ArrayList<>(List.of("源码", "github", "仓库", "outbox", "kafka", "canal 配置"));

        /**
         * 文档级摘要意图 — 范围词（"指向当前文章/全文"的指代词）。
         *
         * 与 summaryKeywords 是 OR 关系：summaryKeywords 是动作词直命中（"总结这篇文章"），
         * 本字段是"范围词"，必须与 summaryActionKeywords 联合命中（"这篇文章主要讲什么"）。
         * 用二维匹配（scope × action）覆盖一类问题，而非硬编码特定问法。
         */
        private List<String> summaryScopeKeywords = new ArrayList<>(List.of(
                "这篇文章", "本文", "当前知文", "全文", "整篇", "主要内容", "核心观点", "主题", "这篇"
        ));
        /**
         * 文档级摘要意图 — 摘要动作词（"概括/讲/介绍/梳理/归纳"等描述文章动作的词）。
         *
         * 与 summaryScopeKeywords 联合使用：两个集合任一项同时命中才算文档级摘要。
         */
        private List<String> summaryActionKeywords = new ArrayList<>(List.of(
                "说什么", "讲什么", "讲了啥", "总结", "概括", "梳理", "介绍了什么",
                "介绍", "大意", "中心思想", "归纳", "讲了哪些", "有哪些内容"
        ));

        public boolean isUseLlm() { return useLlm; }
        public void setUseLlm(boolean useLlm) { this.useLlm = useLlm; }
        public String getLlmProvider() { return llmProvider; }
        public void setLlmProvider(String llmProvider) { this.llmProvider = llmProvider; }
        public double getLlmTemperature() { return llmTemperature; }
        public void setLlmTemperature(double llmTemperature) { this.llmTemperature = llmTemperature; }
        public int getLlmMaxTokens() { return llmMaxTokens; }
        public void setLlmMaxTokens(int llmMaxTokens) { this.llmMaxTokens = llmMaxTokens; }
        public int getLlmTimeoutMs() { return llmTimeoutMs; }
        public void setLlmTimeoutMs(int llmTimeoutMs) { this.llmTimeoutMs = llmTimeoutMs; }

        public List<String> getSummaryKeywords() { return summaryKeywords; }
        public void setSummaryKeywords(List<String> summaryKeywords) { this.summaryKeywords = summaryKeywords; }
        public List<String> getImageKeywords() { return imageKeywords; }
        public void setImageKeywords(List<String> imageKeywords) { this.imageKeywords = imageKeywords; }
        public List<String> getGraphKeywords() { return graphKeywords; }
        public void setGraphKeywords(List<String> graphKeywords) { this.graphKeywords = graphKeywords; }
        public List<String> getOutOfScopeKeywords() { return outOfScopeKeywords; }
        public void setOutOfScopeKeywords(List<String> outOfScopeKeywords) { this.outOfScopeKeywords = outOfScopeKeywords; }
        public List<String> getSummaryScopeKeywords() { return summaryScopeKeywords; }
        public void setSummaryScopeKeywords(List<String> summaryScopeKeywords) { this.summaryScopeKeywords = summaryScopeKeywords; }
        public List<String> getSummaryActionKeywords() { return summaryActionKeywords; }
        public void setSummaryActionKeywords(List<String> summaryActionKeywords) { this.summaryActionKeywords = summaryActionKeywords; }
    }

    /**
     * LLM provider 路由配置。
     *
     * 三个 provider 都接 OpenAI 兼容协议，差异只在 base-url + api-key + model：
     *   - deepseek：spring-ai 自带 starter，直接拿 deepSeekChatModel
     *   - bailian ：百炼，OpenAI 兼容，自己 new OpenAiApi + OpenAiChatModel
     *   - minmax  ：MiniMax，OpenAI 兼容，自己 new OpenAiApi + OpenAiChatModel
     *
     * 哪一家没配齐 api-key 也不影响启动，只是那个 provider 的 ChatClient 拿不到，会被 Router 跳过。
     */
    public static class Llm {
        /** 主生成走哪个 provider；RagOrchestrator 用 */
        private String active = "deepseek";
        /** 通用超时（仅自定义 openai provider 生效） */
        private int timeoutMs = 30000;
        private Providers providers = new Providers();

        public String getActive() { return active; }
        public void setActive(String active) { this.active = active; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
        public Providers getProviders() { return providers; }
        public void setProviders(Providers providers) { this.providers = providers; }

        public static class Providers {
            // 注意：api-key / base-url / chat-model 必须由 application.yml 通过
            // rag.llm.providers.<name>.* 配置（或环境变量 DEEPSEEK_API_KEY / BAILIAN_API_KEY / MINIMAX_API_KEY 注入）。
            // 这里只保留 enabled 默认 true；密钥相关字段保持空字符串，由配置中心 / 启动参数注入。
            private Provider deepseek = new Provider("https://api.deepseek.com", "", "deepseek-chat", true);
            private Provider bailian = new Provider("https://dashscope.aliyuncs.com/compatible-mode", "", "qwen-plus", true);
            private Provider minmax = new Provider("https://api.minimax.chat/v1", "", "MiniMax-Text-01", true);

            public Provider getDeepseek() { return deepseek; }
            public void setDeepseek(Provider deepseek) { this.deepseek = deepseek; }
            public Provider getBailian() { return bailian; }
            public void setBailian(Provider bailian) { this.bailian = bailian; }
            public Provider getMinmax() { return minmax; }
            public void setMinmax(Provider minmax) { this.minmax = minmax; }

            public Provider get(String name) {
                if (name == null) return null;
                return switch (name.trim().toLowerCase()) {
                    case "deepseek" -> deepseek;
                    case "bailian", "dashscope", "aliyun" -> bailian;
                    case "minmax", "minimax" -> minmax;
                    default -> null;
                };
            }
        }

        public static class Provider {
            private boolean enabled = true;
            private String apiKey = "";
            private String baseUrl = "";
            private String chatModel = "";
            /** 单 provider 自己的超时；<=0 时回退到 Llm.timeoutMs */
            private int timeoutMs = 0;

            public Provider() {}
            public Provider(String baseUrl, String apiKey, String chatModel, boolean enabled) {
                this.baseUrl = baseUrl;
                this.apiKey = apiKey;
                this.chatModel = chatModel;
                this.enabled = enabled;
            }
            public boolean isEnabled() { return enabled; }
            public void setEnabled(boolean enabled) { this.enabled = enabled; }
            public String getApiKey() { return apiKey; }
            public void setApiKey(String apiKey) { this.apiKey = apiKey; }
            public String getBaseUrl() { return baseUrl; }
            public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
            public String getChatModel() { return chatModel; }
            public void setChatModel(String chatModel) { this.chatModel = chatModel; }
            public int getTimeoutMs() { return timeoutMs; }
            public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
            public int getTimeoutMsSafe() {
                return timeoutMs > 0 ? timeoutMs : 30000;
            }
            /** apiKey 是空 / 占位 / null 视为没配 */
            public boolean isConfigured() {
                return apiKey != null
                        && !apiKey.isBlank()
                        && !apiKey.contains("写你自己的")
                        && !apiKey.contains("YOUR_")
                        && !apiKey.contains("your_");
            }
        }
    }

    /** 同 postId 全部 chunk 拉取上限（GraphRAG 用） */
    public static class InPost {
        private int maxPerPost = 1000;
        public int getMaxPerPost() { return maxPerPost; }
        public void setMaxPerPost(int maxPerPost) { this.maxPerPost = maxPerPost; }
    }

    /**
     * SUMMARY / GRAPH_GLOBAL 证据选择策略预算（agents.md §18）。
     *
     * 设计要点：
     *   - max-evidence-chunks  最多选多少个 chunk 进 prompt（开头 1 + 主要 heading + 结尾 1 + 必要补足）
     *   - max-context-chars    累积 chunk 文本字符上限，超出时再按 heading 多样性裁剪
     *   - llm-topic-summary    是否在索引期异步生成 document_topic_summary（§15 LLM 路径开关，默认 false 仍走 extractive-v1）
     *
     * 注意：
     *   - 这两个预算独立于 Quality.min-summary-coverage：后者是"够不够"的硬门槛（不达就 REFUSE），
     *     这两个是"别塞太多"的硬上限（防止 5 万字长文把全文塞进 prompt）。
     *   - 不要复用 fact 类问题的预算，SUMMARY 问题的核心是"覆盖"，不是"精确匹配"。
     */
    public static class Summary {
        /** 最多选多少个 chunk 进 prompt。agents.md §18 默认 10~12。 */
        private int maxEvidenceChunks = 12;
        /** 累积 chunk 文本字符上限。agents.md §18 默认 8000~10000 字符。 */
        private int maxContextChars = 10000;
        /** 是否启用索引期异步 LLM document_topic_summary 生成（agents.md §15）。默认 false → extractive-v1。 */
        private boolean llmTopicSummary = false;
        /** LLM 主题摘要用哪个 provider（与 rag.llm.providers 复用）。 */
        private String llmProvider = "deepseek";
        /** LLM 主题摘要超时（毫秒）。 */
        private int llmTimeoutMs = 8000;
        /** LLM 主题摘要目标字符数。 */
        private int llmTargetChars = 500;

        public int getMaxEvidenceChunks() { return maxEvidenceChunks; }
        public void setMaxEvidenceChunks(int maxEvidenceChunks) { this.maxEvidenceChunks = maxEvidenceChunks; }
        public int getMaxContextChars() { return maxContextChars; }
        public void setMaxContextChars(int maxContextChars) { this.maxContextChars = maxContextChars; }
        public boolean isLlmTopicSummary() { return llmTopicSummary; }
        public void setLlmTopicSummary(boolean llmTopicSummary) { this.llmTopicSummary = llmTopicSummary; }
        public String getLlmProvider() { return llmProvider; }
        public void setLlmProvider(String llmProvider) { this.llmProvider = llmProvider; }
        public int getLlmTimeoutMs() { return llmTimeoutMs; }
        public void setLlmTimeoutMs(int llmTimeoutMs) { this.llmTimeoutMs = llmTimeoutMs; }
        public int getLlmTargetChars() { return llmTargetChars; }
        public void setLlmTargetChars(int llmTargetChars) { this.llmTargetChars = llmTargetChars; }
    }
}
