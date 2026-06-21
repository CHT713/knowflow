package com.cht.knowpost.service.impl;

import com.cht.knowpost.service.KnowPostFeedService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cht.knowpost.api.dto.FeedItemResponse;
import com.cht.knowpost.api.dto.FeedPageResponse;
import com.cht.knowpost.api.dto.FeedScene;
import com.cht.knowpost.mapper.KnowPostMapper;
import com.cht.knowpost.model.KnowPostFeedRow;
import com.cht.counter.service.CounterService;
import com.github.benmanes.caffeine.cache.Cache;
import com.cht.cache.hotkey.HotKeyDetector;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.concurrent.ConcurrentHashMap;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

@Service
public class KnowPostFeedServiceImpl implements KnowPostFeedService {

    private final KnowPostMapper mapper;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final CounterService counterService;
    private final Cache<String, FeedPageResponse> feedPublicCache;
    private final Cache<String, FeedPageResponse> feedMineCache;
    private final HotKeyDetector hotKey;
    private static final Logger log = LoggerFactory.getLogger(KnowPostFeedServiceImpl.class);
    private static final int LAYOUT_VER = 1;
    private final ConcurrentHashMap<String, Object> singleFlight = new ConcurrentHashMap<>();

    // 场景化 Feed 的容量约束。取窗/批量的上限与每页上限。
    private static final int SCENE_MAX_SIZE = 30;
    // 热门/推荐的"打分池"相对 size 的倍数 —— 越大打分越准但越费；4 倍给推荐流留出打散空间
    private static final int RECOMMEND_POOL_MULTIPLIER = 4;
    private static final int POPULAR_POOL_MULTIPLIER = 4;
    // 推荐打散：同作者相邻出现时的扣分（每多一次扣多少）
    private static final double RECOMMEND_AUTHOR_PENALTY = 0.7;

    /**
     * 构造函数：注入 Mapper、Redis、对象映射器、计数服务与本地缓存。
     * @param mapper 数据访问层
     * @param redis Redis 客户端
     * @param objectMapper JSON 序列化/反序列化器
     * @param counterService 点赞/收藏计数服务
     * @param feedPublicCache 首页公共 Feed 本地缓存
     * @param feedMineCache 我的发布 Feed 本地缓存
     * @param hotKey 热点 Key 检测器，用于动态延长 TTL
     */
    @Autowired
    public KnowPostFeedServiceImpl(
            KnowPostMapper mapper,
            StringRedisTemplate redis,
            ObjectMapper objectMapper,
            CounterService counterService,
            @Qualifier("feedPublicCache") Cache<String, FeedPageResponse> feedPublicCache,
            @Qualifier("feedMineCache") Cache<String, FeedPageResponse> feedMineCache,
            HotKeyDetector hotKey
    ) {
        this.mapper = mapper;
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.counterService = counterService;
        this.feedPublicCache = feedPublicCache;
        this.feedMineCache = feedMineCache;
        this.hotKey = hotKey;
    }

    /**
     * 生成公共 Feed 页面的缓存 Key（包含分页与布局版本）。
     * @param page 页码（1 起）
     * @param size 每页大小
     * @return Redis/Page 缓存的 Key
     */
    private String cacheKey(int page, int size) {
        return "feed:public:" + size + ":" + page + ":v" + LAYOUT_VER;
    }

