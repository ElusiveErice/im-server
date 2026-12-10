package com.fanr.imserver.ws;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 在线连接表。
 *
 * 只回答一个问题：某个 userId 现在有哪些活着的连接。
 *
 * 为什么是「一个用户对应多条连接」而不是一条：
 * 同一个人可能开着网页、手机、另一个标签页。一个连接断了不代表这个人下线了，
 * 所以用 Set 存。只有 Set 空了，这个人才算离线。第 6 步推送消息时会遍历这个 Set。
 *
 * 为什么放在内存里而不是数据库：
 * 连接是进程内的对象，重启就没了，存数据库反而要在启动时清理脏数据。
 * 代价是 M0 只能单机部署——两台机器各自维护一半连接，用户连到 A 就收不到 B 上的消息。
 * 多机要靠 Redis 之类的共享状态，那是第五节「M0 不做」里的事。
 *
 * 并发：Tomcat 每个连接占一个线程，心跳、收消息、断连的清理都可能同时发生，
 * 所以必须用 ConcurrentHashMap + 线程安全的 Set，不能用 HashMap。
 */
@Component
public class ConnectionRegistry {

    /** userId -> 这个用户的所有连接 */
    private final Map<Long, Set<WebSocketSession>> sessions = new ConcurrentHashMap<>();

    /** 连接建立后登记 */
    public void add(long userId, WebSocketSession session) {
        sessions.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet()).add(session);
    }

    /**
     * 连接关闭后注销。
     *
     * 关键在最后那句：Set 空了要把整个键删掉，不然 sessions 里会留一堆空 Set，
     * onlineUserIds() 就会把已经离线的人当成在线。
     */
    public void remove(long userId, WebSocketSession session) {
        sessions.computeIfPresent(userId, (id, set) -> {
            set.remove(session);
            return set.isEmpty() ? null : set;
        });
    }

    /** 当前在线的所有用户 id，含自己。返回副本，避免调用方拿着内部集合边遍历边被改 */
    public Set<Long> onlineUserIds() {
        return Collections.unmodifiableSet(Set.copyOf(sessions.keySet()));
    }

    public boolean isOnline(long userId) {
        return sessions.containsKey(userId);
    }

    /**
     * 所有活着的连接，拍平成一层。
     *
     * 心跳巡检要遍历的是"连接"而不是"人"：一个人开着三条连接，
     * 可能手机那条早死了、网页那条还活着，必须逐条判断。
     *
     * 返回的是拷贝快照，巡检过程中有人连上或断开不会导致 ConcurrentModificationException。
     */
    public Collection<WebSocketSession> allSessions() {
        return sessions.values().stream()
                .flatMap(Set::stream)
                .toList();
    }

    /** 某个用户有几条连接，排查「为什么手机上收不到」时会用到 */
    public int connectionCount(long userId) {
        Set<WebSocketSession> set = sessions.get(userId);
        return set == null ? 0 : set.size();
    }
}