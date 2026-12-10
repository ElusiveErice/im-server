package com.fanr.imserver.web;

import com.fanr.imserver.auth.TokenAuthInterceptor;
import com.fanr.imserver.user.User;
import com.fanr.imserver.user.UserRepository;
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
 * online 现在固定 false —— 因为在线状态来自服务端内存里的 WebSocket 连接表，
 * 那是第 6 步（实时投递）才有的东西。这里先把结构定下来，
 * 第 6 步只改一行：把 false 换成 hub.isOnline(userId)。
 * 接口契约不变，前端不用跟着改。
 */
@RestController
@RequestMapping("/api")
public class UserController {

    private final UserRepository userRepository;

    public UserController(UserRepository userRepository) {
        this.userRepository = userRepository;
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
            item.put("online", false); // TODO 第 6 步接上连接表
            return item;
        }).toList();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("users", users);
        return body;
    }
}