    /**
     * 获取公开的首页 Feed（按发布时间倒序，不受置顶影响）。
     * 采用三级缓存：本地 Caffeine、Redis 页面缓存、Redis 片段缓存（ids/item/count）。
     * @param page 页码（≥1）
     * @param size 每页数量（1~50）
     * @param currentUserIdNullable 当前用户 ID（为空表示匿名）
     * @return 带分页信息的 Feed 列表（liked/faved 为用户维度）
     */
    public FeedPageResponse getPublicFeed(int page, int size, Long currentUserIdNullable) {
        int safeSize = Math.min(Math.max(size, 1), 50);
        int safePage = Math.max(page, 1);
        // 这个 localPageKey 是本地缓存的页面 Key（非 Redis）
        String localPageKey = cacheKey(safePage, safeSize);

        // 按小时分片的片段缓存键：降低跨小时内容更新导致的大面积失效风险
        // 将分页维度（size/page）与时间维度（hourSlot）组合，避免热门页在整站失效时同时回源
        long hourSlot = System.currentTimeMillis() / 3600000L;
        String idsKey = "feed:public:ids:" + safeSize + ":" + hourSlot + ":" + safePage;
        String hasMoreKey = "feed:public:ids:" + safeSize + ":" + hourSlot + ":" + safePage + ":hasMore";

        // L1: 先从本地缓存拿数据，高并发时抗 80% 流量
        FeedPageResponse local = feedPublicCache.getIfPresent(localPageKey);

        if (local != null && local.items() != null) {
            // 对返回列表中的每个条目进行热度统计
            for (FeedItemResponse item : local.items()) {
                recordItemHotKey(item.id());
            }

            log.info("feed.public source=local localPageKey={} page={} size={}", localPageKey, safePage, safeSize);
            List<FeedItemResponse> enrichedLocal = enrich(local.items(), currentUserIdNullable);

            return new FeedPageResponse(enrichedLocal, local.page(), local.size(), local.hasMore());
        }

        // L2: 二级缓存，Redis 片段缓存，组装
        FeedPageResponse fromCache = assembleFromCache(idsKey, hasMoreKey, safePage, safeSize, currentUserIdNullable);
        if (fromCache != null) {
            feedPublicCache.put(localPageKey, fromCache);
            // 对返回列表中的每个条目进行热度统计
            if (fromCache.items() != null) {
                for (FeedItemResponse item : fromCache.items()) {
                    recordItemHotKey(item.id());
                }
            }
            log.info("feed.public source=3tier localPageKey={} page={} size={}", localPageKey, safePage, safeSize);
            return fromCache;
        }

        // 当上述两级缓存都没有数据，说明需要回源查数据库
        // 为了防止高并发下（例如 1000 个请求同时访问同一页）
        // 所有请求同时打到数据库（造成 缓存击穿 ），这里使用了锁
        // 单航班机制：以 idsKey 作为“航班号”
        // 并发下同一页只允许一个请求回源数据库，其余在锁内优先重查缓存，避免击穿惊群
        Object lock = singleFlight.computeIfAbsent(idsKey, k -> new Object());
        synchronized (lock) {
            // 重查 L2 缓存，避免重复回源
            FeedPageResponse again = assembleFromCache(idsKey, hasMoreKey, safePage, safeSize, currentUserIdNullable);
            if (again != null) {
                feedPublicCache.put(localPageKey, again);
                // 对返回列表中的每个条目进行热度统计
                if (again.items() != null) {
                    for (FeedItemResponse item : again.items()) {
                        recordItemHotKey(item.id());
                    }
                }
                log.info("feed.public source=3tier(after-flight) localPageKey={} page={} size={}", localPageKey, safePage, safeSize);
                singleFlight.remove(idsKey);
                return again;
            }

            // 数据库回源：读取 size+1 以判断是否有下一页，后裁剪为当前页
            int offset = (safePage - 1) * safeSize;
            List<KnowPostFeedRow> rows = mapper.listFeedPublic(safeSize + 1, offset);
            boolean hasMore = rows.size() > safeSize;
            if (hasMore) {
                rows = rows.subList(0, safeSize);
            }

            // 构建基础列表（计数已填充），liked/faved 置为 null 以免污染用户维度缓存
            List<FeedItemResponse> items = mapRowsToItems(rows, null, false);

            FeedPageResponse respForCache = new FeedPageResponse(items, safePage, safeSize, hasMore);
            // 片段缓存（ids/item/count）TTL 更长并加入随机抖动，降低同一时刻大量过期
            int baseTtl = 60;
            int jitter = ThreadLocalRandom.current().nextInt(30);
            Duration frTtl = Duration.ofSeconds(baseTtl + jitter);

            // 写入片段缓存与本地缓存
            writeCaches(localPageKey, idsKey, hasMoreKey, safeSize, rows, items, hasMore, frTtl);
            feedPublicCache.put(localPageKey, respForCache);

            // 返回时覆盖用户维度状态，不写回缓存
            List<FeedItemResponse> enriched = enrich(items, currentUserIdNullable);
            log.info("feed.public source=db localPageKey={} page={} size={} hasMore={}", localPageKey, safePage, safeSize, hasMore);
            // 释放单航班锁，允许后续请求正常进入
            singleFlight.remove(idsKey);

            return new FeedPageResponse(enriched, safePage, safeSize, hasMore);
        }
    }

