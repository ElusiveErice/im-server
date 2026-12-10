package com.fanr.imserver.web;

import com.fanr.imserver.auth.PasswordHasher;
import com.fanr.imserver.auth.TokenAuthInterceptor;
import com.fanr.imserver.auth.TokenService;
import com.fanr.imserver.user.User;
import com.fanr.imserver.user.UserRepository;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Optional;

/**
 * 登录接口：POST /api/login
 *
 * 契约见 docs/api.md 二（一）。成功返回 token + user，失败 400 或 401。
 *
 * 整个流程只有四步，值得记住：
 *   1. 校验参数（缺了直接 400，不要往下走）
 *   2. 按用户名查库
 *   3. 用 BCrypt 比对密码
 *   4. 签发 token 返回
 *
 * 两个安全细节写在这里，因为这是最容易忽略的地方：
 *   (1) “账号不存在”和“密码错误”必须返回完全一样的话，否则接口就成了用户名探测器；
 *   (2) 账号不存在时也要执行一次假的 BCrypt 比对，否则“查库就返回”比“比对失败”快几十毫秒，
 *       攻击者靠响应时间就能判断用户是否存在。这叫时序侧信道。
 */
@RestController
@RequestMapping("/api")
public class AuthController {

    /**
     * 一个真实的 BCrypt 哈希，但明文是启动时随机生成的 UUID，谁也不知道。
     * 账号不存在时拿它走一次 matches，把耗时拉平到和正常失败一致。
     *
     * 为什么不用写死的常量：手写的哈希串格式很可能不合法，
     * BCrypt 遇到非法格式会打一行警告然后立刻返回 false，等于没做计算，耗时又露馅了。
     * 启动时现算一个，格式必然正确，代价只是启动多花约 100ms。
     */
    private final String dummyHash;

    private final UserRepository userRepository;
    private final PasswordHasher passwordHasher;
    private final TokenService tokenService;

    public AuthController(UserRepository userRepository,
                          PasswordHasher passwordHasher,
                          TokenService tokenService) {
        this.userRepository = userRepository;
        this.passwordHasher = passwordHasher;
        this.tokenService = tokenService;
        this.dummyHash = passwordHasher.hash(java.util.UUID.randomUUID().toString());
    }

    @PostMapping("/login")
    public LoginResponse login(@RequestBody(required = false) LoginRequest request) {
        // 1. 参数校验。@RequestBody 用 required=false，
        //    这样请求体为空时能自己回 400，而不是让 Spring 抛一个 400 但格式不一致的错误。
        if (request == null || isBlank(request.username()) || isBlank(request.password())) {
            throw ApiException.badRequest("用户名和密码都不能为空");
        }

        String username = request.username().trim();

        // 2. 查库
        Optional<User> found = userRepository.findByUsername(username);

        // 3. 校验密码。注意两种情况走的是同一句错误信息
        if (found.isEmpty()) {
            passwordHasher.matches(request.password(), dummyHash);
            throw ApiException.unauthorized("用户名或密码错误");
        }
        User user = found.get();
        if (!passwordHasher.matches(request.password(), user.getPasswordHash())) {
            throw ApiException.unauthorized("用户名或密码错误");
        }

        // 4. 签发 token。token 里只有 userId，用户信息每次要用时再查库，
        //    这样改了昵称/密码，旧 token 的表现也可控。
        String token = tokenService.issue(user.getId());
        return new LoginResponse(token, UserView.from(user));
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /**
     * 续期：POST /api/refresh。契约见 docs/api.md 二（二）。
     *
     * 这个方法短得几乎不像一个接口，但它把三件事说清楚了：
     *
     * 1. 鉴权不在方法里做。能被调用到，说明拦截器已经验过 token 并把 userId 放进了 attribute，
     *    所以这里只管取用，不用再判 null——和 UserController.list 是同一个约定。
     * 2. 续期就是“再签一次”。没有 token 表、没有状态、没有过期时间的手工延长，
     *    只是用同一个 userId 调一次 issue()，于是拿到新的 expireAt 和新的签名。
     * 3. 旧 token 不会因此失效。服务端不记“哪些 token 被换掉了”，
     *    所以旧 token 会一直有效到它自己的 expireAt 为止。这是无状态的代价，
     *    真上线要靠黑名单或双 token 才治得了。
     */
    @PostMapping("/refresh")
    public RefreshResponse refresh(HttpServletRequest request) {
        long userId = (long) request.getAttribute(TokenAuthInterceptor.ATTR_USER_ID);
        return new RefreshResponse(tokenService.issue(userId));
    }

    /** 续期响应：只有新 token，用户名没变所以不必再回一遍 */
    public record RefreshResponse(String token) {
    }

    /** 请求体：{ "username": "alice", "password": "123456" } */
    public record LoginRequest(String username, String password) {
    }

    /** 响应体：{ "token": "...", "user": { ... } } */
    public record LoginResponse(String token, UserView user) {
    }

    /**
     * 对外暴露的用户视图。
     *
     * 为什么不直接返回 User 对象：User 里有 passwordHash 字段，
     * 直接序列化会把哈希发给客户端（虽然 BCrypt 不可逆，但没有必要外泄）。
     * 视图对象只挑该给的字段，这个习惯比加 @JsonIgnore 更不容易出错。
     */
    public record UserView(long id,
                           String username,
                           @JsonProperty("created_at") long createdAt) {

        public static UserView from(User user) {
            return new UserView(user.getId(), user.getUsername(), user.getCreatedAt());
        }
    }
}