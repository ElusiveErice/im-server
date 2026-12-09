package com.fanr.imserver.bootstrap;

import com.fanr.imserver.auth.PasswordHasher;
import com.fanr.imserver.user.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * 启动时准备演示账号。
 *
 * 为什么 M0 不做注册接口：注册要处理用户名规则、验证码、防刷，全是产品问题，
 * 跟“学网络协议”无关。三个固定账号足够开两个浏览器窗口聊起来。
 *
 * ApplicationRunner 会在 Spring 容器启动完成、Web 服务已经监听端口之后执行一次。
 * 用 existsByUsername 做幂等：重启不会重复插入，也不会报唯一键冲突。
 */
@Component
public class DemoDataInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoDataInitializer.class);

    /** 演示账号，密码统一 123456 */
    private static final String[] DEMO_USERS = {"alice", "bob", "charlie"};
    private static final String DEMO_PASSWORD = "123456";

    private final UserRepository userRepository;
    private final PasswordHasher passwordHasher;

    public DemoDataInitializer(UserRepository userRepository, PasswordHasher passwordHasher) {
        this.userRepository = userRepository;
        this.passwordHasher = passwordHasher;
    }

    @Override
    public void run(ApplicationArguments args) {
        for (String username : DEMO_USERS) {
            if (userRepository.existsByUsername(username)) {
                continue;
            }
            // 每个账号单独 hash，盐不同，所以三条哈希串长得完全不一样——这就是 BCrypt 的随机盐
            String hash = passwordHasher.hash(DEMO_PASSWORD);
            long id = userRepository.insert(username, hash, System.currentTimeMillis());
            log.info("创建演示账号 {}，id={}，密码={}", username, id, DEMO_PASSWORD);
        }
    }
}