    /**
     * 记录单个内容条目的热度，并尝试延长其相关片段缓存的 TTL。
     * @param itemId 内容 ID
     */
    private void recordItemHotKey(String itemId) {
        // 使用内容 ID 作为热点统计 Key，而不是页面 Key
        String hotKeyId = "knowpost:" + itemId;
        hotKey.record(hotKeyId);

        int baseTtl = 60;
        int target = hotKey.ttlForPublic(baseTtl, hotKeyId);

        // 延长该内容的详情片段缓存
        String itemKey = "feed:item:" + itemId;
        Long itemTtl = redis.getExpire(itemKey);
        if (itemTtl < target) {
            redis.expire(itemKey, Duration.ofSeconds(target));
        }
    }

    /**
     * 叠加用户维度状态，将 liked/faved 根据用户计算覆盖到列表上。
     * 不改写底层缓存，避免不同用户状态互相污染。
     * @param base 基础列表（含计数）
     * @param uid 用户 ID（可空）
     * @return 叠加 liked/faved 的列表
     */
    private List<FeedItemResponse> enrich(List<FeedItemResponse> base, Long uid) {
        List<FeedItemResponse> out = new ArrayList<>(base.size());

        for (FeedItemResponse it : base) {
            boolean liked = uid != null && counterService.isLiked("knowpost", it.id(), uid);
            boolean faved = uid != null && counterService.isFaved("knowpost", it.id(), uid);
            out.add(new FeedItemResponse(
                    it.id(),
                    it.title(),
                    it.description(),
                    it.coverImage(),
                    it.tags(),
                    it.authorAvatar(),
                    it.authorNickname(),
                    it.tagJson(),
                    it.likeCount(),
                    it.favoriteCount(),
                    liked,
                    faved,
                    it.isTop(),
                    it.visible(),
                    it.publishTime()
            ));
        }
        return out;
    }

    /**
     * 从 Redis 片段缓存组装页面：
     * - idsKey：列表 ID 顺序
     * - itemKey：每个条目基础信息
     * - countKey：点赞/收藏计数
     * 若缺片段则回源修补并写回软缓存。
     * @param idsKey Redis 列表 Key
     * @param hasMoreKey Redis 软缓存 hasMore Key
     * @param page 页码
     * @param size 每页大小
     * @param uid 当前用户 ID（用于 liked/faved）
     * @return 组装完成的页面；不存在时返回 null
     */
    private FeedPageResponse assembleFromCache(String idsKey, String hasMoreKey, int page, int size, Long uid) {
        // 需要展示知文的 ID 列表
        List<String> idList = redis.opsForList().range(idsKey, 0, size - 1);
        String hasMoreStr = redis.opsForValue().get(hasMoreKey);
        if (idList == null || idList.isEmpty()) {
            return null;
        }

        // 构造内容元数据（标题，内容等）的 Redis Key
        List<String> itemKeys = new ArrayList<>(idList.size());
        for (String id : idList) {
            itemKeys.add("feed:item:" + id);
        }
        // 批量获取知文 元数据
        List<String> itemJsons = redis.opsForValue().multiGet(itemKeys);

        List<FeedItemResponse> items = new ArrayList<>(idList.size());

        for (int i = 0; i < idList.size(); i++) {
            String itemJson = (itemJsons != null && i < itemJsons.size()) ? itemJsons.get(i) : null;
            if (itemJson == null) {
                // 缺失元数据片段，触发回源
                return null;
            }

            try {
                items.add(objectMapper.readValue(itemJson, FeedItemResponse.class));
            } catch (Exception e) {
                return null;
            }
        }

        List<FeedItemResponse> enriched = new ArrayList<>(idList.size());
        for (int i = 0; i < idList.size(); i++) {
            FeedItemResponse base = items.get(i);
            if (base == null) {
                continue;
            }

            Map<String, Long> counts = counterService.getCounts("knowpost", String.valueOf(base.id()), List.of("like", "fav"));
            Long likeCount = counts.getOrDefault("like", 0L);
            Long favoriteCount = counts.getOrDefault("fav", 0L);

            // 用户维度状态实时计算，不落入片段缓存以避免用户数据污染
            boolean liked = uid != null && counterService.isLiked("knowpost", base.id(), uid);
            boolean faved = uid != null && counterService.isFaved("knowpost", base.id(), uid);

            enriched.add(new FeedItemResponse(
                    base.id(),
                    base.title(),
                    base.description(),
                    base.coverImage(),
                    base.tags(),
                    base.authorAvatar(),
                    base.authorNickname(),
                    base.tagJson(),
                    likeCount,
                    favoriteCount,
                    liked,
                    faved,
                    base.isTop(),
                    base.visible(),
                    base.publishTime())
            );
        }
        // hasMore 优先使用软缓存值；若缺失，则以“满页”作为兜底判断
        boolean hasMore = hasMoreStr != null ? "1".equals(hasMoreStr) : (idList.size() == size);

        return new FeedPageResponse(enriched, page, size, hasMore);
    }

