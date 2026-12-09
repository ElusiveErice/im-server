package com.fanr.imserver.user;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;

/**
 * user 表的读写。
 *
 * 这里故意不用 JPA / MyBatis，而是直接写 SQL：
 * 1. M0 只有三条 SQL，引 ORM 反而要看一堆注解；
 * 2. 后面第 5 步分配 seq 要用到「事务 + SELECT ... FOR UPDATE」，
 *    JdbcTemplate 能原样表达，ORM 会把它藏起来。
 *
 * JdbcTemplate 的关键点：
 * - ? 占位符交给驱动做转义，天然防 SQL 注入，不要自己拼字符串；
 * - queryForObject 查不到会抛 EmptyResultDataAccessException，所以配 query() + stream().findFirst()
 *   包成 Optional，让“用户不存在”成为正常分支而不是异常。
 */
@Repository
public class UserRepository {

    /** 结果集 -> User 的转换规则，写一次复用 */
    private static final RowMapper<User> ROW_MAPPER = (rs, rowNum) -> new User(
            rs.getLong("id"),
            rs.getString("username"),
            rs.getString("password_hash"),
            rs.getLong("created_at")
    );

    private final JdbcTemplate jdbc;

    public UserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 按登录名查用户。登录流程的第一步。
     */
    public Optional<User> findByUsername(String username) {
        List<User> list = jdbc.query(
                "SELECT id, username, password_hash, created_at FROM `user` WHERE username = ?",
                ROW_MAPPER,
                username
        );
        return list.stream().findFirst();
    }

    /**
     * 按 id 查用户。第 3 步 WebSocket 握手时，token 里只有 userId，
     * 要从这里把用户信息查回来。
     */
    public Optional<User> findById(long id) {
        List<User> list = jdbc.query(
                "SELECT id, username, password_hash, created_at FROM `user` WHERE id = ?",
                ROW_MAPPER,
                id
        );
        return list.stream().findFirst();
    }

    /**
     * 列出除自己以外的所有用户，GET /api/users 用。
     */
    public List<User> findAllExcept(long excludeUserId) {
        return jdbc.query(
                "SELECT id, username, password_hash, created_at FROM `user` WHERE id <> ? ORDER BY id",
                ROW_MAPPER,
                excludeUserId
        );
    }

    /**
     * 新增用户，返回数据库生成的自增 id。
     *
     * 为什么要 KeyHolder：AUTO_INCREMENT 的值是 MySQL 生成的，
     * insert 完必须问数据库“刚才那条的 id 是多少”，否则拿不到。
     * RETURN_GENERATED_KEYS 就是让驱动把生成的主键带回来。
     */
    public long insert(String username, String passwordHash, long createdAt) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO `user` (username, password_hash, created_at) VALUES (?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS
            );
            ps.setString(1, username);
            ps.setString(2, passwordHash);
            ps.setLong(3, createdAt);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("插入用户后没有拿到自增 id");
        }
        return key.longValue();
    }

    /** 用户名是否已存在，启动时创建演示账号前先查一下 */
    public boolean existsByUsername(String username) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM `user` WHERE username = ?",
                Integer.class,
                username
        );
        return count != null && count > 0;
    }
}