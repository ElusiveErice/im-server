package com.fanr.imserver.ws;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fanr.imserver.message.ConversationId;
import com.fanr.imserver.message.Message;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 往外发帧的唯一出口。
 *
 * 为什么要把发帧这件事单独拎出来，而不是继续写在 handler 里：
 *
 * 第 4 步只有"收到什么、回什么"，一个连接一个线程，sendJson 直接在 handler 里就够了。
 * 到第 6 步就不一样了：alice 发一条消息，服务端要主动推到 bob 的每一条连接上，
 * 这个动作由 "alice 那个线程" 执行，但它写的是 "bob 的 socket" ——
 * 跨线程、跨连接。发帧从此不再只服务于"当前连接"，所以需要一个不依赖具体 handler 的地方。
 *
 * 三个关键点：
 *
 * 1. WebSocketSession 不是线程安全的。两个线程同时给它写会抛
 *    IllegalStateException("TEXT_PARTIAL_WRITING")，所以写之前必须 synchronized(session)。
 *    这个锁只保证"一帧不被写坏"，不保证"两帧的先后顺序"——顺序靠 seq 在客户端排。
 *
 * 2. 序列化只做一次。同一条消息要发给人家的三条连接，就把 JSON 字符串算一遍再复用，
 *    而不是每条连接各序列化一次。
 *
 * 3. 单个连接写失败不能影响其他人。bob 的手机那条连接早就死了、网页那条还活着，
 *    往手机写会抛 IOException，但这不该让网页也收不到。
 *    所以每条连接单独 try/catch，出错只记日志。
 */
@Component
public class WsSender {

    private static final Logger log = LoggerFactory.getLogger(WsSender.class);

    private final ObjectMapper objectMapper;
    private final ConnectionRegistry registry;

    public WsSender(ObjectMapper objectMapper, ConnectionRegistry registry) {
        this.objectMapper = objectMapper;
        this.registry = registry;
    }

    /** 发给指定的一条连接 */
    public void send(WebSocketSession session, Object payload) {
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            // 自己拼的帧序列化失败，是代码 bug，不是环境问题
            log.error("帧序列化失败 payload类型={}", payload.getClass().getSimpleName(), e);
            return;
        }
        sendRaw(session, json);
    }

    /**
     * 发给某个用户的所有在线连接。
     *
     * exceptSessionId 用来排除"就是触发这次推送的那条连接"。
     * 典型场景：alice 在网页上发消息，她的网页已经收到 ack 了，
     * 但她手机上开着的另一个窗口还不知道，需要收到一条 message 帧。
     * 如果只推"接收方"，多端同步就没了；如果不排除发起方，她自己会收到两遍。
     */
    public void sendToUser(long userId, Object payload, String exceptSessionId) {
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            log.error("帧序列化失败 payload类型={}", payload.getClass().getSimpleName(), e);
            return;
        }
        sendRawToUser(userId, json, exceptSessionId);
    }

    /** 批量发给多个用户，每个用户的所有连接都发 */
    public void sendToUsers(Collection<Long> userIds, Object payload, String exceptSessionId) {
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            log.error("帧序列化失败 payload类型={}", payload.getClass().getSimpleName(), e);
            return;
        }
        for (Long userId : userIds) {
            sendRawToUser(userId, json, exceptSessionId);
        }
    }

    /**
     * 把一条新消息推给这条会话的双方。
     *
     * 接收方不在线时什么都不做——这是刻意的，不是漏了。
     * 消息已经落库、已经有 seq，对方下次连上会按 after_seq 补拉（第 7 步）。
     * 实时推送是"优化"，不是"保证"；保证在数据库和 seq 上。
     *
     * 推送失败（socket 已死）同理：不重试、不回滚，等对方补拉。
     * 这就是"至少一次"投递：宁可重复让客户端按 seq 去重，也不能丢。
     */
    public void pushMessage(Message message, String exceptSessionId) {
        ConversationId conversation = ConversationId.parse(message.conversationId());

        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "message");
        frame.put("message", message);

        sendToUsers(java.util.List.of(conversation.userA(), conversation.userB()), frame, exceptSessionId);

        log.debug("推送消息 conversation={} seq={} 排除连接={}",
                message.conversationId(), message.seq(), exceptSessionId);
    }

    /**
     * 上下线通知。
     *
     * 推给除自己以外的所有在线用户。M0 没有好友关系、没有群，用户列表就三个人，
     * 全量广播最简单也够用。真实产品会按"共同会话"过滤，那是 M1 之后的事。
     */
    public void broadcastPresence(long userId, String username, boolean online, String exceptSessionId) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "presence");
        frame.put("user_id", userId);
        frame.put("username", username);
        frame.put("online", online);

        String json;
        try {
            json = objectMapper.writeValueAsString(frame);
        } catch (JsonProcessingException e) {
            log.error("presence 帧序列化失败", e);
            return;
        }

        for (WebSocketSession session : registry.allSessions()) {
            if (exceptSessionId != null && exceptSessionId.equals(session.getId())) {
                continue;
            }
            Long sessionUserId = WsAttributes.userId(session);
            if (sessionUserId != null && sessionUserId == userId) {
                // 同一个人自己的其他连接也不用通知"你上线了"
                continue;
            }
            sendRaw(session, json);
        }
    }

    private void sendRawToUser(long userId, String json, String exceptSessionId) {
        Collection<WebSocketSession> targets = registry.sessionsOf(userId);
        if (targets.isEmpty()) {
            log.debug("用户 {} 不在线，跳过推送", userId);
            return;
        }
        for (WebSocketSession session : targets) {
            if (exceptSessionId != null && exceptSessionId.equals(session.getId())) {
                continue;
            }
            sendRaw(session, json);
        }
    }

    /**
     * 真正写 socket 的地方。
     *
     * synchronized(session) 这一句是必须的：Tomcat 的 WebSocketSession 实现
     * 内部只有一个输出缓冲区，两个线程同时进来会互相踩，Spring 会抛
     * "TEXT_PARTIAL_WRITING"（上一次写还没结束，你又开始写）。
     * 这是第 6 步第一次真正出现并发写同一条连接，第 4 步碰不到。
     */
    private void sendRaw(WebSocketSession session, String json) {
        try {
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage(json));
                }
            }
        } catch (Exception e) {
            // 写到一半连接断了。这里不能往外抛：调用方正在遍历别人的连接，
            // 抛出去会让排在后面的接收者也收不到这条消息。
            log.warn("写帧失败 userId={} 连接={} 原因={}",
                    WsAttributes.userId(session), session.getId(), e.toString());
        }
    }
}