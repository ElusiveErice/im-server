package com.fanr.imserver.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Optional;

/**
 * 自签名 token。
 *
 * token 长这样：1.1712345678901.Kx2m... （userId.过期时间.HMAC签名）
 * 和 api.md 里 `1.1712345678901.xxxxx` 的格式对应。
 *
 * 为什么不用 JWT 库：
 * JWT 就是“base64(header).base64(payload).签名”三段，我们只需要 userId 和过期时间，
 * 用不上 header 里的算法声明。手写一遍能看清“签名到底在防什么”：
 *
 *   签名 = HMAC-SHA256(userId + "." + 过期时间, 服务端密钥)
 *
 * 服务端不存 token（不占内存、不需要 Redis），校验时自己重算一遍签名去比。
 * 任何人改了 token 里的 userId，签名就对不上——这就是"防篡改"。
 *
 * 但要清楚它防不了什么：token 一旦泄露，别人照样能用，所以 M0 明确不做端到端加密、
 * 也不做强制下线，真上线还要加「黑名单」或「短 token + 刷新 token」。
 */
@Component
public class TokenService {

    /** 服务端密钥，改了这个值所有已发的 token 立刻失效 */
    private final byte[] secret;

    /** 有效期，秒。默认 24 小时 */
    private final long ttlSeconds;

    public TokenService(
            @Value("${im.auth.secret:}") String secret,
            @Value("${im.auth.ttl-seconds:86400}") long ttlSeconds) {

        // 没配密钥就直接拒绝启动，不要"给个默认值凑合用"。
        //
        // 这是有意选择的失败方式。如果配置错了却照常启动，服务看起来一切正常，
        // 而实际上所有用户都在用一个公开可查的密钥签名——这种错误没有报错、
        // 没有日志，只有被别人冒用身份时才会暴露。宁可起不来。
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("""
                    im.auth.secret 没有配置，服务拒绝启动。
                    这是有意的：token 的签名密钥一旦是"人尽皆知的默认值"，
                    任何人都能离线伪造出合法 token 冒充任意用户。

                    本地开发：在 application-local.yml 里加
                        im:
                          auth:
                            secret: <一长串随机字符>
                    部署环境：设置环境变量 IM_AUTH_SECRET

                    生成密钥：
                        openssl rand -base64 48
                    """);
        }

        // HMAC-SHA256 的密钥短了容易被暴力猜。48 字节的随机串 base64 之后是 64 个字符，
        // 这里卡 32 个字符作为下限，够用又不至于让人为随便凑。
        if (secret.length() < 32) {
            throw new IllegalStateException(
                    "im.auth.secret 太短（" + secret.length() + " 个字符），至少 32 个。"
                            + "用 openssl rand -base64 48 生成一串再填。");
        }

        this.secret = secret.getBytes(StandardCharsets.UTF_8);
        this.ttlSeconds = ttlSeconds;
    }

    /**
     * 签发 token。
     *
     * @param userId 用户 id
     * @return 形如 1.1712345678901.xxxxx 的字符串
     */
    public String issue(long userId) {
        long expireAt = System.currentTimeMillis() + ttlSeconds * 1000L;
        String payload = userId + "." + expireAt;
        return payload + "." + sign(payload);
    }

    /**
     * 校验 token。
     *
     * 返回 Optional.empty() 表示无效（格式错 / 签名错 / 已过期），
     * 调用方不需要区分具体原因——对客户端统一回 401 即可，
     * 区分太多反而给攻击者提供信息。
     *
     * @param token 客户端带来的 token
     * @return 有效时返回 userId
     */
    public Optional<Long> verify(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return Optional.empty();
        }

        long userId;
        long expireAt;
        try {
            userId = Long.parseLong(parts[0]);
            expireAt = Long.parseLong(parts[1]);
        } catch (NumberFormatException e) {
            return Optional.empty();
        }

        // 1) 先验签名，再验过期。顺序不能反：
        //    过期时间是明文，先验过期等于允许攻击者拿任意 userId 试探。
        String expected = sign(parts[0] + "." + parts[1]);
        // 常量时间比较，避免通过响应时间差逐字节猜签名
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                parts[2].getBytes(StandardCharsets.UTF_8))) {
            return Optional.empty();
        }

        // 2) 再验过期
        if (System.currentTimeMillis() > expireAt) {
            return Optional.empty();
        }

        return Optional.of(userId);
    }

    /** HMAC-SHA256，输出 base64url（去掉 +/ 和 =，方便放进 URL 和查询参数） */
    private String sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            byte[] raw = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        } catch (Exception e) {
            // 算法不存在或密钥非法，属于配置错误，直接抛出让启动失败
            throw new IllegalStateException("token 签名失败", e);
        }
    }
}