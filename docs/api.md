# IM M0 接口文档

> 这份文档是服务端与客户端的契约。代码可以改、语言可以换（M0 用 Java，M1 换 Node），但这份约定不变。
> 任何字段增删，先改这里，再改代码。

## 一、通用约定

（一）基础信息

1. 服务地址：`http://127.0.0.1:3000`
2. 字符编码：UTF-8
3. 时间格式：毫秒时间戳（`1712345678901`），前后端都用 `long`
4. 请求体与响应体统一用 JSON，`Content-Type: application/json`

（二）认证

1. 登录成功后服务端返回 `token`，有效期 24 小时，可在过期前续期。
2. HTTP 接口把 token 放在请求头：`Authorization: Bearer <token>`。
3. WebSocket 因为浏览器不允许自定义请求头，token 放在查询参数：`/ws?token=<token>`。
4. token 无效或过期：HTTP 返回 401；WebSocket 握手阶段直接返回 401，连接建立不起来。
5. 续期方式：用还没过期的旧 token 调 `POST /api/refresh`，换一个新 token，有效期从换到的那一刻重新计 24 小时。不需要重新输密码。
6. token 的过期时间客户端可以自己算出来：token 是 `userId.expireAt.signature` 三段，按 `.` 切开取第二段就是毫秒时间戳（明文，不加密）。客户端据此在到期前 5 分钟自动续一次，用户不会察觉登录状态中断。
7. WebSocket 长连接建立之后，服务端**不会**因为 token 过期而断开它——那条连接上的收发不受 token 有效期约束。所以必须靠客户端主动续期，否则会出现"消息能收能发，但拉历史的 HTTP 请求全部 401"的割裂状态。
8. 已知取舍：token 一旦泄露就能无限续期，因为 M0 既不做吊销也不设续期总时长上限（见第五节）。

（三）会话 id

1. 一对一会话的 id 由两人的 userId 拼成，小的在前、大的在后，例如 `1:2`。
2. `2:1` 是非法写法，服务端会拒绝。这样保证一个会话只有一种 id。
3. 允许自己和自己聊（`3:3`），调试时开两个标签页登录同一账号即可。

（四）HTTP 错误响应格式

```json
{ "error": "UNAUTHORIZED", "message": "请先登录" }
```

`error` 是给程序判断用的枚举，`message` 是给人看的说明。前端不要解析 `message` 做逻辑。

## 二、HTTP 接口

（一）POST /api/login

1. 用途：用户名密码登录，换取 token。
2. 请求体：

```json
{ "username": "alice", "password": "123456" }
```

3. 成功响应（200）：

```json
{
  "token": "1.1712345678901.xxxxx",
  "user": { "id": 1, "username": "alice", "created_at": 1712345678901 }
}
```

4. 失败：400（参数缺失）、401（用户名或密码错误）。
5. 注意：账号不存在和密码错误返回同一句话，避免被用来探测"这个用户是否存在"。

（二）POST /api/refresh

1. 用途：用还没过期的 token 换一个新的，延长登录状态。
2. 请求头：需要 `Authorization: Bearer <旧token>`。
3. 请求体：无。
4. 成功响应（200）：

```json
{ "token": "1.1712345678901.xxxxx" }
```

5. 失败：401（旧 token 无效或已过期）。这时候没有别的补救办法，只能重新登录。
6. 说明：
   - 只返回 token，不返回 user——续期不会改变用户名，客户端本来就存着。
   - 旧 token 在被换掉之后仍然有效，直到它自己过期为止。服务端不维护"哪张 token 已被作废"的名单，这是无状态设计的代价。
   - 没有次数上限，续多少轮都行。

（三）GET /api/users

1. 用途：拿可聊天对象列表，顺带告诉前端谁在线。
2. 请求头：需要 `Authorization`。
3. 成功响应（200）：

```json
{
  "users": [
    { "id": 2, "username": "bob", "online": true },
    { "id": 3, "username": "charlie", "online": false }
  ]
}
```