    /**
     * 写入片段缓存与软缓存：
     * - idsKey：ID 列表（中 TTL）
     * - item：条目片段（中 TTL）
     * - hasMore：软缓存，满页时缓存 true 10~20s，否则 10s
     * 注意：不再写入 Redis 整页缓存 (pageKey)，避免双重存储。
     * @param pageKey 页面缓存 Key (用于反向索引引用)
     * @param idsKey ID 列表 Key
     * @param hasMoreKey 软缓存 Key
     * @param size 每页大小
     * @param rows 原始行数据
     * @param items 条目列表（计数已填充，liked/faved 为空）
     * @param hasMore 是否还有更多
     * @param frTtl 片段缓存 TTL
     */
    private void writeCaches(String pageKey, String idsKey, String hasMoreKey, int size, List<KnowPostFeedRow> rows, List<FeedItemResponse> items, boolean hasMore, Duration frTtl) {
        List<String> idVals = new ArrayList<>();

        for (KnowPostFeedRow r : rows) {
            idVals.add(String.valueOf(r.getId()));
        }

        if (!idVals.isEmpty()) {
            redis.opsForList().leftPushAll(idsKey, idVals);
            redis.expire(idsKey, frTtl);
            // 软缓存 hasMore：仅在满页时缓存 true，TTL 很短
            if (idVals.size() == size && hasMore) {
                redis.opsForValue().set(hasMoreKey, "1", Duration.ofSeconds(10 + ThreadLocalRandom.current().nextInt(11)));
            } else {
                redis.opsForValue().set(hasMoreKey, hasMore ? "1" : "0", Duration.ofSeconds(10));
            }
        }

        // 页面键集合索引，用于按页面维度批量失效与清理（即使没有 Redis 整页缓存，依然保留反向索引用于本地缓存通知或其他用途）
        redis.opsForSet().add("feed:public:pages", pageKey);

        for (FeedItemResponse it : items) {
            // 反向索引：按小时为每个内容建立“页面引用关系”，支持内容更新时快速定位受影响页面
            long hourSlot = System.currentTimeMillis() / 3600000L;
            String idxKey = "feed:public:index:" + it.id() + ":" + hourSlot;
            redis.opsForSet().add(idxKey, pageKey);
            redis.expire(idxKey, frTtl);

            try {
                String itemKey = "feed:item:" + it.id();
                String itemJson = objectMapper.writeValueAsString(it);
                redis.opsForValue().set(itemKey, itemJson, frTtl);
            } catch (Exception ignored) {}
        }
    }

    /**
     * 生成“我的发布”列表的缓存 Key（用户维度）。
     * @param userId 用户 ID
     * @param page 页码
     * @param size 每页大小
     * @return Redis 页面缓存 Key
     */
    private String myCacheKey(long userId, int page, int size) {
        return "feed:mine:" + userId + ":" + size + ":" + page;
    }

