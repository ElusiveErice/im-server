package com.fanr.imserver;

import com.fanr.imserver.desktop.DesktopMode;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.Map;

/**
 * 应用入口。
 *
 * 之前没有数据源，这里临时写了 exclude = DataSourceAutoConfiguration.class 跳过数据库自动配置。
 * 现在 im_m0 已建好、application.yml 里的 datasource 已启用，所以把 exclude 去掉，
 * 让 Spring Boot 正常创建 DataSource（HikariCP 连接池）。
 *
 * 打包版（双击 exe）会带 -Dim.desktop=true 进来，走"托盘常驻"那条路；
 * 开发时用 IDEA 或 mvnw 启动不传这个，行为和以前完全一样，控制台看日志。
 */
@SpringBootApplication
public class ImServerApplication {

    public static void main(String[] args) {
        boolean desktop = DesktopMode.requested(args);

        // 双击第二次时不要起第二个进程：端口会冲突，用户还会看到一串报错。
        // 判断依据是 /api/ping 真的回了 pong，而不是"端口能连上"。
        if (desktop && DesktopMode.alreadyRunning()) {
            DesktopMode.openBrowser();
            return;
        }

        SpringApplication app = new SpringApplication(ImServerApplication.class);
        if (desktop) {
            // 打包版没有控制台窗口，日志必须落文件，否则启动失败时用户什么都看不到
            app.setDefaultProperties(Map.of(
                    "logging.file.name", DesktopMode.logFile().toString()));
            // Spring Boot 默认把 JVM 设成 headless，那样托盘图标和错误弹窗都建不出来
            app.setHeadless(false);
        }

        ConfigurableApplicationContext context;
        try {
            context = app.run(args);
        } catch (Throwable error) {
            // 控制台版照常把异常抛出去；桌面版先弹个说人话的对话框再抛
            if (desktop) {
                DesktopMode.reportStartupFailure(error);
            }
            throw error;
        }

        if (desktop) {
            DesktopMode.install(context);
        }
    }

}