4. 说明：不返回自己；`online` 来自服务端内存里的连接表，多端登录时只要有一端在线就是 `true`。

（四）GET /api/messages

1. 用途：拉取历史消息，也是断线重连后补齐消息的唯一入口。
2. 查询参数：

| 参数 | 必填 | 说明 |
| --- | --- | --- |
| conversation_id | 是 | 形如 `1:2` |
| after_seq | 否 | 只返回 seq 大于它的消息，默认 0 表示从最早开始 |
| limit | 否 | 一次最多几条，默认 50，上限 200 |

3. 成功响应（200）：

```json
{
  "conversation_id": "1:2",
  "messages": [
    {
      "id": 101,
      "conversation_id": "1:2",
      "sender_id": 1,
      "content": "在吗",
      "seq": 1,
      "client_msg_id": "e3b0c442-...",
      "created_at": 1712345678901
    }
  ],
  "last_seq": 1
}
```

4. 失败：400（id 格式错）、401（未登录）、403（不是这个会话的参与者）。
5. 关键点：客户端只需记住 `last_seq`，重连时用 `after_seq=last_seq` 再要一次，就能拿到断线期间的全部消息，不需要服务端记住"你漏了哪些"。

## 三、WebSocket 协议

（一）连接

1. 地址：`ws://127.0.0.1:3000/ws?token=<token>`
2. token 校验发生在**握手阶段**：无效或缺失时服务端直接回 401，连接建立不起来（客户端看到的是“WebSocket connection failed”，不是连上之后收到一条错误消息）。
3. 握手成功后，服务端立即下发一条 `welcome`。
4. `welcome.online` 是当前所有在线用户的 id，**包含自己**。
5. 客户端每 20 秒发一次 `ping`；服务端 60 秒内没收到任何帧，判定连接已死并主动断开。
6. 断开的方式是发一个关闭帧，`code=4000`、`reason=心跳超时`。4000~4999 是留给应用自定义的区间，浏览器能读到这两个值。
7. 只处理文本帧（JSON）。M0 不支持二进制帧，收到会被忽略。
8. 服务端配置项在 `application.yml` 的 `im.ws` 下：`idle-timeout-seconds`（默认 60）、`sweep-interval-ms`（默认 15000，巡检间隔，不是超时精度）。

（二）客户端 → 服务端

1. 发消息 `send`

```json
{
  "type": "send",
  "client_msg_id": "e3b0c442-...",
  "conversation_id": "1:2",
  "content": "在吗"
}
```

`client_msg_id` 由客户端生成（UUID），用于幂等去重：没收到 ack 时重发，服务端靠它认出"这条我存过了"。

2. 心跳 `ping`

```json
{ "type": "ping", "nonce": "1712345678901" }
```

`nonce` 由客户端生成，服务端在 `pong` 里原样带回。它让你能把“我发的那一次”和“回来的那一次”对上——连发三次 ping 都没收到对应 nonce 的 pong，就说明链路已经不健康，可以主动重连，不用等 TCP 自己超时（那可能是几分钟）。

3. 信封约定（所有帧都遵守）

每个帧都是一个 JSON 对象，必须带 `type` 字段，`type` 决定这帧是什么。这条规则带来三个后果：

- 加新消息类型不用改协议版本，客户端遇到不认识的 `type` 忽略或报错即可
- 服务端遇到不认识的 `type` 回 `error` + `BAD_REQUEST`，不猜测、不兼容处理
- 帧不是合法 JSON、是 JSON 但不是对象、或者缺 `type`，同样回 `error` + `BAD_REQUEST`

`send` 的完整处理（落库、分配 seq）已在第 5 步实现；把消息实时推给接收方（`message` 帧）在第 6 步实现。

服务端按以下顺序校验，任一条不满足就回 `error`（自带 `client_msg_id`，客户端能定位到是哪条）：

