package com.fanr.imserver.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fanr.imserver.user.User;
import com.fanr.imserver.user.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * WebSocket 的业务处理器：连接建立、收到消息、连接关闭三个时机。
 *
 * 第 3 步只做「建立」和「关闭」，收消息留到第 4 步（协议信封与心跳）。
 */
@Component
public class ChatWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(ChatWebSocketHandler.class);

    private final ConnectionRegistry registry;
    private final UserRepository userRepository;
    private final ObjectMapper objectMapper;

    public ChatWebSocketHandler(ConnectionRegistry registry,
                                UserRepository userRepository,
                                ObjectMapper objectMapper) {
        this.registry = registry;
        this.userRepository = userRepository;
        this.objectMapper = objectMapper;
    }

    /**
     * 连接建立：登记在线、回 welcome。
     *
     * 注意顺序——先注册再算 online 列表，否则自己不会出现在 online 里，
     * 客户端会以为「只有别人在线，我不在线」。
     */
    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        Long userId = currentUserId(session);

        // 正常流程下 userId 不可能为空：握手拦截器不放行就到不了这里。
        // 但如果将来有人在别处直接调用 handler，这里兜一下，避免 NPE 把连接弄成半死状态。
        if (userId == null) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }

        registry.add(userId, session);

        // 用户名不在 token 里（token 只放 userId），所以要查一次库。
        // 这也是第 2 步那条设计的直接后果：token 不带可变的用户信息，用的时候现查。
        User user = userRepository.findById(userId).orElse(null);
        if (user == null) {
            // token 合法但用户在库里被删了。连接不该继续存在。
            registry.remove(userId, session);
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }

        Map<String, Object> welcome = new LinkedHashMap<>();
        welcome.put("type", "welcome");
        welcome.put("user", Map.of("id", user.getId(), "username", user.getUsername()));
        welcome.put("online", registry.onlineUserIds());
        welcome.put("server_time", System.currentTimeMillis());

        sendJson(session, welcome);

        log.info("连接建立 userId={} username={} 本次连接={} 该用户连接数={} 在线人数={}",
                userId, user.getUsername(), session.getId(),
                registry.connectionCount(userId), registry.onlineUserIds().size());
    }

    /**
     * 收到文本帧。
     *
     * 第 3 步故意什么都不做，只记一行日志——因为协议信封（type 字段怎么解析、
     * 未知 type 怎么处理、心跳怎么回）是第 4 步的内容。
     * 现在就把这里写满，第 4 步反而要先拆掉。
     */
    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        Long userId = currentUserId(session);
        log.debug("收到帧 userId={} 长度={} 内容={}", userId, message.getPayloadLength(), message.getPayload());
    }

    /**
     * 连接关闭：注销。
     *
     * 幂等很重要：客户端主动断开、网络超时、服务端踢人，三种情况都会走到这里；
     * ConnectionRegistry.remove 对「本来就不在」的连接是安全的（computeIfPresent 不会报错）。
     */
    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Long userId = currentUserId(session);
        if (userId == null) {
            return;
        }
        registry.remove(userId, session);
        log.info("连接关闭 userId={} 状态={} 剩余连接数={} 在线人数={}",
                userId, status, registry.connectionCount(userId), registry.onlineUserIds().size());
    }

    /**
     * 底层传输出错（比如客户端进程被杀、网络断开导致写失败）。
     * 出错之后 Spring 会接着调用 afterConnectionClosed，所以这里只记日志，不重复清理。
     */
    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.warn("传输异常 userId={} 原因={}", currentUserId(session), exception.toString());
    }

    private Long currentUserId(WebSocketSession session) {
        return (Long) session.getAttributes().get(TokenHandshakeInterceptor.ATTR_USER_ID);
    }

    /**
     * 发一条 JSON 文本帧。
     *
     * 为什么要 synchronized：WebSocketSession 不是线程安全的。
     * 现在只有握手时一个线程发送，看不出问题；到第 6 步，两个线程同时给同一条连接推消息时，
     * 并发写会直接抛 IllegalStateException("TEXT_PARTIAL_WRITING")。
     * 现在就把它封成一个方法，第 6 步直接复用。
     */
    void sendJson(WebSocketSession session, Object payload) throws Exception {
        String json = objectMapper.writeValueAsString(payload);
        synchronized (session) {
            if (session.isOpen()) {
                session.sendMessage(new TextMessage(json));
            }
        }
    }
}