    /**
     * 获取当前用户自己发布的知文列表（按发布时间倒序）。
     * 缓存策略：本地 Caffeine + Redis 页面缓存（TTL 更短）。
     * 返回的每条目包含 isTop 字段以表示是否置顶。
     * @param userId 当前用户 ID
     * @param page 页码（≥1）
     * @param size 每页数量（1~50）
     * @return 带分页信息的个人发布列表
     */
    public FeedPageResponse getMyPublished(long userId, int page, int size) {
        int safeSize = Math.min(Math.max(size, 1), 50);
        int safePage = Math.max(page, 1);
        String key = myCacheKey(userId, safePage, safeSize);

        FeedPageResponse local = feedMineCache.getIfPresent(key);
        if (local != null) {
            hotKey.record(key);
            maybeExtendTtlMine(key);
            log.info("feed.mine source=local key={} page={} size={} user={}", key, safePage, safeSize, userId);
            return local;
        }

        String cached = redis.opsForValue().get(key);
        if (cached != null) {
            try {
                FeedPageResponse cachedResp = objectMapper.readValue(cached, FeedPageResponse.class);
                boolean hasCounts = cachedResp.items() != null && cachedResp.items().stream()
                        .allMatch(it -> it.likeCount() != null && it.favoriteCount() != null);
                if (hasCounts) {
                    // 覆盖 liked/faved，确保老缓存也能返回用户维度状态
                    feedMineCache.put(key, cachedResp);
                    hotKey.record(key);
                    maybeExtendTtlMine(key);
                    log.info("feed.mine source=page key={} page={} size={} user={}", key, safePage, safeSize, userId);
                List<FeedItemResponse> enriched = enrich(cachedResp.items(), userId);
                return new FeedPageResponse(enriched, cachedResp.page(), cachedResp.size(), cachedResp.hasMore());
            }
            } catch (Exception ignored) {}
        }

        int offset = (safePage - 1) * safeSize;
        List<KnowPostFeedRow> rows = mapper.listMyPublished(userId, safeSize + 1, offset);
        boolean hasMore = rows.size() > safeSize;
        if (hasMore) rows = rows.subList(0, safeSize);

        List<FeedItemResponse> items = mapRowsToItems(rows, userId, true);

        FeedPageResponse resp = new FeedPageResponse(items, safePage, safeSize, hasMore);
        try {
            String json = objectMapper.writeValueAsString(resp);
            int baseTtl = 30; // 用户维度列表缓存更短
            int jitter = ThreadLocalRandom.current().nextInt(20);
            redis.opsForValue().set(key, json, Duration.ofSeconds(baseTtl + jitter));
            feedMineCache.put(key, resp);
            hotKey.record(key);
        } catch (Exception ignored) {}
        log.info("feed.mine source=db key={} page={} size={} user={} hasMore={}", key, safePage, safeSize, userId, hasMore);
        return resp;
    }

    /**
     * 解析 JSON 数组字符串为 List<String>。
     * @param json JSON 数组字符串
     * @return 字符串列表；解析失败或空字符串返回空列表
     */
    private List<String> parseStringArray(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {
            });
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    /**
     * 将数据库行映射为响应条目。
     * 计数通过计数服务填充；liked/faved 按需计算；isTop 仅在个人列表返回。
     * @param rows 查询结果行
     * @param userIdNullable 当前用户 ID（可空）
     * @param includeIsTop 是否在响应中包含 isTop
     * @return 条目列表
     */
    private List<FeedItemResponse> mapRowsToItems(List<KnowPostFeedRow> rows, Long userIdNullable, boolean includeIsTop) {
        List<FeedItemResponse> items = new ArrayList<>(rows.size());

        for (KnowPostFeedRow r : rows) {
            List<String> tags = parseStringArray(r.getTags());
            List<String> imgs = parseStringArray(r.getImgUrls());
            String cover = imgs.isEmpty() ? null : imgs.getFirst();

            Map<String, Long> counts = counterService.getCounts("knowpost", String.valueOf(r.getId()), List.of("like", "fav"));
            Long likeCount = counts.getOrDefault("like", 0L);
            Long favoriteCount = counts.getOrDefault("fav", 0L);

            Boolean liked = userIdNullable != null && counterService.isLiked("knowpost", String.valueOf(r.getId()), userIdNullable);
            Boolean faved = userIdNullable != null && counterService.isFaved("knowpost", String.valueOf(r.getId()), userIdNullable);
            Boolean isTop = includeIsTop ? r.getIsTop() : null;

            items.add(new FeedItemResponse(
                    String.valueOf(r.getId()),
                    r.getTitle(),
                    r.getDescription(),
                    cover,
                    tags,
                    r.getAuthorAvatar(),
                    r.getAuthorNickname(),
                    r.getAuthorTagJson(),
                    likeCount,
                    favoriteCount,
                    liked,
                    faved,
                    isTop,
                    r.getVisible(),
                    r.getPublishTime()
            ));
        }
        return items;
    }