1. `conversation_id` 格式合法——`数字:数字`，且小的在前。写成 `2:1` 回 `BAD_REQUEST`
2. 发送者必须是会话的参与者。alice 发 `1:3` 回 `FORBIDDEN`
3. `client_msg_id` 不能为空，`content` 不能为空
4. `content` 不超过 2000 个字符，超了回 `TOO_LONG`
5. `client_msg_id` 在这条会话里没出现过。出现过就直接返回已有那条消息，`duplicate=true`，不重复入库

前两条通过后，服务端才开始碰数据库。所以一条非法消息不会在库表里留下任何痕迹。

（三）服务端 → 客户端

1. `welcome`：连接建立后的第一条，告诉客户端"你是谁、现在谁在线"

```json
{
  "type": "welcome",
  "user": { "id": 1, "username": "alice" },
  "online": [1, 2],
  "server_time": 1712345678901
}
```

2. `ack`：对 `send` 的确认，带回服务端分配的 seq

```json
{
  "type": "ack",
  "client_msg_id": "e3b0c442-...",
  "message": { "...": "完整的消息对象，字段同 /api/messages" },
  "duplicate": false
}
```

`duplicate=true` 表示这是重发命中幂等索引，消息没有重复入库。

3. `message`：别人发来的新消息

```json
{ "type": "message", "message": { "...": "完整消息对象" } }
```

4. `presence`：上下线通知

```json
{ "type": "presence", "user_id": 2, "username": "bob", "online": true }
```

5. `pong`：对 `ping` 的应答，`nonce` 原样带回

```json
{ "type": "pong", "nonce": "1712345678901", "server_time": 1712345678901 }
```

6. `error`：出错

```json
{ "type": "error", "error": "TOO_LONG", "message": "一条消息最多 2000 个字", "client_msg_id": "..." }
```

带 `client_msg_id` 表示是对某次 `send` 的否定，客户端应把对应气泡标成失败。

（四）错误码

| 错误码 | 含义 | 客户端该怎么处理 |
| --- | --- | --- |
| BAD_REQUEST | 帧结构不合法、`type` 未知、参数缺失或格式错 | 记日志，不要重试 |
| NOT_FOUND | 请求的路径不存在（含静态资源） | 检查地址，不要重试 |
| UNAUTHORIZED | token 无效或过期 | 先尝试 `POST /api/refresh` 续期，失败再退回登录页 |
| FORBIDDEN | 不是该会话参与者 | 记日志 |
| TOO_LONG | 消息超过 2000 字 | 提示用户缩短 |
| INTERNAL | 服务端异常 | 可重试一次 |

## 四、一条消息的完整时序

（一）正常发送

1. 客户端本地先画出气泡，状态"发送中"，生成 `client_msg_id`。
2. 客户端通过 WebSocket 发 `send`。
3. 服务端校验参数 → 分配 seq → 写入数据库 → 回 `ack`。
4. 服务端把 `message` 推给接收方的所有在线连接。
5. 客户端收到 `ack`，把气泡改成"已发送"，记录 `last_seq`。
6. 接收方收到 `message`，合并进列表并渲染。

（二）接收方不在线

1. 服务端照样落库，`hub.sendTo` 发现没有连接，什么都不做。
2. 接收方下次连上，先收到 `welcome`，再调 `GET /api/messages?after_seq=<本地last_seq>` 补齐。

（三）发送方断线

1. 客户端在超时时间（8 秒）内没收到 `ack`，标记为失败。
2. 重连成功后，用同一个 `client_msg_id` 重发。
3. 服务端命中幂等索引，直接把上次的结果回一遍，库里不会多出一条。

## 五、M0 明确不做的事

1. 群聊、图片、语音、文件。
2. 已读回执、撤回、消息编辑。
3. 离线推送（APNs、FCM、厂商通道）。
4. 多机部署与跨机消息路由。
5. 端到端加密。
6. 注册接口（演示账号在服务端首次启动时自动创建）。
7. token 吊销、黑名单、续期总时长上限。M0 只有"24 小时有效期 + 客户端主动续期"这一层保护，token 泄露即可长期占用。