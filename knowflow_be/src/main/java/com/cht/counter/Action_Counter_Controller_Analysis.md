# ActionController 与 CounterController 流程分析与代码解读

## 一、两个 Controller 的职责划分

| Controller | 职责 | 请求类型 | 示例 |
|------------|------|----------|------|
| **ActionController** | 处理用户行为（写操作） | POST | 点赞、收藏 |
| **CounterController** | 读取计数数据（读操作） | GET | 获取点赞数、收藏数 |

---

## 二、ActionController 流程分析

### 2.1 接口概览

```
POST /api/v1/action/like      - 点赞
POST /api/v1/action/unlike     - 取消点赞
POST /api/v1/action/fav       - 收藏
POST /api/v1/action/unfav     - 取消收藏
```

### 2.2 核心流程图

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                           POST /api/v1/action/like                           │
└─────────────────────────────────────────────────────────────────────────────┘
                                      │
                                      ▼
                          ┌───────────────────────┐
                          │ 1. 接收请求参数         │
                          │    ActionRequest      │
                          │    - entityType        │
                          │    - entityId          │
                          └───────────────────────┘
                                      │
                                      ▼
                          ┌───────────────────────┐
                          │ 2. 从 JWT 提取用户ID   │
                          │    jwt.extractUserId()│
                          └───────────────────────┘
                                      │
                                      ▼
                          ┌───────────────────────┐
                          │ 3. 调用 counterService │
                          │    .like(etype, eid,  │
                          │     userId)           │
                          └───────────────────────┘
                                      │
                    ┌─────────────────┴─────────────────┐
                    ▼                                   ▼
        ┌───────────────────────┐           ┌───────────────────────┐
        │ 返回 changed=true     │           │ 返回 changed=false    │
        │ (状态发生变化)         │           │ (状态未变化，重复点击) │
        └───────────────────────┘           └───────────────────────┘
                    │                                   │
                    └───────────────┬─────────────────────┘
                                      ▼
                          ┌───────────────────────┐
                          │ 4. 再次查询当前状态     │
                          │    isLiked()          │
                          └───────────────────────┘
                                      │
                                      ▼
                          ┌───────────────────────┐
                          │ 5. 返回响应            │
                          │    {changed, liked}   │
                          └───────────────────────┘
```

### 2.3 like() 方法详解（第34-43行）

```java
@PostMapping("/like")
public ResponseEntity<Map<String, Object>> like(
        @Valid @RequestBody ActionRequest req,      // 请求体：entityType, entityId
        @AuthenticationPrincipal Jwt jwt) {          // 从Security Context获取登录用户

    long uid = jwtService.extractUserId(jwt);        // 从JWT令牌中提取用户ID

    // 核心业务：执行点赞操作
    boolean changed = counterService.like(
        req.getEntityType(),   // 实体类型，如 "knowpost"
        req.getEntityId(),     // 实体ID，如 "123"
        uid                    // 当前用户ID
    );

    // 返回操作结果和当前状态
    return ResponseEntity.ok(Map.of(
        "changed", changed,                    // 操作是否改变了状态（避免重复点赞）
        "liked", counterService.isLiked(       // 当前是否已点赞
            req.getEntityType(),
            req.getEntityId(),
            uid
        )
    ));
}
```

### 2.4 为什么要返回 changed 和当前状态？

**目的**：解决重复点击问题

```
用户点击点赞按钮
       │
       ▼
   后端执行 like()
       │
       ├── changed = true  → 用户之前没点赞，现在点赞成功
       │                   → 前端显示"已点赞"状态
       │
       └── changed = false → 用户已经点过赞了（幂等操作）
                        → 前端保持"已点赞"状态，不做额外UI变化
```

**前端逻辑示例**：
```javascript
const result = await api.like(entityType, entityId);
if (result.changed) {
    // 状态确实变化了，更新UI
    updateLikeButton(result.liked);
} else {
    // 重复点击，什么都不做
}
```

---

## 三、CounterController 流程分析

### 3.1 接口概览

```
GET /api/v1/counter/{etype}/{eid}              - 获取所有指标计数
GET /api/v1/counter/{etype}/{eid}?metrics=like - 获取指定指标计数
```

### 3.2 核心流程图

```
┌─────────────────────────────────────────────────────────────────────────────┐
│                        GET /api/v1/counter/{etype}/{eid}                    │
└─────────────────────────────────────────────────────────────────────────────┘
                                      │
                                      ▼
                          ┌───────────────────────┐
                          │ 1. 接收路径参数         │
                          │    etype = "knowpost"  │
                          │    eid = "123"        │
                          └───────────────────────┘
                                      │
                                      ▼
                          ┌───────────────────────┐
                          │ 2. 处理 metrics 参数   │
                          │    （可选查询条件）     │
                          └───────────────────────┘
                                      │
                          ┌───────────┴───────────┐
                          ▼                       ▼
              ┌───────────────────┐   ┌───────────────────┐
              │ metrics 为空        │   │ metrics 有值       │
              │ 返回全部支持指标     │   │ 过滤后返回指定指标   │
              │ like, fav          │   │ like 或 fav       │
              └───────────────────┘   └───────────────────┘
                          │                       │
                          └───────────┬───────────┘
                                      ▼
                          ┌───────────────────────┐
                          │ 3. 调用 counterService │
                          │    .getCounts()       │
                          └───────────────────────┘
                                      │
                                      ▼
                          ┌───────────────────────┐
                          │ 4. 返回 CountsResponse │
                          │    {etype, eid,       │
                          │     counts: {like:10, │
                          │            fav:5}}    │
                          └───────────────────────┘