    /**
     * 将数据库行映射为响应条目，并按"一批 ID"批量获取点赞/收藏计数。
     * 走 Redis pipeline 一次性取所有 like/fav，避免 N 次回环。
     * @param rows 查询结果行
     * @param userIdNullable 当前用户 ID（可空）
     * @return 条目列表（计数已批量填充）
     */
    private List<FeedItemResponse> mapRowsToItemsWithBatchCounts(List<KnowPostFeedRow> rows, Long userIdNullable) {
        if (rows == null || rows.isEmpty()) {
            return Collections.emptyList();
        }

        List<String> ids = new ArrayList<>(rows.size());
        for (KnowPostFeedRow r : rows) {
            ids.add(String.valueOf(r.getId()));
        }
        Map<String, Map<String, Long>> allCounts = counterService.getCountsBatch(
                "knowpost", ids, List.of("like", "fav"));

        List<FeedItemResponse> items = new ArrayList<>(rows.size());
        for (KnowPostFeedRow r : rows) {
            List<String> tags = parseStringArray(r.getTags());
            List<String> imgs = parseStringArray(r.getImgUrls());
            String cover = imgs.isEmpty() ? null : imgs.getFirst();

            Map<String, Long> counts = allCounts.getOrDefault(String.valueOf(r.getId()), Map.of());
            Long likeCount = counts.getOrDefault("like", 0L);
            Long favoriteCount = counts.getOrDefault("fav", 0L);

            Boolean liked = userIdNullable != null && counterService.isLiked("knowpost", String.valueOf(r.getId()), userIdNullable);
            Boolean faved = userIdNullable != null && counterService.isFaved("knowpost", String.valueOf(r.getId()), userIdNullable);

            items.add(new FeedItemResponse(
                    String.valueOf(r.getId()),
                    r.getTitle(),
                    r.getDescription(),
                    cover,
                    tags,
                    r.getAuthorAvatar(),
                    r.getAuthorNickname(),
                    r.getAuthorTagJson(),
                    likeCount,
                    favoriteCount,
                    liked,
                    faved,
                    r.getIsTop(),
                    r.getVisible(),
                    r.getPublishTime()
            ));
        }
        return items;
    }

    /**
     * 根据热点级别动态延长“我的发布”页面缓存 TTL。
     * @param key 页面缓存 Key
     */
    private void maybeExtendTtlMine (String key) {
        int baseTtl = 30;
        int target = hotKey.ttlForMine(baseTtl, key);
        Long currentTtl = redis.getExpire(key);
        if (currentTtl < target) {
            redis.expire(key, Duration.ofSeconds(target));
        }
    }

    // ===================== 场景化 Feed（recommend / latest / popular / following） =====================

    @Override
    public FeedPageResponse getFeed(FeedScene scene, int page, int size, Long currentUserIdNullable) {
        if (scene == null) {
            throw new IllegalArgumentException("scene is required");
        }
        int safeSize = Math.min(Math.max(size, 1), SCENE_MAX_SIZE);
        int safePage = Math.max(page, 1);

        return switch (scene) {
            case LATEST -> getLatestFeed(safePage, safeSize, currentUserIdNullable);
            case POPULAR -> getPopularFeed(safePage, safeSize, currentUserIdNullable);
            case FOLLOWING -> {
                if (currentUserIdNullable == null) {
                    throw new org.springframework.web.server.ResponseStatusException(
                            org.springframework.http.HttpStatus.UNAUTHORIZED, "login required for following feed");
                }
                yield getFollowingFeed(currentUserIdNullable, safePage, safeSize);
            }
            case RECOMMEND -> getRecommendFeed(safePage, safeSize, currentUserIdNullable);
        };
    }

    /**
     * 最新发布：严格按 publishTime DESC。
     * 第 1 页直接走 listFeedLatest(safeSize+1)；后续页带 offset。
     */
    private FeedPageResponse getLatestFeed(int page, int size, Long currentUserId) {
        int offset = (page - 1) * size;
        List<KnowPostFeedRow> rows = mapper.listFeedLatest(size + 1, offset);
        boolean hasMore = rows.size() > size;
        if (hasMore) rows = rows.subList(0, size);

        List<FeedItemResponse> items = mapRowsToItemsWithBatchCounts(rows, currentUserId);
        log.info("feed.scene=LATEST page={} size={} hasMore={} user={}", page, size, hasMore, currentUserId);
        return new FeedPageResponse(items, page, size, hasMore);
    }

