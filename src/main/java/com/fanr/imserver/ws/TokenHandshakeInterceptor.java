package com.fanr.imserver.ws;

import com.fanr.imserver.auth.TokenService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

/**
 * WebSocket 握手阶段的 token 校验。
 *
 * 和 HTTP 那边的 TokenAuthInterceptor 是同一件事的两种形态，区别只在从哪拿 token：
 *   HTTP：Authorization 请求头
 *   WebSocket：URL 查询参数 ?token=xxx（浏览器不允许给 WebSocket 设置自定义请求头）
 *
 * 这里发生在握手阶段，也就是 HTTP 的 Upgrade 请求刚到、连接还没升级成 WebSocket 之前。
 * 校验不通过就直接返回 401，浏览器那边表现为 "WebSocket connection failed"，
 * 连接根本建立不起来——这比连上之后再发一条 error 更早、更省资源。
 *
 * 为什么不用 filter / 拦截器统一处理：
 * 那是 Spring MVC 的机制，只作用于进入 DispatcherServlet 的 HTTP 请求。
 * /ws 走的是 WebSocket 的 HandlerMapping，两套体系，所以校验要在这里再做一次。
 * 好处是 TokenService.verify() 只有一份，两处共用，规则不会漂移。
 */
@Component
public class TokenHandshakeInterceptor implements HandshakeInterceptor {

    /** 握手通过后，userId 存在这个键下，Handler 里再取出来。和 HTTP 那边 ATTR_USER_ID 同一个思路 */
    public static final String ATTR_USER_ID = "im.userId";

    private final TokenService tokenService;

    public TokenHandshakeInterceptor(TokenService tokenService) {
        this.tokenService = tokenService;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request,
                                   ServerHttpResponse response,
                                   WebSocketHandler wsHandler,
                                   Map<String, Object> attributes) throws Exception {

        String token = extractToken(request);
        Optional<Long> userId = tokenService.verify(token);

        if (userId.isEmpty()) {
            // 拒绝握手。这里写 body 只为方便用 curl 排查：
            // 浏览器发起 WebSocket 时看不到响应体，只会看到 401 和一句控制台报错。
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            response.getBody().write(
                    "{\"error\":\"UNAUTHORIZED\",\"message\":\"请先登录\"}".getBytes(StandardCharsets.UTF_8));
            response.getBody().flush();
            return false;
        }

        // 整条连接的生命周期里，这个 Map 一直跟着 session（session.getAttributes() 能读到）。
        // 第 6 步推送消息时，就是靠它知道「这条连接属于谁」。
        attributes.put(ATTR_USER_ID, userId.get());
        return true;
    }

    /**
     * 从 ws://host/ws?token=xxx 里取出 token。
     *
     * getParameter 能直接解析查询串，比自己 split 字符串可靠
     * （会处理 URL 编码、多个参数、参数顺序）。
     * token 里只出现字母数字和 - _ . 三种符号，理论上不需要编码，
     * 但客户端如果用 encodeURIComponent 包了一层，getParameter 也能正确还原。
     */
    private String extractToken(ServerHttpRequest request) {
        if (request instanceof ServletServerHttpRequest servletRequest) {
            return servletRequest.getServletRequest().getParameter("token");
        }
        return null;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request,
                               ServerHttpResponse response,
                               WebSocketHandler wsHandler,
                               Exception exception) {
        // 握手成功后不做任何事。留着这个方法是接口要求，空实现是正常的。
    }
}