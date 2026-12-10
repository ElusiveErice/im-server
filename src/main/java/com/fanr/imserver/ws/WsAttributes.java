package com.fanr.imserver.ws;

import org.springframework.web.socket.WebSocketSession;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 挂在每条 WebSocket 连接上的附加数据。
 *
 * session.getAttributes() 是一个跟着连接走的 Map，握手时能写，之后任何线程都能读写，
 * 连接关闭时随之消失。我们往里放两样东西：
 *
 *   userId      这条连接属于谁。握手拦截器写入，之后所有地方靠它认人。
 *   lastFrameAt 最后一次收到帧的时间。心跳巡检用它判断连接是不是已经死了。
 *
 * 为什么用 AtomicLong 而不是 Long：Long 是不可变对象，"更新"等于换一个新对象塞回 Map。
 * 两个线程同时更新会互相覆盖，虽然这里都是写当前时间、差别不大，
 * 但用 AtomicLong 语义更准确，也省掉一次装箱。
 *
 * 为什么不把这些做成自定义的 Session 包装类：M0 的连接数量少、字段少，
 * 一个 Map 加两个工具方法足够；等字段多到五六个再考虑包装。
 */
public final class WsAttributes {

    /** 握手拦截器写入，业务代码读 */
    public static final String ATTR_USER_ID = "im.userId";

    /** 最后一次收到帧的毫秒时间戳 */
    public static final String ATTR_LAST_FRAME_AT = "im.lastFrameAt";

    private WsAttributes() {
        // 工具类，不允许实例化
    }

    /** 连接刚建立时调用，把计时器打上 */
    public static void init(WebSocketSession session) {
        session.getAttributes().put(ATTR_LAST_FRAME_AT, new AtomicLong(System.currentTimeMillis()));
    }

    /** 每收到一帧就调用一次，这就是"对方还活着"的证据 */
    public static void markActive(WebSocketSession session) {
        Object value = session.getAttributes().get(ATTR_LAST_FRAME_AT);
        if (value instanceof AtomicLong last) {
            last.set(System.currentTimeMillis());
        }
    }

    /** 读最后一次活动时间。拿不到就给当前时间，避免把刚建的连接误判成死连接 */
    public static long lastFrameAt(WebSocketSession session) {
        Object value = session.getAttributes().get(ATTR_LAST_FRAME_AT);
        return value instanceof AtomicLong last ? last.get() : System.currentTimeMillis();
    }

    public static Long userId(WebSocketSession session) {
        return (Long) session.getAttributes().get(ATTR_USER_ID);
    }
}