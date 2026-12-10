package com.fanr.imserver.web;

import com.fanr.imserver.auth.TokenAuthInterceptor;
import com.fanr.imserver.user.User;
import com.fanr.imserver.user.UserRepository;
import com.fanr.imserver.ws.ConnectionRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 可聊天对象列表：GET /api/users
 *
 * 契约见 docs/api.md 二（三）：不返回自己，带 online 标记。
 *
 * online 来自服务端内存里的连接表（ConnectionRegistry），是"此刻有没有活着的 WebSocket"，
 * 不是"最近活跃过"。所以服务端重启后所有人都会显示离线，直到他们重连——这是内存态的正常表现。
 */
@RestController
@RequestMapping("/api")
public class UserController {

    private final UserRepository userRepository;
    private final ConnectionRegistry connectionRegistry;

    public UserController(UserRepository userRepository, ConnectionRegistry connectionRegistry) {
        this.userRepository = userRepository;
        this.connectionRegistry = connectionRegistry;
    }

    @GetMapping("/users")
    public Map<String, Object> list(HttpServletRequest request) {
        // 拦截器已经校验过 token 并把 userId 放进 attribute，这里直接取，不用担心空
        long currentUserId = (long) request.getAttribute(TokenAuthInterceptor.ATTR_USER_ID);

        List<User> others = userRepository.findAllExcept(currentUserId);

        List<Map<String, Object>> users = others.stream().map(u -> {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("id", u.getId());
            item.put("username", u.getUsername());
            item.put("online", connectionRegistry.isOnline(u.getId()));
            return item;
        }).toList();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("users", users);
        return body;
    }
}