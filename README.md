# Knowflow

> 知流 (Knowflow) — 一个具备 RAG 知识检索与多模态扩展能力的内容平台后端与前端。

## 仓库结构

```
.
├── docs/
│   └── screenshots/  # README 展示用的项目截图
├── knowflow_be/      # Spring Boot 3 后端（Java 21）
├── knowflow_fe/      # 前端（React 18 + Vite + TypeScript）
├── .gitignore
└── README.md         # 本文件
```

## 模块简介

### `knowflow_be` — 后端

- **技术栈**：Spring Boot 3.2.4 / Java 21 / Spring Security / Spring AI（OpenAI 兼容 + DeepSeek）/ Spring Data Redis / Kafka / Redisson / Elasticsearch / MyBatis / MySQL / Canal
- **核心能力**：
  - 多渠道账号体系（手机/邮箱 + 验证码 + JWT）
  - 知文（KnowPost）发布、Feed、计数（Kafka 聚合 + Outbox）
  - RAG 检索增强：向量召回 + BM25 + RRF 融合 + Rerank（可插拔 noop / HTTP / LLM-judge）+ Query Rewrite（multi-query / step-back / hyde）
  - 摘要问答（SUMMARY）和事实问答（TEXT_FACT）分流裁决（`agents.md` 内有完整设计）
  - 会话级用户记忆（User Memory）+ 文档主题摘要（Post Summary）
  - OSS 直传签名

### `knowflow_fe` — 前端

- **技术栈**：React 18 + TypeScript + Vite + react-router-dom + react-markdown
- **核心能力**：
  - 账号 / 验证码 / 资料
  - 知文 Feed（推荐 / 热门 / 关注流）
  - RAG 流式问答（SSE 增量）
  - 用户关系、计数

## 效果预览

### 知文 Feed

![知文 Feed 首页：本周精选 + 推荐知文瀑布流 + 右侧本周热读与热门标签](docs/screenshots/index.png)

首页聚合本周精选、推荐 / 最新 / 最受欢迎 / 关注动态四档 Feed，右侧抽屉提供热读榜与热门标签云。

### AI 阅读工作台

![AI 阅读工作台：沉浸式阅读 + 右侧知文 AI 助手（总结全文 / 提炼核心观点 / 通俗解释）](docs/screenshots/rag.png)

进入文章后左沉浸式阅读、右 AI 助手，可对当前文章做总结 / 提炼 / 通俗化解读。

## 本地启动

> ⚠️ 安全提示：**所有真实密钥都不要直接写入 `application.yml`**。本仓库的 `knowflow_be/src/main/resources/application.yml.example` 是模板，请复制为 `application.yml` 并通过环境变量注入密钥。

### 后端

```bash
cd knowflow_be
cp src/main/resources/application.yml.example src/main/resources/application.yml
# 编辑 application.yml，填入或 export 以下环境变量：
#   DB_PASSWORD / DEEPSEEK_API_KEY / OPENAI_API_KEY / OSS_* / CANAL_*
mvn spring-boot:run
```

> JDK 要求：**Java 21+**（项目使用 Java 21 stable 特性：switch pattern matching for `Boolean` / `Number`）。
>
> IDEA 端如果出现 "包 com.xxx.model 不存在"，**Build → Rebuild Project**（不是 Reload）。

### 前端

```bash
cd knowflow_fe
npm install
cp .env.example .env.local     # 填 VITE_API_BASE 等
npm run dev
```

## 隐私 / 密钥清单

上传前请确认**没有**以下内容入仓：

- 任何 `*.pem` / `*.key`（JWT 私钥、签名证书）
- `application.yml`（真实密钥版）—— 只提交 `.yml.example`
- `.env` / `.env.local`
- `dev-server*.log`
- 任何 `target/` / `dist/` / `node_modules/`

仓库已配 `.gitignore` 兜底，但仍请人工复核首次提交。

## License

MIT — 见 [LICENSE](./LICENSE)。