    /**
     * 最受欢迎：取 size * POPULAR_POOL_MULTIPLIER 的池子，按 hotScore = like + fav*2 排序后切页。
     * 池子用 (page-1)*size 开始，保证越后翻页有越新内容参与排序。
     */
    private FeedPageResponse getPopularFeed(int page, int size, Long currentUserId) {
        int poolSize = Math.min(size * POPULAR_POOL_MULTIPLIER, SCENE_MAX_SIZE * POPULAR_POOL_MULTIPLIER);
        int offset = (page - 1) * size;
        List<KnowPostFeedRow> rows = mapper.listFeedPopular(poolSize, offset);
        if (rows.isEmpty()) {
            return new FeedPageResponse(Collections.emptyList(), page, size, false);
        }

        // 批量拉 like / fav 计数
        List<String> ids = new ArrayList<>(rows.size());
        for (KnowPostFeedRow r : rows) ids.add(String.valueOf(r.getId()));
        Map<String, Map<String, Long>> allCounts = counterService.getCountsBatch(
                "knowpost", ids, List.of("like", "fav"));

        // 算 hotScore 并排序：hotScore DESC, publishTime DESC, id DESC
        List<RowWithScore> scored = new ArrayList<>(rows.size());
        for (KnowPostFeedRow r : rows) {
            Map<String, Long> counts = allCounts.getOrDefault(String.valueOf(r.getId()), Map.of());
            long hot = counts.getOrDefault("like", 0L) + counts.getOrDefault("fav", 0L) * 2L;
            scored.add(new RowWithScore(r, hot));
        }
        scored.sort((a, b) -> compareScoreDesc(a, b));

        // 切页：保留 size 条；多取 1 条判断 hasMore
        int end = Math.min(size + 1, scored.size());
        List<RowWithScore> pageRows = scored.subList(0, end);
        boolean hasMore = pageRows.size() > size;
        if (hasMore) pageRows = pageRows.subList(0, size);

        List<KnowPostFeedRow> paged = new ArrayList<>(pageRows.size());
        for (RowWithScore s : pageRows) paged.add(s.row);

        List<FeedItemResponse> items = mapRowsToItemsWithBatchCounts(paged, currentUserId);
        log.info("feed.scene=POPULAR page={} size={} pool={} hasMore={} user={}", page, size, rows.size(), hasMore, currentUserId);
        return new FeedPageResponse(items, page, size, hasMore);
    }

    /**
     * 关注动态：直接走 listFeedFollowing SQL；空集合正常返回空 page。
     */
    private FeedPageResponse getFollowingFeed(long userId, int page, int size) {
        int offset = (page - 1) * size;
        List<KnowPostFeedRow> rows = mapper.listFeedFollowing(userId, size + 1, offset);
        boolean hasMore = rows.size() > size;
        if (hasMore) rows = rows.subList(0, size);

        List<FeedItemResponse> items = mapRowsToItemsWithBatchCounts(rows, userId);
        log.info("feed.scene=FOLLOWING page={} size={} hasMore={} user={}", page, size, hasMore, userId);
        return new FeedPageResponse(items, page, size, hasMore);
    }

