package com.fanr.imserver.message;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * conversation 表的读写：只负责"确保会话存在"这一件事。
 *
 * 为什么它要单独成一个类、单独一个事务：
 *
 * 建会话和发消息原本挤在同一个事务里，压测时必然死锁：
 *   - 5 个线程同时给一对新用户发消息，谁都没查到会话
 *   - 5 个都去 INSERT，1 个成功，4 个撞唯一键
 *   - 撞唯一键的那 4 个会在"那一行"上留下共享锁（S），并且一直持有到事务提交
 *   - 紧接着它们都要 SELECT ... FOR UPDATE 拿排他锁（X）
 *   - 互相持有 S、又都在等 X，MySQL 判定死锁，回滚掉一部分请求
 *
 * 单独成事务之后，S 锁在 ensureExists 提交的那一刻就释放了，
 * 后面的 append() 在另一个事务里干净地只拿 X 锁，等待链是单向的，不会再成环。
 *
 * 代价是"会话建好了但消息没发出去"时会留下一个空会话（last_seq=0）。
 * 这没有害处：空会话在用户界面上不显示，下次发消息还能用。
 */
@Repository
public class ConversationRepository {

    private final JdbcTemplate jdbc;

    public ConversationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 会话不存在就建一条，存在就什么都不做。幂等，可以每次发消息前都调。
     *
     * 这里的事务只包两句 SQL，执行时间以微秒计，所以锁的持有窗口极短。
     * 对比一下：如果把它塞进发消息的大事务里，锁要一直持有到消息落库提交为止，
     * 窗口被拉长到毫秒级，并发一上来就撞车。
     */
    @Transactional
    public void ensureExists(ConversationId conversation) {
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM `conversation` WHERE id = ?",
                Integer.class,
                conversation.value());
        if (exists != null && exists > 0) {
            return;
        }

        try {
            jdbc.update("""
                    INSERT INTO `conversation` (id, user_a, user_b, last_seq, created_at)
                    VALUES (?, ?, ?, 0, ?)
                    """,
                    conversation.value(),
                    conversation.userA(),
                    conversation.userB(),
                    System.currentTimeMillis());
        } catch (DuplicateKeyException e) {
            // 另一个线程先建好了。这就是"先查再插"的经典竞态，
            // 唯一键是最后一道防线，捕获即可，不要往外抛——
            // 抛过 Spring 的事务代理，整个事务会被标记成只能回滚。
        }
    }
}