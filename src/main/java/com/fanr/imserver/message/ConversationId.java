package com.fanr.imserver.message;

import com.fanr.imserver.web.ApiException;

/**
 * 一对一会话的 id，如 "1:2"。
 *
 * 为什么把它做成一个类型，而不是到处传字符串：
 * 会话 id 有格式规则（小的在前、不能写成 "2:1"），规则散落在各处就一定会有人写错。
 * 收在一个类里，解析即校验，进到业务层的对象一定是合法的，后面就不用再判。
 *
 * 为什么规则是"小的在前"：
 * 否则同一对用户会有两个 id（1:2 和 2:1），消息存进去就分裂成两条时间线，
 * 拉历史时只能靠 LIKE 或者 OR 去猜，索引也用不上。
 * 数据库里还加了 uk_pair(user_a, user_b) 唯一键兜底，两条时间线在存储层就插不进来。
 *
 * 允许自己和自己聊（1:1），用来开两个标签页调试——那时 userA == userB。
 */
public record ConversationId(long userA, long userB) {

    /**
     * 按"小的在前"归一化。传反了也不报错，直接帮你摆正。
     * 这是内部用的构造入口：拿两个 userId 拼会话时用它。
     */
    public static ConversationId of(long x, long y) {
        return x <= y ? new ConversationId(x, y) : new ConversationId(y, x);
    }

    /**
     * 解析客户端传来的字符串，严格校验。
     *
     * 和 of() 的区别：of() 帮你摆正，parse() 要求你本来就写对。
     * 客户端发来 "2:1" 时要报错而不是悄悄改成 "1:2"——否则它会以为自己发对了，
     * 下次还这么写，问题被藏起来。
     */
    public static ConversationId parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("conversation_id 不能为空");
        }

        String[] parts = raw.split(":", -1);
        if (parts.length != 2) {
            throw ApiException.badRequest("conversation_id 格式应为 1:2");
        }

        long a;
        long b;
        try {
            a = Long.parseLong(parts[0]);
            b = Long.parseLong(parts[1]);
        } catch (NumberFormatException e) {
            throw ApiException.badRequest("conversation_id 的两段都必须是数字");
        }

        if (a <= 0 || b <= 0) {
            throw ApiException.badRequest("conversation_id 里的 userId 必须大于 0");
        }

        ConversationId id = of(a, b);
        if (!id.value().equals(raw)) {
            // 走到这里说明客户端写了 "2:1" 或 "01:2" 之类的形式。
            // 报错时把正确答案告诉它，省得它猜。
            throw ApiException.badRequest("conversation_id 必须小的在前，应为 " + id.value());
        }
        return id;
    }

    /** 存库和传协议都用这个形式 */
    public String value() {
        return userA + ":" + userB;
    }

    /** 这个用户是不是会话的参与者。发送和拉历史都要先问这一句 */
    public boolean involves(long userId) {
        return userA == userId || userB == userId;
    }
}