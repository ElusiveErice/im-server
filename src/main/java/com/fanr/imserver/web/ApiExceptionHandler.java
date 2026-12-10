package com.fanr.imserver.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 全局异常处理。
 *
 * @RestControllerAdvice 的作用：任何 Controller 抛出来的异常都会先到这里，
 * 由这里决定响应码和响应体，Controller 里就不用写 try/catch。
 *
 * 三条约定（和 api.md 对齐）：
 *   1. 业务异常 ApiException -> 用它自己带的 status 和 error 码；
 *   2. 其它未预料异常 -> 500 + INTERNAL，并且日志里打全栈，方便排查；
 *   3. 响应体永远只有 error 和 message 两个字段，前端解析逻辑唯一。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> handleApiException(ApiException e) {
        return ResponseEntity.status(e.getStatus()).body(body(e.getError(), e.getMessage()));
    }

    /**
     * 请求体不是合法 JSON（少个引号、多了个逗号、类型不对）时，Spring 抛的是
     * HttpMessageNotReadableException。这属于客户端问题，应该回 400，
     * 不能掉进下面的兜底分支变成 500。
     */
    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleBadJson(Exception e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(body("BAD_REQUEST", "请求体不是合法的 JSON"));
    }

    /**
     * 请求的路径不存在。
     *
     * Spring Boot 3.2 之后，"静态资源找不到"不再静默返回 404，而是抛 NoResourceFoundException。
     * 如果不单独处理，它会掉进下面的兜底分支变成 500——客户端会以为服务端故障去重试，
     * 实际是它自己写错了地址。这就是之前 favicon.ico 和 Chrome DevTools 探测
     * （/.well-known/appspecific/com.chrome.devtools.json）打出整页堆栈的原因。
     *
     * 用 debug 级别记一行就够：这类请求大多来自浏览器自动探测或写错地址，
     * 不是需要告警的问题，但排查 404 时又能看到到底请求了什么。
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNotFound(NoResourceFoundException e) {
        log.debug("路径不存在：{}", e.getResourcePath());
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(body("NOT_FOUND", "路径不存在"));
    }

    /**
     * 缺少必填参数，或者参数类型不对。
     *
     * 这是第 7 步引出来的问题：`@RequestParam("conversation_id")` 没写 required=false，
     * 调用方漏了这个参数时，Spring 抛 MissingServletRequestParameterException。
     * 不单独处理就会掉进兜底分支变成 500——但这件事的责任在调用方，是 400。
     *
     * 这里一并处理 MethodArgumentTypeMismatchException（比如把 `limit` 声明成 int 而不是 String，
     * 传了 abc 时的错）。虽然当前 Controller 全收 String 自己解析，但以后写新接口很容易踩，
     * 提前把这条路修平。
     *
     * 注意异常信息里可能出现参数名，那是调用方自己传的，不涉及内部结构，可以直接带出去。
     */
    @ExceptionHandler({
            org.springframework.web.bind.MissingServletRequestParameterException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class
    })
    public ResponseEntity<Map<String, Object>> handleBadParameter(Exception e) {
        String message;
        if (e instanceof org.springframework.web.bind.MissingServletRequestParameterException missing) {
            message = "缺少必填参数：" + missing.getParameterName();
        } else {
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException mismatch =
                    (org.springframework.web.method.annotation.MethodArgumentTypeMismatchException) e;
            message = "参数类型不对：" + mismatch.getName();
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(body("BAD_REQUEST", message));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(Exception e) {
        // 用户看到的是一句笼统的话，具体堆栈只留在服务端日志里，避免泄露内部结构
        log.error("未处理的异常", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(body("INTERNAL", "服务端开小差了"));
    }

    private Map<String, Object> body(String error, String message) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("error", error);
        map.put("message", message);
        return map;
    }
}