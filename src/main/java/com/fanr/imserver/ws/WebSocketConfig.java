package com.fanr.imserver.ws;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * 把 WebSocket 处理器挂到 /ws 上。
 *
 * 三行注册，但每一行都有讲究：
 *   1. addHandler：什么路径、由谁处理
 *   2. addInterceptors：握手前先验 token（就是 TokenHandshakeInterceptor）
 *   3. setAllowedOriginPatterns：允许哪些页面发起连接
 *
 * 关于第 3 点：浏览器发起 WebSocket 时不受同源策略的「读取」限制，但会带上 Origin 头，
 * 服务端可以选择拒绝。本地开发时页面可能是 file:// 打开、也可能在 5173 之类的端口，
 * 所以先放开成 * ——这只影响「哪些网页能连」，不校验 token 的话照样连不上。
 * 真上线要改成明确的域名，防止任意网站拿用户浏览器当跳板。
 *
 * 注意 @EnableWebSocket：没有它会报 "No suitable default RequestUpgradeStrategy found" 之类的错，
 * 因为 Spring 不知道该怎么把普通 HTTP 请求升级成 WebSocket。
 *
 * @EnableScheduling 是给 HeartbeatMonitor 用的：它靠 @Scheduled 每 15 秒扫一次死连接。
 * 没有这个注解，@Scheduled 方法不会被调用，而且不会报错——静默失效，最难查的那种。
 */
@Configuration
@EnableWebSocket
@EnableScheduling
public class WebSocketConfig implements WebSocketConfigurer {

    private final ChatWebSocketHandler chatWebSocketHandler;
    private final TokenHandshakeInterceptor tokenHandshakeInterceptor;

    public WebSocketConfig(ChatWebSocketHandler chatWebSocketHandler,
                           TokenHandshakeInterceptor tokenHandshakeInterceptor) {
        this.chatWebSocketHandler = chatWebSocketHandler;
        this.tokenHandshakeInterceptor = tokenHandshakeInterceptor;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(chatWebSocketHandler, "/ws")
                .addInterceptors(tokenHandshakeInterceptor)
                .setAllowedOriginPatterns("*");
    }
}