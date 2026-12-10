package com.fanr.imserver.ws;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;

/**
 * 心跳巡检：定期扫描所有连接，把长时间没有任何帧的连接清掉。
 *
 * 为什么必须有这个东西：
 * TCP 连接本身不告诉应用对端是否还活着。网线拔了、手机进电梯、进程被 kill -9，
 * 服务端这边都只会看到一条"安静"的连接，读操作阻塞在那里，永远不会返回。
 * 如果不主动清理，这些连接会一直占着内存、占着连接表，用户看到的却是"我在线"。
 *
 * 于是定了两条规则（api.md 三（一））：
 *   客户端每 20 秒发一次 ping —— 证明自己活着
 *   服务端 60 秒没收到任何帧就断开 —— 判定对方已死
 *
 * 为什么是"任何帧"而不是"必须收到 ping"：
 * 正在聊天的用户本来就在不停发消息，没必要额外要求他发 ping。
 * 只要有 app 层的数据过来，就说明链路是通的。ping 只是在"没别的事可说"时用来保活的。
 *
 * 为什么没用 WebSocket 协议自带的 ping 帧（opcode 0x9）：
 * 浏览器的 JavaScript 无法主动发协议级 ping，只有服务端能发；
 * 而服务端发 ping 需要客户端内核自动回 pong，这在浏览器里是自动的，
 * 但那样就只能单向检测。用自定义的 JSON ping/pong，两端逻辑对称，也方便日志排查。
 */
@Component
public class HeartbeatMonitor {

    private static final Logger log = LoggerFactory.getLogger(HeartbeatMonitor.class);

    /** 自定义关闭码。4000-4999 区间是留给应用自己定义的 */
    public static final CloseStatus IDLE_TIMEOUT = new CloseStatus(4000, "心跳超时");

    private final ConnectionRegistry registry;
    private final long timeoutMillis;

    public HeartbeatMonitor(ConnectionRegistry registry,
                            @Value("${im.ws.idle-timeout-seconds:60}") long timeoutSeconds) {
        this.registry = registry;
        this.timeoutMillis = timeoutSeconds * 1000L;
    }

    /**
     * 每 sweep-interval-ms 扫一次，第一次延迟同样时长开始（等应用起来再说）。
     *
     * fixedDelay 而不是 fixedRate：fixedRate 是"每 15 秒启动一次"，
     * 上一次没跑完也会启动下一次，连接一多会堆积；fixedDelay 是"上一次结束后再等 15 秒"，
     * 天然不会重叠。
     */
    @Scheduled(fixedDelayString = "${im.ws.sweep-interval-ms:15000}",
               initialDelayString = "${im.ws.sweep-interval-ms:15000}")
    public void sweep() {
        long now = System.currentTimeMillis();
        for (WebSocketSession session : registry.allSessions()) {
            long idleFor = now - WsAttributes.lastFrameAt(session);
            if (idleFor <= timeoutMillis) {
                continue;
            }
            Long userId = WsAttributes.userId(session);
            log.info("心跳超时，主动断开 userId={} 静默={}ms", userId, idleFor);
            try {
                // close 会触发 afterConnectionClosed，那里负责从连接表里摘掉，
                // 所以这里不需要自己调 registry.remove，否则就重复清理了
                session.close(IDLE_TIMEOUT);
            } catch (IOException e) {
                // 关不掉说明底层已经坏了，记一笔即可，连接表里的记录会由异常路径的关闭回调清掉
                log.warn("关闭超时连接失败 userId={} 原因={}", userId, e.toString());
            }
        }
    }
}