package com.fanr.imserver.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * HTTP 接口的登录校验拦截器。
 *
 * 工作方式：任何匹配到拦截器路径的请求，先经过这里。
 *   有合法 token  -> 把 userId 塞进 request attribute，放行，Controller 里直接取；
 *   没有/无效     -> 直接写 401 JSON，不再进 Controller。
 *
 * 为什么用拦截器而不是 Filter：
 * 拦截器能拿到 HandlerMethod（知道要调哪个 Controller），
 * Filter 更底层、更早执行，一般用来做日志、编码这类跟业务无关的事。
 * 我们这里是“某几个接口需要登录”，用拦截器语义更贴。
 *
 * 为什么 token 不放 Cookie：前端是网页，跨端调试方便，走 header 更直观，
 * 而且后面 WebSocket 只能走查询参数，两边都用同一种显式传递方式，概念更少。
 */
@Component
public class TokenAuthInterceptor implements HandlerInterceptor {

    /** request attribute 的键，Controller 用同一个常量取 */
    public static final String ATTR_USER_ID = "im.userId";

    private final TokenService tokenService;

    public TokenAuthInterceptor(TokenService tokenService) {
        this.tokenService = tokenService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {

        String header = request.getHeader("Authorization");
        String token = null;
        // 约定格式：Authorization: Bearer <token>
        if (header != null && header.startsWith("Bearer ")) {
            token = header.substring("Bearer ".length()).trim();
        }

        Optional<Long> userId = tokenService.verify(token);
        if (userId.isEmpty()) {
            // 认证失败：这里必须自己把响应写完整，return false 之后 Spring 不会替你渲染
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write("{\"error\":\"UNAUTHORIZED\",\"message\":\"请先登录\"}");
            return false;
        }

        request.setAttribute(ATTR_USER_ID, userId.get());
        return true;
    }
}