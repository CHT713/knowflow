package com.cht.counter.schema;

import java.util.Map;
import java.util.Set;

/**
 * 计数 Schema 映射及常量定义。
 * 阶段一采用 8 字节 Int64 固定偏移（SDS），后续可平滑替换为 5 字节实现。
 */
public final class CounterSchema {

    // 使用 v1 Schema：下标约定（可扩展）
    // 0: read（预留）
    // 1: like
    // 2: fav
    // 3: comment（预留）
    // 4: repost（预留）
    public static final String SCHEMA_ID = "v1";
    public static final int FIELD_SIZE = 4; // 改为 4 字节 Int32 存储
    public static final int SCHEMA_LEN = 5; // 预留 5 个指标位

    public static final int IDX_LIKE = 1;
    public static final int IDX_FAV = 2;

    public static final Map<String, Integer> NAME_TO_IDX = Map.of(
            "like", IDX_LIKE,
            "fav", IDX_FAV
    );
    // 它获取了 NAME_TO_IDX 中所有的键（Key）,keySet() 是 Java 中 Map 接口提供的一个方法，它的功能是：提取出 Map 中所有的“键”（Key），并将它们装进一个 Set 集合里返回。
    public static final Set<String> SUPPORTED_METRICS = NAME_TO_IDX.keySet(); // 对外可请求的指标集合

    private CounterSchema() {}
}