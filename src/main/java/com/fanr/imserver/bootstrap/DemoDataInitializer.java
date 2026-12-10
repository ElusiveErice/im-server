package com.fanr.imserver.bootstrap;

import com.fanr.imserver.auth.PasswordHasher;
import com.fanr.imserver.user.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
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
 *
 * 但演示账号密码是 123456，公开出去等于三个后门，所以给了开关 im.demo.enabled。
 * 本地默认开，只要能被别人访问就必须关（见 docs/deploy.md）。
 */
@Component
public class DemoDataInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoDataInitializer.class);

    /** 演示账号，密码统一 123456 */
    private static final String[] DEMO_USERS = {"alice", "bob", "charlie"};
    private static final String DEMO_PASSWORD = "123456";

    private final UserRepository userRepository;
    private final PasswordHasher passwordHasher;

    /**
     * 开关做成字段 + 提前返回，而不是用 @ConditionalOnProperty 让整个 Bean 不创建。
     *
     * 两种写法效果一样，差别在排查问题时的体验：
     * 条件注解会让这个类彻底消失，日志里干干净净，你分不清是"开关生效了"
     * 还是"这段代码根本没跑/被改坏了"。留在这里至少能打一行"已关闭"，
     * 上线时看一眼日志就知道状态。
     */
    private final boolean demoEnabled;

    public DemoDataInitializer(UserRepository userRepository,
                               PasswordHasher passwordHasher,
                               @Value("${im.demo.enabled:true}") boolean demoEnabled) {
        this.userRepository = userRepository;
        this.passwordHasher = passwordHasher;
        this.demoEnabled = demoEnabled;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!demoEnabled) {
            log.info("演示账号已关闭（im.demo.enabled=false），本次不创建 alice/bob/charlie。"
                    + "注意：已经存在的账号不会被删除，要清掉看 docs/deploy.md 的 SQL。");
            return;
        }

        for (String username : DEMO_USERS) {
            if (userRepository.existsByUsername(username)) {
                continue;
            }
            // 每个账号单独 hash，盐不同，所以三条哈希串长得完全不一样——这就是 BCrypt 的随机盐
            String hash = passwordHasher.hash(DEMO_PASSWORD);
            long id = userRepository.insert(username, hash, System.currentTimeMillis());
            log.info("创建演示账号 {}，id={}，密码={}", username, id, DEMO_PASSWORD);
        }

        log.warn("演示账号是开启状态（密码 123456）。这个服务如果能让别人访问，请设 IM_DEMO_ENABLED=false");
    }
}