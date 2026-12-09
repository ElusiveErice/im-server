package com.fanr.imserver.web;

import org.springframework.http.HttpStatus;

/**
 * 业务异常。抛出它之后由 ApiExceptionHandler 统一转成 api.md 里约定的 JSON：
 * { "error": "UNAUTHORIZED", "message": "请先登录" }
 *
 * 为什么要有这个类：如果 Controller 里到处 return ResponseEntity.badRequest().body(Map.of(...))，
 * 十来个接口就会写出十几种不一致的错体。集中成一个异常 + 一个处理器，
 * 保证所有错误响应长一个样，前端只需要写一套解析。
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String error;

    public ApiException(HttpStatus status, String error, String message) {
        super(message);
        this.status = status;
        this.error = error;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getError() {
        return error;
    }

    /** 参数缺失或格式错 -> 400 BAD_REQUEST */
    public static ApiException badRequest(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "BAD_REQUEST", message);
    }

    /** 未登录/登录失效 -> 401 UNAUTHORIZED */
    public static ApiException unauthorized(String message) {
        return new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", message);
    }

    /** 不是会话参与者 -> 403 FORBIDDEN */
    public static ApiException forbidden(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", message);
    }
}