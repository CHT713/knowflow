package com.cht.auth.api.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 刷新令牌请求。
 * <p>
 * 传入旧的刷新令牌，服务器验证后返回新的访问/刷新令牌对。

 * record 天生就是**不可变（Immutable）**的。一旦这个 TokenRefreshRequest 对象在接收到 HTTP 请求时被创建出来，里面的 refreshToken 值就永远不能被修改（没有 setter 方法）。

 * 代码中使用了 @NotBlank(message = "刷新令牌不能为空") 注解。

 * 它是 jakarta.validation（以前叫 javax.validation）提供的标准校验框架。

 * 作用： 当网关或 Controller 接收到前端发来的 JSON 数据并映射成这个对象时，框架会自动拦截并检查。如果前端传了一个空的字符串 ""、只有空格的字符串 "   " 或者根本没传（null），请求会直接在入口处被弹回，并提示“刷新令牌不能为空”。

 * 好处： 避免了脏数据进入后端核心业务逻辑，省去了你手写 if (refreshToken == null || refreshToken.trim().isEmpty()) 的麻烦。
 */
public record TokenRefreshRequest(@NotBlank(message = "刷新令牌不能为空") String refreshToken) {
}