    /**
     * 为你推荐：拉 size*4 的池子，Java 端综合打分。
     * 打分公式（v1 轻量可解释）：
     *   recommendScore = isTopBoost
     *                   + recencyScore
     *                   + log(1 + like) * 2
     *                   + log(1 + fav) * 3
     *                   + tagMatchBoost（占位，等用户偏好落地）
     * 同作者连续出现扣分（RECOMMEND_AUTHOR_PENALTY/相邻一次）。
     */
    private FeedPageResponse getRecommendFeed(int page, int size, Long currentUserId) {
        int poolSize = Math.min(size * RECOMMEND_POOL_MULTIPLIER, SCENE_MAX_SIZE * RECOMMEND_POOL_MULTIPLIER);
        int offset = (page - 1) * size;
        List<KnowPostFeedRow> rows = mapper.listFeedRecommendPool(poolSize, offset);
        if (rows.isEmpty()) {
            return new FeedPageResponse(Collections.emptyList(), page, size, false);
        }

        // 批量拉 like / fav 计数
        List<String> ids = new ArrayList<>(rows.size());
        for (KnowPostFeedRow r : rows) ids.add(String.valueOf(r.getId()));
        Map<String, Map<String, Long>> allCounts = counterService.getCountsBatch(
                "knowpost", ids, List.of("like", "fav"));

        Instant now = Instant.now();
        Set<String> userTagSet = Collections.emptySet(); // 预留：用户偏好标签
        Map<String, List<String>> tagCache = new HashMap<>();

        // 第一遍：算原始得分（不打散）
        List<RowWithScore> scored = new ArrayList<>(rows.size());
        for (KnowPostFeedRow r : rows) {
            Map<String, Long> counts = allCounts.getOrDefault(String.valueOf(r.getId()), Map.of());
            long like = counts.getOrDefault("like", 0L);
            long fav = counts.getOrDefault("fav", 0L);
            double s = computeRecommendScore(r, like, fav, now, userTagSet, tagCache);
            scored.add(new RowWithScore(r, s));
        }

        // 排序
        scored.sort((a, b) -> compareScoreDesc(a, b));

        // 同作者打散：相邻重复出现按 RECOMMEND_AUTHOR_PENALTY 累计扣分
        Map<Long, Integer> authorRun = new HashMap<>();
        for (int i = 0; i < scored.size(); i++) {
            RowWithScore cur = scored.get(i);
            Long aid = cur.row.getCreatorId();
            if (aid == null) continue;
            int run = authorRun.getOrDefault(aid, 0) + 1;
            if (i > 0 && scored.get(i - 1).row.getCreatorId() != null
                    && scored.get(i - 1).row.getCreatorId().equals(aid)) {
                cur.hotScore -= RECOMMEND_AUTHOR_PENALTY * (run - 1);
            }
            authorRun.put(aid, 1);
        }
        // 打散后再稳定排序
        scored.sort((a, b) -> compareScoreDesc(a, b));

        // 切页
        int end = Math.min(size + 1, scored.size());
        List<RowWithScore> pageRows = scored.subList(0, end);
        boolean hasMore = pageRows.size() > size;
        if (hasMore) pageRows = pageRows.subList(0, size);

        List<KnowPostFeedRow> paged = new ArrayList<>(pageRows.size());
        for (RowWithScore s : pageRows) paged.add(s.row);

        List<FeedItemResponse> items = mapRowsToItemsWithBatchCounts(paged, currentUserId);
        log.info("feed.scene=RECOMMEND page={} size={} pool={} hasMore={} user={}", page, size, rows.size(), hasMore, currentUserId);
        return new FeedPageResponse(items, page, size, hasMore);
    }

    /**
     * 推荐打分（v1 轻量）：
     *   recommendScore = isTopBoost (10 if is_top)
     *                   + recencyScore = max(0, 7 - daysSincePublish * 0.3)
     *                   + log(1 + like) * 2
     *                   + log(1 + fav) * 3
     *                   + tagMatchBoost (0 留口)
     */
    private double computeRecommendScore(KnowPostFeedRow r, long like, long fav, Instant now,
                                          Set<String> userTagSet, Map<String, List<String>> tagCache) {
        double score = 0d;
        if (Boolean.TRUE.equals(r.getIsTop())) {
            score += 10d;
        }
        Instant published = r.getPublishTime();
        if (published != null) {
            long ageSec = Math.max(0, now.getEpochSecond() - published.getEpochSecond());
            double days = ageSec / 86400.0;
            score += Math.max(0d, 7d - days * 0.3d);
        }
        score += Math.log1p(Math.max(0, like)) * 2d;
        score += Math.log1p(Math.max(0, fav)) * 3d;

        if (!userTagSet.isEmpty()) {
            String tagsJson = r.getTags();
            List<String> tags = tagCache.computeIfAbsent(tagsJson, this::parseStringArray);
            for (String t : tags) {
                if (userTagSet.contains(t)) {
                    score += 1.5d;
                    break;
                }
            }
        }
        return score;
    }

    /**
     * 内部包装：行 + 热度分（double：popular 用整数 long 转 double 也不失精度，recommend 走加权打分需要小数）。
     */
    private static final class RowWithScore {
        final KnowPostFeedRow row;
        double hotScore;
        RowWithScore(KnowPostFeedRow row, double hotScore) {
            this.row = row;
            this.hotScore = hotScore;
        }
    }

    /**
     * 行按分数降序比较；同分按发布时间降序、再按 id 降序。
     */
    private static int compareScoreDesc(RowWithScore a, RowWithScore b) {
        int c = Double.compare(b.hotScore, a.hotScore);
        if (c != 0) return c;
        int t = b.row.getPublishTime().compareTo(a.row.getPublishTime());
        if (t != 0) return t;
        return Long.compare(b.row.getId(), a.row.getId());
    }
}
