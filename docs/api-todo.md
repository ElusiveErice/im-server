# 待实现接口的请求示例

`/api/messages` 尚未实现（`config/WebConfig.java` 里标注「后面第 7 步实现」），
所以这几条请求没有放进 `docs/api.http` —— 省得 HTTP Client 的语法解析对未完成的分节报警。

接口写完、`MessageController` 落地之后，把下面四段复制进 `docs/api.http` 末尾，
把 `http://127.0.0.1:3000` 换回 `{{host}}`、把 `<aliceToken>` 换回 `{{aliceToken}}` 即可。

约定回顾（详见 `docs/api.md`）：会话 id 由两个 userId 拼成，小的在前，`1:2` 合法、`2:1` 非法。

## 一、正常拉取

```http
### 拉 alice 与 bob 的会话历史
GET http://127.0.0.1:3000/api/messages?conversation_id=1:2&after_seq=0&limit=50
Authorization: Bearer <aliceToken>

> {%
    client.test("历史消息可读", function () {
        client.assert(response.status === 200, "期望 200，实际 " + response.status);
        client.assert(response.body.conversation_id === "1:2", "会话 id 应当原样返回");
    });
%}
```

## 二、断线重连补消息

`after_seq` 填客户端记住的 `last_seq`，服务端只返回比它大的消息。

```http
### 断线重连补消息
GET http://127.0.0.1:3000/api/messages?conversation_id=1:2&after_seq=5&limit=50
Authorization: Bearer <aliceToken>
```

## 三、非法会话 id

```http
### 反例：2:1 应当 400
GET http://127.0.0.1:3000/api/messages?conversation_id=2:1
Authorization: Bearer <aliceToken>

> {%
    client.test("非法会话 id 返回 400", function () {
        client.assert(response.status === 400, "期望 400，实际 " + response.status);
    });
%}
```

## 四、无权参与的会话

alice 去拉 bob 和 charlie 的 `2:3`，应当 403。

```http
### 反例：alice 拉 2:3 应当 403
GET http://127.0.0.1:3000/api/messages?conversation_id=2:3
Authorization: Bearer <aliceToken>

> {%
    client.test("非参与者返回 403", function () {
        client.assert(response.status === 403, "期望 403，实际 " + response.status);
        client.assert(response.body.error === "FORBIDDEN", "error 应当是 FORBIDDEN");
    });
%}
```
