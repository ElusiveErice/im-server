package com.fanr.imserver.message;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

/**
 * message 与 conversation 两张表的读写。
 *
 * 核心是 append()：给一条消息分配 seq、写进库，整个过程在一个事务里。
 * 这是全项目唯一需要事务的地方，也是当初没用 ORM 的理由——下面这几句 SQL 的意图，
 * 看一眼就知道在锁什么，被 ORM 包一层反而要猜。
 */
@Repository
public class MessageRepository {

    private static final RowMapper<Message> ROW_MAPPER = (rs, rowNum) -> new Message(
            rs.getLong("id"),
            rs.getString("conversation_id"),
            rs.getLong("sender_id"),
            rs.getString("content"),
            rs.getLong("seq"),
            rs.getString("client_msg_id"),
            rs.getLong("created_at")
    );

    private static final String SELECT_COLUMNS =
            "id, conversation_id, sender_id, content, seq, client_msg_id, created_at";

    private final JdbcTemplate jdbc;

    public MessageRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 追加一条消息：确保会话存在 -> 锁住会话行拿下一个 seq -> 插入消息。
     *
     * @Transactional 的意义：这三步必须同生共死。如果锁完 seq 但插入失败，
     * seq 的加法要跟着回滚，否则会话里出现一个谁也没有的 seq，
     * 客户端按 last_seq 拉历史时会以为漏了一条消息，永远补不上。
     *
     * 这个方法只能从别的 bean 调用（比如 MessageService）。
     * 本类内部自己调自己不会经过 Spring 的代理，注解形同虚设——这是 Spring AOP 最常见的坑。
     */
    @Transactional
    public Message append(ConversationId conversation, long senderId, String clientMsgId, String content) {
        long seq = lockAndBumpSeq(conversation.value());
        long now = System.currentTimeMillis();
        long id = insertMessage(conversation.value(), senderId, content, seq, clientMsgId, now);
        return new Message(id, conversation.value(), senderId, content, seq, clientMsgId, now);
    }

    /**
     * 取下一个 seq。
     *
     * SELECT ... FOR UPDATE 是这里的关键：它在 conversation 这一行上加排他锁，
     * 直到本事务提交为止。第二个发送者走到同一句时会阻塞，等前一个提交后才读到新的 last_seq，
     * 于是拿到的是 2 而不是又一个 1。
     *
     * 这比"SELECT max(seq) FROM message WHERE conversation_id=?" 好在：
     *   1. max(seq) 要扫消息表，消息越多越慢；last_seq 是 O(1)
     *   2. max(seq) 在没有消息时返回 null，要额外处理
     *   3. 更重要的是，max(seq) 无论怎么加锁都容易出现"两个事务读到同一个最大值"的窗口
     *
     * 锁的范围也要注意：锁的是 conversation 行，不是 message 表。
     * 所以 A 和 B 聊天不会影响 C 和 D 聊天，并发度按会话隔离。
     */
    private long lockAndBumpSeq(String conversationId) {
        Long current = jdbc.queryForObject(
                "SELECT last_seq FROM `conversation` WHERE id = ? FOR UPDATE",
                Long.class,
                conversationId);
        if (current == null) {
            // ConversationRepository.ensureExists 必须先跑过，走到这里说明调用顺序错了
            throw new IllegalStateException("会话不存在：" + conversationId + "，调用前应先 ensureExists");
        }
        long next = current + 1;
        jdbc.update("UPDATE `conversation` SET last_seq = ? WHERE id = ?", next, conversationId);
        return next;
    }

    private long insertMessage(String conversationId, long senderId, String content,
                               long seq, String clientMsgId, long createdAt) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement("""
                    INSERT INTO `message`
                        (conversation_id, sender_id, content, seq, client_msg_id, created_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, conversationId);
            ps.setLong(2, senderId);
            ps.setString(3, content);
            ps.setLong(4, seq);
            ps.setString(5, clientMsgId);
            ps.setLong(6, createdAt);
            return ps;
        }, keyHolder);

        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("插入消息后没有拿到自增 id");
        }
        return key.longValue();
    }

    /**
     * 按 (会话, client_msg_id) 查已有消息。断线重发时靠它认出"这条我存过了"。
     * 走 uk_conv_client 唯一索引，是一次精确命中，不是扫描。
     */
    public Optional<Message> findByClientMsgId(String conversationId, String clientMsgId) {
        List<Message> list = jdbc.query(
                "SELECT " + SELECT_COLUMNS + " FROM `message` WHERE conversation_id = ? AND client_msg_id = ?",
                ROW_MAPPER, conversationId, clientMsgId);
        return list.stream().findFirst();
    }

    /**
     * 按 seq 增量拉取，第 7 步的 GET /api/messages 用。
     * afterSeq 是客户端记住的 last_seq，只返回比它大的，天然做到"只补我漏掉的"。
     */
    public List<Message> findAfter(String conversationId, long afterSeq, int limit) {
        return jdbc.query(
                "SELECT " + SELECT_COLUMNS + " FROM `message` "
                        + "WHERE conversation_id = ? AND seq > ? ORDER BY seq LIMIT ?",
                ROW_MAPPER, conversationId, afterSeq, limit);
    }

    /** 会话当前的最大 seq。第 7 步返回 last_seq 时用，没消息时是 0 */
    public long currentSeq(String conversationId) {
        List<Long> list = jdbc.queryForList(
                "SELECT last_seq FROM `conversation` WHERE id = ?", Long.class, conversationId);
        return list.isEmpty() ? 0L : list.get(0);
    }
}