package com.fanr.imserver.message;

import com.fanr.imserver.web.ApiException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.util.Optional;

/**
 * 发消息的业务规则：校验、幂等、交给仓储落库。
 *
 * 为什么校验和落库分开两个类：
 * 1. 校验是"能不能发"，落库是"怎么存"，两件事的变化原因不同；
 * 2. 更重要的一点——事务注解必须跨 bean 调用才生效。如果 append() 写在这个类里，
 *    并被同一个类的 send() 调用，Spring 的代理根本拦不到，注解会静默失效。
 */
@Service
public class MessageService {

    /** 和 message.content 的列宽一致，也写在 api.md 里 */
    public static final int MAX_CONTENT_LENGTH = 2000;

    private final MessageRepository messageRepository;
    private final ConversationRepository conversationRepository;

    public MessageService(MessageRepository messageRepository,
                          ConversationRepository conversationRepository) {
        this.messageRepository = messageRepository;
        this.conversationRepository = conversationRepository;
    }

    /**
     * 一次发送的结果。
     *
     * duplicate = true 表示这次是重发命中幂等，库里没有多出消息，
     * 返回的是上次那条。客户端收到后应该把气泡标成"已发送"，而不是再显示一条一样的内容。
     */
    public record SendResult(Message message, boolean duplicate) {
    }

    /**
     * 发一条消息。校验顺序按"越便宜越先做"：
     * 格式 -> 权限 -> 字段 -> 长度 -> 查重 -> 落库。
     * 前面任何一步失败都不会碰数据库。
     */
    public SendResult send(long senderId, String rawConversationId, String clientMsgId, String content) {
        ConversationId conversation = ConversationId.parse(rawConversationId);

        if (!conversation.involves(senderId)) {
            throw ApiException.forbidden("你不在这条会话里");
        }

        if (clientMsgId == null || clientMsgId.isBlank()) {
            throw ApiException.badRequest("client_msg_id 不能为空");
        }
        // 数据库列宽是 VARCHAR(64)，超长会在插入时抛异常，不如在入口就挡掉
        if (clientMsgId.length() > 64) {
            throw ApiException.badRequest("client_msg_id 最多 64 个字符");
        }

        if (content == null || content.isBlank()) {
            throw ApiException.badRequest("消息内容不能为空");
        }
        // 注意 length() 数的是 UTF-16 代码单元，一个 emoji 算 2。
        // 数据库的 VARCHAR(2000) 数的是字符，所以这个判断比数据库更严格一点，
        // 宁可提前拒，也不要让插入时抛数据库异常。
        if (content.length() > MAX_CONTENT_LENGTH) {
            throw ApiException.tooLong("一条消息最多 " + MAX_CONTENT_LENGTH + " 个字");
        }

        // 快速路径：这条消息之前存过（客户端没收到 ack 又重发了一次）
        Optional<Message> existing = messageRepository.findByClientMsgId(conversation.value(), clientMsgId);
        if (existing.isPresent()) {
            return new SendResult(existing.get(), true);
        }

        // 建会话单独一个事务，跑完立刻释放锁，避免和下面的 FOR UPDATE 抢同一行
        conversationRepository.ensureExists(conversation);

        try {
            Message saved = messageRepository.append(conversation, senderId, clientMsgId, content);
            return new SendResult(saved, false);
        } catch (DuplicateKeyException e) {
            // 慢路径：上面查重和下面插入之间，另一个线程插入了同一个 client_msg_id。
            // 这种情况只会出现在"客户端同时用两条连接发了同一条消息"时。
            //
            // append() 的事务已经整体回滚，所以它刚加的那次 seq 也退回去了，
            // 会话里不会留下空洞。这里重新读一次库，把对方插进去的那条返回给本次请求。
            return messageRepository.findByClientMsgId(conversation.value(), clientMsgId)
                    .map(message -> new SendResult(message, true))
                    .orElseThrow(() -> e);
        }
    }

    /** 一次拉取的结果。见下方 list() 的注释，重点在 lastSeq 和 hasMore 的含义 */
    public record History(ConversationId conversation, java.util.List<Message> messages,
                          long lastSeq, boolean hasMore) {
    }

