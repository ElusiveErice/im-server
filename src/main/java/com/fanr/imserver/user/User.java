package com.fanr.imserver.user;

/**
 * 业务用户（聊天账号）的内存模型。
 *
 * 注意和 MySQL 的数据库账号 im 区分开：这是聊天系统里的“人”，存在 im_m0.user 表里。
 *
 * 为什么不直接用 Map 或返回数据库的 ResultSet：
 * 有了这个类，字段类型在编译期就被固定，后面 WebSocket 握手时要从 token 里拿 userId、
 * 再查出用户信息下发给客户端，用对象比用 Map 少很多拼写错误。
 */
public class User {

    /** 用户 id，对应 user.id，自增主键 */
    private final long id;

    /** 登录名，唯一 */
    private final String username;

    /**
     * BCrypt 哈希后的密码，固定 60 个字符。
     * 全类只有登录校验时用得到，绝不返回给客户端。
     */
    private final String passwordHash;

    /** 创建时间，毫秒时间戳（表里存的是 BIGINT） */
    private final long createdAt;

    public User(long id, String username, String passwordHash, long createdAt) {
        this.id = id;
        this.username = username;
        this.passwordHash = passwordHash;
        this.createdAt = createdAt;
    }

    public long getId() {
        return id;
    }

    public String getUsername() {
        return username;
    }

    public String getPasswordHash() {
        return passwordHash;
    }

    public long getCreatedAt() {
        return createdAt;
    }
}