package com.fanr.imserver.ws;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fanr.imserver.message.MessageService;
import com.fanr.imserver.user.User;
import com.fanr.imserver.user.UserRepository;
import com.fanr.imserver.web.ApiException;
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
 * WebSocket 的业务处理器。
 *
 * 第 3 步做了连接的生命周期（建立、关闭），第 4 步补上"收到帧之后怎么处理"：
 *
 *   每一帧都是一个 JSON 对象，必须带 type 字段，type 决定这帧是什么
 *     ping   -> 回 pong，原样带回 nonce
 *     send   -> 落库 + 分配 seq + 回 ack + 推给对方
 *     其它   -> 回 error BAD_REQUEST
 *   不是合法 JSON、不是对象、没带 type，都回 error BAD_REQUEST
 *
 * 为什么协议要自带一个 type 字段（这层包装叫"信封"）：
 * 一个 TCP 连接上要跑好几种消息——聊天、心跳、上下线通知、错误。
 * 没有信封的话，接收方只能靠自己猜（比如"以 { 开头就是消息"），
 * 一旦加新类型就全乱。有了 type，加新消息只是加一个分支，老客户端遇到不认识的 type
 * 按协议忽略或报错，两边可以分开升级。
 *
 * 顺带一个设计选择的后果：所有帧都是文本 JSON，不走二进制压缩。
 * 好处是抓包和浏览器 Network 面板里直接肉眼可读，调试成本极低；
 * 代价是体积比 protobuf 大。M0 学协议，可读性比体积重要得多。
 */
