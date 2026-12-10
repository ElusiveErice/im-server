# im-server · M0

一个自己从零写的即时聊天服务端 + 网页客户端。目的是把"长连接、消息可靠、断线重连"这几件事真正搞明白，而不是调一个 SDK。

M1 会再用 Node 写一版做对照，所以这个仓库里的每个技术选择都是为了"能看懂"而不是"最省事"。

## 现在能做什么

- 登录（演示账号自动创建）、token 续期
- 一对一聊天，浏览器里两个窗口就能聊
- 消息落库，每段会话内 `seq` 严格递增、不重不漏
- 实时推送：对方在线时立刻收到；多端登录时自己其他设备同步
- 断线重连后按 `last_seq` 补拉，一条不丢
- 幂等发送：重发同一个 `client_msg_id` 不会产生第二条消息
- 心跳保活，服务端主动断开死连接（关闭码 `4000`）
- 上下线通知（`presence`）

## 技术栈

| 部分 | 选型 | 为什么不选另一个 |
| --- | --- | --- |
| 语言 | Java 21 | 用户熟悉的语言，学习成本最低 |
| 框架 | Spring Boot 3.5 | 生态完整，出问题能搜到答案 |
| WebSocket | 原生 `WebSocketHandler` | 不用 STOMP：M0 的目的是手写协议，用 STOMP 就看不到帧长什么样了 |
| 数据库 | MySQL 8 + `JdbcTemplate` | 不用 ORM：`SELECT ... FOR UPDATE` 的意图必须一眼可见 |
| 前端 | 单文件原生 JS | 不用框架：M0 的重点不在前端工程化 |

## 快速开始

（一）准备

1. JDK 21
2. MySQL 8，建库建账号：

```sql
CREATE DATABASE im_m0 CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER 'im'@'localhost' IDENTIFIED BY 'im123456';
GRANT ALL PRIVILEGES ON im_m0.* TO 'im'@'localhost';
FLUSH PRIVILEGES;
```

3. 建表：执行 `docs/schema.sql`（可重复执行）
4. 在项目根目录新建 `application-local.yml`（这个文件不进仓库），填两样东西：

```yaml
spring:
  datasource:
    password: im123456

im:
  auth:
    # 必填。留空服务会拒绝启动，因为默认密钥一旦公开就等于把伪造 token 的方法一起发出去了
    # 生成一串：[Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(48))
    secret: '换成你自己生成的一长串随机字符'
```

（二）启动

两种启动方式，按用途选：

```powershell
.\start.ps1                 # 开发用：跑 mvnw spring-boot:run，改代码重启就生效，约 30 秒
.\start-lan.ps1             # 当服务用：跑打包好的 jar，约 2 秒，不依赖 IDEA
```

`start-lan.ps1` 需要先打包一次：`.\mvnw.cmd clean package -DskipTests`。它启动时会把局域网地址打印出来，手机连同一个 WiFi 就能访问。具体见 `docs/deploy.md`。

也可以在 IDEA 里直接运行 `ImServerApplication`，但那样关掉 IDEA 服务就停了。

想要"双击就能用、不用敲命令"的版本（自带你自己的 JRE、托盘常驻、桌面快捷方式）：

```powershell
.\pack-desktop.ps1
```

打完会生成 `dist\IM Server\IM Server.exe` 并在桌面建快捷方式，细节见 `docs/deploy.md` 第十三节。

（三）打开客户端

浏览器访问 `http://127.0.0.1:3000/`，用 `alice` / `bob` / `charlie`（密码都是 `123456`）登录。

**开两个窗口测两个账号**：一个普通窗口、一个隐身窗口。别用同一浏览器的两个标签页，它们共用 `localStorage`，登录态会互相覆盖。

（四）验证它真的能用

```powershell
node scripts\smoke-test.mjs http://127.0.0.1:3000
```

47 项端到端检查，覆盖登录、鉴权、握手、心跳、信封、发消息、幂等、推送、补拉、分页、权限、错误码。全过就算跑通了。

## 目录结构

```
src/main/java/com/fanr/imserver/
├── ImServerApplication.java     启动类
├── auth/                        密码哈希、token 签发校验、HTTP 拦截器
├── user/                        用户表读写
├── message/                     消息：会话 id、落库、seq 分配、拉历史
├── ws/                          WebSocket：握手、连接表、心跳、帧分发、推送
├── web/                         HTTP 接口与统一异常处理
├── config/                      拦截器注册
├── desktop/                     桌面模式：托盘图标、单实例检测、日志位置
└── bootstrap/                   演示账号初始化

src/main/resources/
├── static/index.html            网页客户端（单文件，无依赖）
├── static/ws-debug.html         纯协议调试页
└── application.yml              主配置

docs/
├── api.md                       接口与协议契约（改代码前先读它）
├── api.http                     IDEA HTTP Client 可执行请求（带断言）
├── schema.sql                   建表脚本
├── database.md                  表结构、索引、seq 分配与并发锁
├── client.md                    客户端说明与调试方法
├── reading-guide.md             代码阅读路线（13 站 + 自测题 + 实验）
└── testing.md                   验收清单与压测方法

scripts/
└── smoke-test.mjs               端到端自动验收
```

## 九步进度

| 步 | 内容 | 状态 |
| --- | --- | --- |
| 1 | 搭骨架：Maven、配置分层、ping 接口 | 完成 |
| 2 | 用户与登录：BCrypt、自签 token、拦截器、演示数据 | 完成 |
| 3 | WebSocket 握手：token 校验在握手阶段、连接登记 | 完成 |
| 4 | 协议信封与心跳：`type` 分发、ping/pong、超时踢人 | 完成 |
| 5 | 消息落库与 seq：`FOR UPDATE` 分配、幂等索引 | 完成 |
| 6 | 实时投递：推给双方所有连接、上下线广播 | 完成 |
| 7 | 断线补拉：`GET /api/messages` 增量拉取 | 完成 |
| 8 | 网页客户端：连接、补拉、发送重试、按 seq 去重 | 完成 |
| 9 | 收尾：README、一键启动、自动验收 | 完成 |

## 已知边界

这些不是遗漏，是 M0 刻意划的范围：

1. 单机部署。在线连接表在内存里，多实例之间不共享——消息走库是通的，但"谁在线"各算各的。
2. 不做群聊、图片、语音、文件。
3. 不做已读回执、撤回、消息编辑。
4. 不做离线推送（APNs / FCM）。
5. 不做注册接口，演示账号在首次启动时自动创建。
6. token 无法吊销，只能等过期；续期没有总时长上限。
7. 历史消息一次最多拉 200 条，客户端不做向上滚动加载。

## 下一步

M1：用 Node 重写一版，重点对照三件事——事件循环模型下的并发、ORM 与手写 SQL 的差异、框架内置的 WebSocket 抽象带来了什么、又藏起了什么。