# 验收与测试

M0 没有单元测试，全部靠端到端验证。这不是偷懒——这套东西的价值八成在"帧真的发出去、真的收到、断线真的补回来"，而这些单测一个都测不到。代价是改一处就得重跑一遍，所以有了下面这套脚本。

## 一、自动验收（首选）

```powershell
node scripts\smoke-test.mjs                          # 打 127.0.0.1:3000
node scripts\smoke-test.mjs http://127.0.0.1:3001    # 换实例
```

单文件、零依赖，只用 Node 自带的 `fetch` 和 `WebSocket`，不需要 `npm install`。

它做九节共 47 项检查：

| 节 | 验的是什么 |
| --- | --- |
| 一、健康检查与登录 | 服务活着；三个演示账号能登；token 是三段式；错密码回 401 |
| 二、HTTP 鉴权 | 无 token / 伪造 token 被拒；用户列表不含自己、带 online；refresh 换新 token 且旧 token 在自身到期前仍可用 |
| 三、WebSocket 握手 | 合法 token 能连上并收到 welcome；伪造 token 在握手阶段被拒 |
| 四、心跳 | ping 回 pong，nonce 原样带回，带 server_time |
| 五、信封校验 | 非 JSON、JSON 数组、缺 type、未知 type 都回 BAD_REQUEST |
| 六、发消息与推送 | ack 字段齐全、seq 递增、对方实时收到推送、重发命中幂等 |
| 七、发消息反例 | 会话 id 乱序 / 发进别人的会话 / 空内容 / 超长 / 缺 client_msg_id |
| 八、拉历史与分页 | after_seq 过滤、limit 截断、has_more、非参与者 403、参数缺失回 400 不是 500 |
| 九、上下线通知 | 对方重连时收到 presence online=true |

**退出码 0 表示全过**，可以直接接进 CI。

固定使用 `2:3`（bob ↔ charlie）这段会话，不会打扰 alice 和 bob 的聊天记录。

### 清理脚本写入的数据

```sql
DELETE FROM message WHERE conversation_id = '2:3';
DELETE FROM conversation WHERE id = '2:3';
```

## 二、手工调接口（IDEA）

`docs/api.http` 里 19 条请求，按顺序执行：先跑"登录 alice / 登录 bob"把 token 存进会话变量，后面的请求会自动带上。

适合改完某个分支后只验那一条，比跑全量脚本快。

## 三、浏览器手工验收

两个窗口（一个普通、一个隐身）分别登录 alice 和 bob，然后按这个顺序走：

| # | 操作 | 预期 |
| --- | --- | --- |
| 1 | alice 登录 | 右上角绿点，显示"已连接" |
| 2 | alice 点开 bob 的会话 | 历史消息按时间顺序出现 |
| 3 | alice 发一条消息 | 立刻上屏，输入框清空 |
| 4 | 看 bob 窗口 | 消息自动出现，不用刷新；bob 侧不是自己发的不回显 |
| 5 | bob 回一条 | alice 侧自动出现 |
| 6 | alice 刷新页面 | 自动登录，历史全在 |
| 7 | 关掉 bob 窗口 | alice 侧 bob 变灰点 |
| 8 | 重开 bob | alice 侧 bob 变绿点 |
| 9 | 断网 10 秒再恢复 | 客户端按 1s→2s→4s 退避重连，恢复后补齐断网期间的消息 |
| 10 | DevTools 里删掉 localStorage 的 token 再刷新 | 回到登录框 |

`ws-debug.html` 是另一个页面，只干一件事：把收发的每一帧原样打出来。协议层面看不懂的时候用它。

## 四、并发压测

验证"seq 不重不漏"必须并发。这个脚本直接连 WebSocket，用 5 个线程各发 5 条，然后查库对账。

```powershell
$env:JAVA_HOME = 'E:\Java\jdk-21.0.2+13'
# 先起一个独立实例，避免和正在用的 3000 打架
Start-Process -FilePath ".\mvnw.cmd" -ArgumentList "spring-boot:run","-Dspring-boot.run.arguments=--server.port=3001" `
    -RedirectStandardOutput p9.log -RedirectStandardError p9.err.log -NoNewWindow
```

等约 35 秒服务起来后，登录 alice、连 5 条 WebSocket、每条各发 5 条消息（`client_msg_id` 必须各不相同），全部收到 ack 后查库：

```sql
SELECT COUNT(*) AS total, MIN(seq), MAX(seq), COUNT(DISTINCT seq) AS distinct_seq
FROM message WHERE conversation_id = '1:2';
```

预期：`total = 25`、`MIN = 1`、`MAX = 25`、`distinct_seq = 25`。

**如果出现空洞或重复，先看 `docs/database.md` 里"seq 分配与死锁"那一节**——这个场景曾经真的丢过 3 条消息，根因是建会话和分配 seq 挤在同一个事务里，两层锁互相升级被判死锁。

## 五、这套测试的盲区

1. 没测多实例。`ConnectionRegistry` 是进程内内存，多开实例必然"在线状态不通"。这是 M0 的已知边界，不是 bug。
2. 没测长时间稳定性。跑满 24 小时看有没有内存泄漏、连接泄漏，M0 没做。
3. 没测恶意输入。比如超大帧、超多连接。Tomcat 有默认上限兜着，但没专门验证。