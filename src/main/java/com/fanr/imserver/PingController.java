package com.fanr.imserver;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 第一步只放一个探活接口，用来确认三件事都通了：
 * 端口、Spring MVC、JSON/文本输出。
 *
 * 后面的接口都会挂在 /api 下面，所以这里也统一加前缀。
 */
@RestController
public class PingController {

    @GetMapping("/api/ping")
    public String ping() {
        return "pong";
    }
}