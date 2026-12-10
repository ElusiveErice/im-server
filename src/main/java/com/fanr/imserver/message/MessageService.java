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
}