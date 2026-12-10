package com.fanr.imserver.web;

import com.fanr.imserver.auth.TokenAuthInterceptor;
import com.fanr.imserver.message.MessageService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 拉历史消息：GET /api/messages?conversation_id=1:2&after_seq=0&limit=50
 *
 * 契约见 docs/api.md 二（四）。
 *
 * 这个接口看起来只是"查一张表"，但它是整个断线补拉机制的地基：
 *
 * WebSocket 那条路是"尽力而为"——对方离线、写 socket 失败、服务端重启，
 * 任何一环都可能让某条消息没送到。而这条 HTTP 路径是"一定能拿到"：
 * 消息在库里，seq 是连续的，客户端记住 last_seq 就能精确地要到缺的那段。
 *
 * 所以客户端连上之后的正确顺序是：
 *   收到 welcome -> 用本地 last_seq 调这个接口补齐 -> 才开始处理 socket 上的实时帧
 *
 * 顺序反了会出问题：如果先处理实时帧、后补历史，补回来的历史里会包含
 * 已经在界面上出现过的消息（因为实时帧比补拉请求跑得快），界面就会出现重复气泡。
 * 客户端按 seq 去重也能兜住，但正确的顺序能从源头避免。
 */
@RestController
@RequestMapping("/api")
public class MessageController {

    private final MessageService messageService;

    public MessageController(MessageService messageService) {
        this.messageService = messageService;
    }

    @GetMapping("/messages")
    public Map<String, Object> list(
            HttpServletRequest request,
            @RequestParam("conversation_id") String conversationId,
            // 三个参数都收 String，由 MessageService 统一校验。
            // 理由写在那边的 parseNonNegativeLong 上：为了保持错体格式只有一种。
            @RequestParam(value = "after_seq", required = false) String afterSeq,
            @RequestParam(value = "limit", required = false) String limit) {

        long userId = (long) request.getAttribute(TokenAuthInterceptor.ATTR_USER_ID);

        MessageService.History history = messageService.list(userId, conversationId, afterSeq, limit);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("conversation_id", history.conversation().value());
        body.put("messages", history.messages());
        body.put("last_seq", history.lastSeq());
        body.put("has_more", history.hasMore());
        return body;
    }
}