@Component
public class ChatWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(ChatWebSocketHandler.class);

    private final ConnectionRegistry registry;
    private final UserRepository userRepository;
    private final ObjectMapper objectMapper;
    private final WsSender wsSender;
    private final MessageService messageService;

    public ChatWebSocketHandler(ConnectionRegistry registry,
                                UserRepository userRepository,
                                ObjectMapper objectMapper,
                                WsSender wsSender,
                                MessageService messageService) {
        this.registry = registry;
        this.userRepository = userRepository;
        this.objectMapper = objectMapper;
        this.wsSender = wsSender;
        this.messageService = messageService;
    }

    /**
     * 连接建立：登记在线、打上活动计时、回 welcome。
     *
     * 注意顺序——先注册再算 online 列表，否则自己不会出现在 online 里，
     * 客户端会以为「只有别人在线，我不在线」。
     */
    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        Long userId = WsAttributes.userId(session);

        // 正常流程下 userId 不可能为空：握手拦截器不放行就到不了这里。
        // 但如果将来有人在别处直接调用 handler，这里兜一下，避免 NPE 把连接弄成半死状态。
        if (userId == null) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }

        WsAttributes.init(session);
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

        wsSender.send(session, welcome);

        // 告诉其他人"有人上线了"，但只在这是他的第一条连接时发。
        //
        // 和下面的 afterConnectionClosed 正好对称：那边是"最后一条断了才算下线"，
        // 这边就得是"第一条连上才算上线"。不判断的话，同一个人开第二个标签页，
        // 别人会收到第二条"alice 上线了"——这个信息是重复的，还会把界面上的时间戳刷掉。
        // registry.add 已经执行过，所以首条连接时计数正好是 1。
        if (registry.connectionCount(userId) == 1) {
            wsSender.broadcastPresence(userId, user.getUsername(), true, session.getId());
        }

        log.info("连接建立 userId={} username={} 本次连接={} 该用户连接数={} 在线人数={}",
                userId, user.getUsername(), session.getId(),
                registry.connectionCount(userId), registry.onlineUserIds().size());
    }

    /**
     * 收到文本帧：先记活动，再解析信封，最后按 type 分发。
     *
     * 顺序不能反。如果先解析、解析失败就 return，这一帧就不会被记为"活动"，
     * 一个不停发垃圾数据的客户端反而会被心跳巡检判成死连接——逻辑上说不通。
     */
    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        WsAttributes.markActive(session);

        Long userId = WsAttributes.userId(session);
        String payload = message.getPayload();
        log.debug("收到帧 userId={} 长度={} 内容={}", userId, payload.length(), payload);

        JsonNode root;
        try {
            root = objectMapper.readTree(payload);
        } catch (JsonProcessingException e) {
            // 客户端发来的不是 JSON。这是它的问题，回 400 类错误，不要当成服务端故障。
            sendError(session, "BAD_REQUEST", "帧不是合法的 JSON", null);
            return;
        }

        if (root == null || !root.isObject()) {
            sendError(session, "BAD_REQUEST", "帧必须是 JSON 对象", null);
            return;
        }

        // path() 而不是 get()：字段不存在时返回 MissingNode，不会抛 NPE
        String type = root.path("type").asText("");
        if (type.isBlank()) {
            sendError(session, "BAD_REQUEST", "帧缺少 type 字段", null);
            return;
        }

        switch (type) {
            case "ping" -> handlePing(session, root);
            case "send" -> handleSend(session, root);
            default -> sendError(session, "BAD_REQUEST", "未知的帧类型：" + type, null);
        }
    }

    /**
     * 心跳应答。
     *
     * nonce 原样带回，作用是让客户端把"我发的这一条"和"收到的这一条"对上。
     * 如果客户端连续 3 次 ping 都没有对应 nonce 的 pong 回来，就可以判定链路不健康，
     * 主动关闭重连。这条路比等 TCP 超时快得多——TCP 可能几分钟都不报错。
     */
    private void handlePing(WebSocketSession session, JsonNode root) throws Exception {
        String nonce = root.path("nonce").asText("");

        Map<String, Object> pong = new LinkedHashMap<>();
        pong.put("type", "pong");
        pong.put("nonce", nonce);
        pong.put("server_time", System.currentTimeMillis());

        wsSender.send(session, pong);
    }

    /**
     * 发消息：校验 -> 分配 seq -> 落库 -> 回 ack -> 推给对方。
     *
     * 顺序是先 ack 再推送，两个原因：
     *
     * 1. 发送方能不能发出去，只取决于落库成功，不该被"接收方的网络好不好"拖住。
     *    先 ack，发送方的气泡立刻变成"已发送"。
     * 2. 推送可能写几条甚至几十条 socket，慢的那条会拖住整个线程。放在 ack 后面，
     *    至少发送方不用等。
     *
     * 推送失败不影响 ack，因为消息已经在库里了，对方下次上线会补拉。
     * 这就是"存下来"和"送到"这两件事必须分开：前者是保证，后者是尽力而为。
     *
     * 幂等重发（duplicate=true）不推送。否则对方会收到两条一模一样的消息，
     * 还得靠 seq 去重——能不让它发生就别让它发生。
     *
     * 业务异常（参数错、越权、超长）用 error 帧回，HTTP 状态码在这里没有意义——
     * WebSocket 连接已经建立了，唯一的信道就是这个 JSON 帧。
     */
    private void handleSend(WebSocketSession session, JsonNode root) throws Exception {
        Long userId = WsAttributes.userId(session);
        String clientMsgId = root.path("client_msg_id").asText(null);
        String conversationId = root.path("conversation_id").asText(null);
        String content = root.path("content").asText(null);

        try {
            MessageService.SendResult result =
                    messageService.send(userId, conversationId, clientMsgId, content);

            Map<String, Object> ack = new LinkedHashMap<>();
            ack.put("type", "ack");
            ack.put("client_msg_id", clientMsgId);
            ack.put("message", result.message());
            ack.put("duplicate", result.duplicate());

            wsSender.send(session, ack);

            if (result.duplicate()) {
                log.info("重复消息命中幂等 userId={} conversation={} clientMsgId={} seq={}",
                        userId, conversationId, clientMsgId, result.message().seq());
            } else {
                // 推给会话双方的所有连接，但排除"就是这条"——她刚收到 ack，不需要再收一遍
                wsSender.pushMessage(result.message(), session.getId());
                log.info("消息落库并投递 userId={} conversation={} seq={} 长度={}",
                        userId, conversationId, result.message().seq(), content.length());
            }
        } catch (ApiException e) {
            // 业务错误带上 client_msg_id，客户端才知道是哪条消息失败了
            sendError(session, e.getError(), e.getMessage(), clientMsgId);
        } catch (Exception e) {
            // 未预料的错误（数据库挂了之类）。堆栈只进日志，别回给客户端
            log.error("发送消息失败 userId={} conversation={} clientMsgId={}",
                    userId, conversationId, clientMsgId, e);
            sendError(session, "INTERNAL", "服务端开小差了", clientMsgId);
        }
    }

    /**
     * 连接关闭：注销，并且只有"一条都不剩"时才广播离线。
     *
     * 这是多端场景的关键：用户在网页和手机上同时登录，关掉网页不等于下线。
     * 如果只要有一条连接断了就广播 offline，手机上那个人的头像会莫名其妙灰掉。
     * 所以先 remove，再看 connectionCount 是否归零。
     *
     * 幂等很重要：客户端主动断开、网络超时、服务端踢人，三种情况都会走到这里；
     * ConnectionRegistry.remove 对「本来就不在」的连接是安全的（computeIfPresent 不会报错）。
     */
    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        Long userId = WsAttributes.userId(session);
        if (userId == null) {
            return;
        }
        registry.remove(userId, session);

        boolean lastConnection = registry.connectionCount(userId) == 0;
        if (lastConnection) {
            // 这里要查一次库拿用户名——token 里只有 id，没有名字。
            // 查不到（用户被删了）就不广播，反正对方看到这个 id 也没法渲染。
            //
            // 为什么要套 try：程序退出时（关托盘 → context.close()）Spring 会先销毁
            // 连接池、再停 Tomcat，而 Tomcat 停止时会把所有 WebSocket 连接关掉，
            // 于是走到这里时数据库已经不可用了。此刻"广播离线"没有任何意义——
            // 整个服务都要没了——所以降级成 debug，不让它抛一堆堆栈。
            // 运行期间真出问题（连接池耗光之类）同样会被这条兜底吞掉，
            // 但代价只是别人晚了刷新才看到你离线，下次拉用户列表会自愈。
            try {
                userRepository.findById(userId).ifPresent(user ->
                        wsSender.broadcastPresence(userId, user.getUsername(), false, null));
            } catch (Exception e) {
                log.debug("广播离线失败（大概率正在退出）userId={}", userId, e);
            }
        }

        log.info("连接关闭 userId={} 状态={} 剩余连接数={} 在线人数={}",
                userId, status, registry.connectionCount(userId), registry.onlineUserIds().size());
    }

    /**
     * 底层传输出错（比如客户端进程被杀、网络断开导致写失败）。
     * 出错之后 Spring 会接着调用 afterConnectionClosed，所以这里只记日志，不重复清理。
     */
    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        log.warn("传输异常 userId={} 原因={}", WsAttributes.userId(session), exception.toString());
    }

    /**
     * 发一条错误帧。
     *
     * client_msg_id 是可选的：如果这帧是回应某个 send 的，带上它，
     * 客户端才知道该把哪个气泡标成失败；如果是协议级错误（比如 JSON 都不合法），
     * 没有对应的消息，就省略这个字段。
     */
    private void sendError(WebSocketSession session, String error, String message, String clientMsgId)
            throws Exception {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "error");
        frame.put("error", error);
        frame.put("message", message);
        if (clientMsgId != null) {
            frame.put("client_msg_id", clientMsgId);
        }
        wsSender.send(session, frame);
    }
}