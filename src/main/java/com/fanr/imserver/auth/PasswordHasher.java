package com.fanr.imserver.auth;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * 密码哈希。
 *
 * 为什么不自己写个 MD5 或者简单加密：
 * 密码不能“可逆地”存。一旦数据库被拖走，攻击者拿 MD5 反查彩虹表几分钟就还原出大部分弱口令。
 *
 * BCrypt 的三个特点，刚好解决三个问题：
 * 1. 自带随机盐（salt 存进哈希串本身），同样的密码每次哈希结果都不同，彩虹表失效；
 *    哈希串形如 $2a$10$N9qo8uLOickgx2ZMRZoMye...，前 4 位是版本，接着是 cost，
 *    第 8 位起是 22 字符的盐，后面是 31 字符的摘要，加起来正好 60 字符——
 *    这就是建表时 password_hash 定成 CHAR(60) 的原因。
 * 2. 故意慢。cost=10 表示做 2^10 次迭代，一次校验大约 60~100ms，
 *    正常登录无感，但暴力破解的成本被放大了一千倍。
 * 3. 校验接口是 matches(明文, 哈希)，内部把盐取出来重新算一遍再比，不需要你保存盐。
 *
 * 注意：BCrypt 有 72 字节上限，超长密码会被截断。M0 不做处理，
 * 真要严谨可以在业务层限制密码长度 8~64。
 */
@Component
public class PasswordHasher {

    /** cost = 10，兼顾安全与登录速度；调大到 12 会让每次登录慢 4 倍 */
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(10);

    /** 注册/初始化账号时用：明文 -> 60 字符哈希 */
    public String hash(String rawPassword) {
        return encoder.encode(rawPassword);
    }

    /** 登录时用：明文与数据库里的哈希比对，内部常量时间比较，防时序攻击 */
    public boolean matches(String rawPassword, String storedHash) {
        return encoder.matches(rawPassword, storedHash);
    }
}