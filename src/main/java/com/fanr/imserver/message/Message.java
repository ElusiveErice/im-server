package com.fanr.imserver.message;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 一条消息，和 message 表一一对应，同时也是协议里的消息对象。
 *
 * 用 record：消息一旦落库就不该再改，字段公开、不可变。
 *
 * 为什么字段上挂 @JsonProperty：数据库列名和 JSON 字段都是 snake_case（conversation_id），
 * Java 习惯是 camelCase。两种风格在边界上转换一次，比全项目统一成某一种更省事——
 * 数据库那边由 docs/schema.sql 定，协议那边由 docs/api.md 定，代码跟着两边走。
 *
 * 注意 clientMsgId 也在返回体里：客户端靠它把 ack 对上自己发出去的那条消息，
 * 少了这个字段，界面上就不知道该把哪个气泡从"发送中"改成"已发送"。
 */
public record Message(long id,
                      @JsonProperty("conversation_id") String conversationId,
                      @JsonProperty("sender_id") long senderId,
                      String content,
                      long seq,
                      @JsonProperty("client_msg_id") String clientMsgId,
                      @JsonProperty("created_at") long createdAt) {
}