```

### 3.3 getCounts() 方法详解（第30-47行）

```java
@GetMapping("/{etype}/{eid}")  // 路径变量：实体类型和实体ID
public ResponseEntity<CountsResponse> getCounts(
        @PathVariable("etype") String entityType,    // 路径参数：实体类型
        @PathVariable("eid") String entityId,        // 路径参数：实体ID
        @RequestParam(value = "metrics",             // 查询参数：指标列表（可选）
                      required = false) String metricsStr) {

    // Step 1: 解析 metrics 参数
    List<String> metrics;
    if (metricsStr == null || metricsStr.isBlank()) {
        // 未指定，返回全部支持指标
        metrics = new ArrayList<>(CounterSchema.SUPPORTED_METRICS);
    } else {
        // 指定了，按逗号分隔并过滤不支持的指标
        metrics = Arrays.stream(metricsStr.split(","))
                .map(String::trim)                           // 去除空格
                .filter(CounterSchema.SUPPORTED_METRICS::contains) // 只保留支持的指标
                .toList();
    }

    // Step 2: 调用服务层获取计数
    Map<String, Long> counts = counterService.getCounts(
        entityType,   // "knowpost"
        entityId,     // "123"
        metrics       // ["like", "fav"]
    );

    // Step 3: 封装并返回响应
    return ResponseEntity.ok(new CountsResponse(entityType, entityId, counts));
}
```

### 3.4 请求响应示例

**示例1：获取所有指标**
```
GET /api/v1/counter/knowpost/123

Response:
{
    "entityType": "knowpost",
    "entityId": "123",
    "counts": {
        "like": 100,
        "fav": 25
    }
}
```

**示例2：获取指定指标**
```
GET /api/v1/counter/knowpost/123?metrics=like

Response:
{
    "entityType": "knowpost",
    "entityId": "123",
    "counts": {
        "like": 100
    }
}
```

---

## 四、代码阅读指南

### 4.1 如何快速理解 Controller 层

**阅读顺序**：先看注解 → 再看参数 → 最后看返回值

```
@RestController                    ← 1. 标记为 REST 控制器
@RequestMapping("/api/v1/action")  ← 2. 所有接口的前缀路径
                                        │
@PostMapping("/like")               ← 3. HTTP方法和具体路径
public ResponseEntity<...> like(    ← 4. 方法签名
    @RequestBody ActionRequest req, ← 5. 请求体参数
    @AuthenticationPrincipal Jwt jwt ← 6. 从 Security Context 获取用户
) {
    // 业务逻辑
    return ResponseEntity.ok(...);   ← 7. 返回 JSON 响应
}
```

### 4.2 关键注解说明

| 注解 | 作用 | 示例 |
|------|------|------|
| `@RestController` | = `@Controller` + `@ResponseBody`，所有方法返回 JSON | - |
| `@RequestMapping` | 定义类级别的基础路径 | `/api/v1/action` |
| `@GetMapping` | GET 请求映射 | - |
| `@PostMapping` | POST 请求映射 | - |
| `@PathVariable` | 提取 URL 路径中的变量 | `/{etype}/{eid}` |
| `@RequestParam` | 提取 URL 查询参数 | `?metrics=like` |
| `@RequestBody` | 提取请求体 JSON | body JSON → 对象 |
| `@AuthenticationPrincipal` | 获取当前登录用户 | 从 JWT 提取 |

### 4.3 两个 Controller 的对比

```
                    ActionController           CounterController
                    ─────────────────          ─────────────────
HTTP 方法:          POST（写操作）              GET（读操作）
路径:               /api/v1/action/*           /api/v1/counter/*
参数来源:           @RequestBody + JWT         @PathVariable + @RequestParam
返回:               操作结果 + 当前状态          计数数据
是否需要登录:       ✅ 必须                   ✅ 必须（可选项）
幂等性:             changed 字段标识            多次读取结果相同
```

### 4.4 从请求到返回的完整链路

```
┌─────────────────────────────────────────────────────────────────────┐
│                         用户请求                                      │
│    POST /api/v1/action/like  {"entityType":"knowpost","entityId":"1"}│
└─────────────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────────────┐
│  ActionController.like()                                             │
│    1. 从 JWT 提取用户ID: uid = 456                                   │
│    2. 调用 counterService.like("knowpost", "1", 456)                 │
│    3. 返回 {changed: true/false, liked: true/false}                 │
└─────────────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────────────┐
│  CounterServiceImpl.like()                                           │
│    1. 计算用户所在位图分片: chunk = 456 / 32768 = 0                   │
│    2. 执行 TOGGLE_LUA 脚本设置位图                                    │
│    3. 发布 CounterEvent 到 Kafka                                     │
│    4. 发布本地 Spring Event                                          │
│    5. 返回 changed（状态是否变化）                                   │
└─────────────────────────────────────────────────────────────────────┘
                              │
                              ▼
┌─────────────────────────────────────────────────────────────────────┐
│  Redis 存储结构                                                      │
│    bm:like:knowpost:1:0  ← 位图，记录用户是否点赞                     │
│    cnt:v1:knowpost:1     ← SDS，汇总计数（异步更新）                 │
└─────────────────────────────────────────────────────────────────────┘
```

---

## 五、常见问题速查

| 问题 | 答案 |
|------|------|
| Q: 如何知道用户是否已经点赞？ | 调用 `counterService.isLiked(etype, eid, uid)` |
| Q: 重复点击点赞会怎样？ | 返回 `changed=false`，后端保证幂等 |
| Q: 计数延迟是怎么回事？ | 写操作只更新位图，SDS 通过 Kafka 异步聚合，有1-2秒延迟 |
| Q: 如何获取单个指标？ | `GET /api/v1/counter/knowpost/1?metrics=like` |
| Q: 不传 metrics 会返回什么？ | 返回所有支持的指标（like, fav） |
