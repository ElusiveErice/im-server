# im_m0 数据库说明

> 本文记录开发环境的数据库连接信息与表结构约定。改表结构时，先改 `docs/schema.sql`，再把本文的"表结构"一节同步过来。

## 一、连接信息

（一）基础参数

| 项 | 值 |
| --- | --- |
| 主机 | 127.0.0.1 |
| 端口 | 3306 |
| 库名 | im_m0 |
| 账号 | im |
| 密码 | 见下方「环境变量」，不写进仓库 |
| 字符集 | utf8mb4 / utf8mb4_0900_ai_ci |
| MySQL 版本 | 8.0.36（Windows 服务名 MySQL80） |

（二）JDBC URL

```
jdbc:mysql://${IM_DB_HOST:127.0.0.1}:${IM_DB_PORT:3306}/${IM_DB_NAME:im_m0}?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true
```

冒号后面是默认值，不设环境变量时取它。密码没有默认值，必须通过 `IM_DB_PASSWORD` 提供。

（三）环境变量

本仓库是 public，账号密码不能写进文件，由环境变量提供：

| 变量 | 必填 | 说明 |
| --- | --- | --- |
| IM_DB_PASSWORD | 是 | 数据库密码，唯一必填项 |
| IM_DB_USERNAME | 否 | 默认 im |
| IM_DB_HOST | 否 | 默认 127.0.0.1 |
| IM_DB_PORT | 否 | 默认 3306 |
| IM_DB_NAME | 否 | 默认 im_m0 |
| IM_AUTH_SECRET | 否 | token 签名密钥，默认值仅供本地开发 |

Windows 上设成当前用户的环境变量（设一次，以后新开的终端和 IDEA 都能读到）：

```powershell
[Environment]::SetEnvironmentVariable('IM_DB_PASSWORD','你的密码','User')
```

设完必须重开终端 / 重启 IDEA，已运行的进程读不到新值。临时只对当前窗口生效则用：

```powershell
$env:IM_DB_PASSWORD = '你的密码'
```

（四）连接示例

命令行（MySQL 客户端在 `E:\MySQL\MySQL Server 8.0\bin\mysql.exe`）：

```
mysql -u im -p im_m0
```

Navicat：主机 `127.0.0.1`、端口 `3306`、用户 `im`、密码填环境变量 `IM_DB_PASSWORD` 的值，默认库填 `im_m0`。

## 二、账号与权限

（一）现状

1. 应用账号：`im@localhost` 与 `im@127.0.0.1`，权限为 `ALL PRIVILEGES ON im_m0.*`，密码见「环境变量」一节。
2. 管理账号：`root@localhost`，仅在建库、建用户、改表结构等维护场景使用。
3. `im` 账号只在这个库里有权限，看不到也动不了 `onlinechat`、`demo` 等其它库。

（二）注意

1. MySQL 的账号是"用户名 + 来源主机"两部分一起才唯一，所以 `im@localhost` 和 `im@127.0.0.1` 是两个账号。
2. 上线前建议把 `im` 的权限从 `ALL` 收窄为 `SELECT, INSERT, UPDATE, DELETE`，表结构变更改由迁移账号或人工执行 `schema.sql`。
3. 密码只存在于本机环境变量里，仓库中任何文件都不含明文；换机器或给别人跑，各自设置自己的变量即可。

## 三、表结构

（一）user

业务用户，即聊天账号。和 MySQL 的数据库账号是两回事。

1. `id`：BIGINT UNSIGNED，自增主键。
2. `username`：VARCHAR(32)，唯一索引 `uk_username`。
3. `password_hash`：CHAR(60)，bcrypt 哈希，不存明文。
4. `created_at`：BIGINT，毫秒时间戳。

（二）conversation

一对一会话。id 由两个 userId 拼成，小的在前，例如 `1:2`。

1. `id`：VARCHAR(32)，主键。
2. `user_a` / `user_b`：两个参与者的 userId，较小的存 `user_a`。
3. `last_seq`：该会话已分配的最大 seq，发消息时在事务里 `+1`。
4. `created_at`：BIGINT，毫秒时间戳。
5. 冗余存 `user_a`/`user_b` 是为了"按人查会话"能走索引，不用 `LIKE '%:2'` 这种扫全表的写法。

（三）message

1. `id`：BIGINT UNSIGNED，自增主键。
2. `conversation_id`：VARCHAR(32)。
3. `sender_id`：BIGINT UNSIGNED。
4. `content`：VARCHAR(2000)，单条上限 2000 字。
5. `seq`：BIGINT，会话内连续递增。
6. `client_msg_id`：VARCHAR(64)，客户端生成的 UUID，用于幂等。
7. `created_at`：BIGINT，毫秒时间戳。

## 四、关键约束

（一）索引

1. `message.uk_conv_seq`：`(conversation_id, seq)`，保证同一会话内 seq 唯一，是"不重不漏"的兜底。
2. `message.uk_conv_client`：`(conversation_id, client_msg_id)`，断线重发命中此索引即判定为重复，返回 `duplicate=true`。
3. `conversation.uk_pair`：`(user_a, user_b)`，保证同一对用户只有一个会话。
4. `user.uk_username`：用户名唯一。

（二）时间字段

所有时间字段统一存 BIGINT 毫秒时间戳，与 `docs/api.md` 的字段类型一致，不使用 DATETIME，避免时区与精度来回换算。

（三）seq 分配

发一条消息的事务顺序：

1. `INSERT IGNORE INTO conversation ...`，会话首次发消息时自动建。
2. `SELECT last_seq FROM conversation WHERE id = ? FOR UPDATE`。
3. 以 `last_seq + 1` 插入 message，再 `UPDATE conversation SET last_seq = last_seq + 1`。

第 2 步的行锁是 seq 不重不漏的主要保证，`uk_conv_seq` 是保险丝。

## 五、维护操作

（一）执行建表脚本

```
mysql -u im -p im_m0 < docs/schema.sql
```

或在 Navicat 里打开 `docs/schema.sql` 全选执行。脚本使用 `CREATE TABLE IF NOT EXISTS`，可重复执行。

（二）清空测试数据

```
TRUNCATE TABLE message;
TRUNCATE TABLE conversation;
TRUNCATE TABLE user;
```

注意 `TRUNCATE` 会重置自增 id，外键约束目前未建，顺序按上表执行即可。

## 六、已知的后续项

1. 表间没有建外键，一致性靠应用层事务保证，M0 阶段可以接受。
2. 消息体目前只有文本，M1 若要支持图片、长文本，`content` 需改为 `TEXT` 或拆独立的消息体表。
3. 单库单表，未考虑分库分表；`message` 是增长最快的表，M1 之后再评估按 `conversation_id` 散列或按时间分区。