    /** limit 的默认值与上限，和 docs/api.md 里的表格一致 */
    public static final int DEFAULT_LIMIT = 50;
    public static final int MAX_LIMIT = 200;

    /**
     * 拉一段历史消息，第 7 步的 GET /api/messages。
     *
     * 这个方法只有两个参数需要动脑子：
     *
     * after_seq 是"我已经有哪些了"。客户端本地存着 last_seq，断线重连后拿它来要，
     * 服务端只返回 seq 比它大的。这样服务端完全不需要记住"谁漏了哪几条"——
     * 无状态，多端也自然成立：手机上看到的最后一条 seq 是 5，网页上前进到 9，
     * 手机用 5 去要，会把 6..9 补回来。如果服务端记"已读位置"，就得为每台设备各记一份。
     *
     * limit 是"一次给多少"。它带来一个必须回答的问题：如果这个会话有 500 条、
     * 客户端 from 0 只拿到 50 条，它怎么知道还有？答案是响应里的 has_more。
     * 没有这个字段的话，客户端只能猜"够不够 50 条"，而"正好 50 条"是最坏的情况——
     * 猜有会空跑一次请求，猜没有会丢消息。
     */
    public History list(long userId, String rawConversationId, String rawAfterSeq, String rawLimit) {
        ConversationId conversation = ConversationId.parse(rawConversationId);

        if (!conversation.involves(userId)) {
            throw ApiException.forbidden("你不在这条会话里");
        }

        long afterSeq = parseNonNegativeLong(rawAfterSeq, 0L, "after_seq");
        int limit = (int) parseNonNegativeLong(rawLimit, DEFAULT_LIMIT, "limit");

        // 超出上限直接截到 200，而不是报错。
        // 理由是：客户端要 500 条说明它想全量同步，截断对它没害处（它会拿到 has_more 再要），
        // 而报错会让整个同步失败。这属于"服务端保护自己"，不该惩罚调用方。
        if (limit > MAX_LIMIT) {
            limit = MAX_LIMIT;
        }
        if (limit <= 0) {
            throw ApiException.badRequest("limit 必须大于 0");
        }

        java.util.List<Message> messages = messageRepository.findAfter(conversation.value(), afterSeq, limit);

        // lastSeq 定义为"这一批的最后一条的 seq"，而不是"会话的当前最大 seq"。
        //
        // 差别在翻页：会话有 500 条，limit=50，客户端从头拉了一次，
        // 如果 lastSeq 返回 500，客户端会以为自己已经同步到 500，中间 450 条全丢。
        // 返回这一批的最后一条（50），下次用 after_seq=50 继续，才是正确的翻页语义。
        long lastSeq = messages.isEmpty()
                // 一条都没有时：返回该会话当前的最大 seq，让客户端的游标能直接对齐。
                // 这个值不会造成丢消息——既然没有比 afterSeq 更新的消息，
                // 对齐到当前最大值是安全的。
                ? messageRepository.currentSeq(conversation.value())
                : messages.get(messages.size() - 1).seq();

        // 还有没有更晚的：只有"装满了一页"才需要再看一眼现状
        boolean hasMore = messages.size() == limit
                && messageRepository.currentSeq(conversation.value()) > lastSeq;

        return new History(conversation, messages, lastSeq, hasMore);
    }

    /**
     * 解析一个可选的、非负的整数字符串。
     *
     * 为什么不用 @RequestParam long after_seq：那样 Spring 会在类型转换失败时直接抛
     * MethodArgumentTypeMismatchException，返回的错体格式和 ApiExceptionHandler 里约定的不一样。
     * 前端只要写一套解析，就不该出现第二种错体形状。所以这里收 String 自己解。
     */
    private long parseNonNegativeLong(String raw, long defaultValue, String fieldName) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        long value;
        try {
            value = Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw ApiException.badRequest(fieldName + " 必须是整数");
        }
        if (value < 0) {
            throw ApiException.badRequest(fieldName + " 不能是负数");
        }
        return value;
    }
}