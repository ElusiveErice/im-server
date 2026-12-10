# 代码阅读指南

> 这份文档只做一件事：告诉你在 `src/main/java` 这 13 个文件里，按什么顺序读、每处该看懂什么。
> 读完一遍大概一小时。读的时候手上开着 IDEA，跳到对应文件对着看。

## 一、先建立整体地图

### （一）一次登录请求的完整旅程

```
curl POST /api/login
   │
   ├─ Tomcat 收到 HTTP 请求（Spring Boot 内嵌的服务器，不需要单独装）
   │
   ├─ DispatcherServlet 按路径找 Controller
   │     └─ 命中 AuthController.login
   │
   ├─ TokenAuthInterceptor.preHandle  ← 先过拦截器
   │     └─ 因为 WebConfig 把 /api/login 排除了，这里直接放行
   │
   ├─ AuthController.login 执行
   │     ├─ UserRepository.findByUsername   → MySQL：SELECT ... FROM user
   │     ├─ PasswordHasher.matches          → 纯 CPU 计算，不碰网络
   │     └─ TokenService.issue              → 纯 CPU 计算，HMAC 签名
   │
   └─ 返回 JSON：{"token": "...", "user": {...}}
```

再对比一次 `GET /api/users`：路径不同，**拦截器这次不放行**，而是校验 token、把 `userId` 塞进 request attribute，Controller 里再取出来。这一进一出，就是整个认证设计。

### （二）代码分成三层，读的时候心里要有这条线

1. **web 层**（`web/`）：只做协议转换。收 JSON、校验参数、调下层、拼 JSON。不写 SQL，不算业务。
2. **能力层**（`auth/`、`user/`）：密码怎么比、token 怎么签、SQL 怎么写。跟 HTTP 无关，将来 WebSocket 也要复用。
3. **装配层**（`config/`、`bootstrap/`、`ImServerApplication`）：把上面两层连起来，写启动时干什么。

分层的意义在第三步就体现了：WebSocket 握手时也要验 token、也要查用户，直接调 `TokenService` 和 `UserRepository` 就行，不用复制代码。

## 二、建议的阅读顺序

按“数据从哪来 → 怎么保护 → 谁把关 → 怎么串起来”排，八站。

### （一）第 1 站：`user/User.java`

十分钟。就一个不可变对象，四个字段。

看两件事：为什么字段全是 `final`、为什么没有 `setId`；为什么 `passwordHash` 单独拎出来注释“绝不返回给客户端”。后者是后面 `UserView` 存在的原因。

### （二）第 2 站：`user/UserRepository.java`

这一站最值得慢读，后面的消息落库全靠这套写法。

1. `RowMapper`：一行 ResultSet 怎么变成 `User` 对象，只写一次复用。
2. `query()` + `stream().findFirst()` 为什么不用 `queryForObject`：后者查不到会抛异常，而“用户不存在”是正常业务分支，不该用异常表达。
3. `?` 占位符：为什么绝不拼字符串（SQL 注入）。
4. `KeyHolder`：`AUTO_INCREMENT` 的 id 是 MySQL 生成的，插入完必须问数据库要回来。

### （三）第 3 站：`auth/PasswordHasher.java`

二十行，但概念密度最高。看三句话：

1. BCrypt 哈希串自己带盐，所以表里没有单独的 salt 列；
2. 60 字符是 4 + 22 + 31 + 3 的固定结构，这就是 `password_hash CHAR(60)` 的来源；
3. `cost=10` 是故意慢，100ms 左右，防的是离线暴力破解。

### （四）第 4 站：`auth/TokenService.java`

读懂这个类，你就理解了“无状态认证”。

1. token = `userId.过期时间.HMAC签名`，三段用点分隔。
2. `verify()` 里第 1 步验签名、第 2 步验过期，**顺序不能反**，注释写了原因。
3. `MessageDigest.isEqual` 而不是 `equals`：常量时间比较，防时序攻击。
4. 服务端不存 token。代价是签发后没法单独作废——想强制下线只能改密钥。

### （五）第 5 站：`auth/TokenAuthInterceptor.java` + `config/WebConfig.java`

两个文件一起看，是“谁在门口查票”。

1. 拦截器从 `Authorization: Bearer xxx` 取 token。
2. 失败时自己 `response.getWriter().write(...)` 写 401，然后 `return false`。注意注释：`return false` 之后 Spring 不会替你渲染响应，必须自己写完整。
3. `WebConfig` 里 `.addPathPatterns("/api/**").excludePathPatterns("/api/login", "/api/ping")`，这一行就是“哪些免登录”的全部答案。

### （六）第 6 站：`web/AuthController.java`

前面四站的东西在这里合成一条线。重点看四个地方：

1. `@RequestBody(required = false)` 为什么不用默认值，以及为什么先判空。
2. 账号不存在时为什么还要跑一次 `matches(密码, dummyHash)`——注释里写了“时序侧信道”。
3. 两种情况返回同一句话，防用户名探测。
4. `UserView` 为什么不直接返回 `User`。
5. `refresh()` 为什么只有两行：续期就是“用同一个 userId 再签一次”，鉴权已经由拦截器做完，这里不重复判断。

### （七）第 7 站：`web/UserController.java`

最短的 Controller，用来确认你理解了拦截器的产出：`request.getAttribute(ATTR_USER_ID)` 直接取，不用再验一遍。

顺便看 `online: false` 那行的 TODO：第三步之后它会变成 `hub.isOnline(userId)`，接口契约不变。

### （八）第 8 站：`web/ApiException.java` + `web/ApiExceptionHandler.java`

看 `@RestControllerAdvice` 这个机制：Controller 里 `throw ApiException.unauthorized(...)`，不用写 try/catch，异常统一在这里变成 `{"error": "...", "message": "..."}`。

注意 `handleBadJson` 那一段：请求体不是合法 JSON 时，Spring 抛的是 `HttpMessageNotReadableException`，不单独处理就会掉进兜底变成 500。

### （九）附：`bootstrap/DemoDataInitializer.java`

`ApplicationRunner` 是容器启动完后跑一次的钩子。看 `existsByUsername` 的幂等判断，以及为什么三个账号的哈希串各不相同（随机盐）。

## 三、Spring 在这里到底做了什么

不需要先学完 Spring 再看代码，只要认识这五个机制：

1. `@RestController` + `@RequestMapping`：把类和方法映射到 URL。方法返回对象，Spring 自动转成 JSON。
2. `@Component` / `@Repository` / `@Configuration`：告诉 Spring “这个类你来创建实例、管理生命周期”。
3. **构造器注入**：`AuthController` 的构造函数有三个参数，Spring 启动时按类型找到对应 bean 塞进来。所以代码里从头到尾没有 `new AuthController(...)`。
4. `JdbcTemplate`：Spring 对 JDBC 的薄封装，负责开连接、关连接、把 SQLException 转成运行时异常。SQL 还是你写的。
5. `application.yml` 的 `${IM_DB_PASSWORD:}`：启动时用环境变量替换，冒号后面是默认值（这里是空）。
   如果两处都没有值，占位符会被替换成空字符串，连库时报密码错——这就是排查时看到 `Access denied` 的原因。
   再往上一层，`spring.config.import: optional:file:./application-local.yml` 会把项目根目录的本地文件
   合并进来，同一个键以本地文件为准。这三层的优先级值得记住：命令行参数 > 本地文件 > 环境变量 > 默认值。

## 四、自测：能答上来就算读懂

1. 为什么 `UserRepository` 用 `query()` 而不是 `queryForObject()`？
2. `password_hash` 为什么定成 `CHAR(60)`，不是 `VARCHAR(255)`？
3. token 里为什么只放 userId，不放用户名？
4. 服务端重启后，已经发出去的 token 为什么还能用？
5. 拦截器返回 `false` 之后，如果不自己写响应体会发生什么？
6. 为什么 `/api/login` 要排除在拦截器之外？
7. 登录失败时为什么要执行一次假的 BCrypt 比对？
8. `UserView` 和 `User` 有什么区别，为什么需要两个？

## 五、动手实验清单

改一处，跑一次，看变化。比读十遍管用。

1. 把 `TokenService` 的 `ttl-seconds` 改成 `5`，登录后等 6 秒再调 `/api/users`，看 401。
2. 把 `WebConfig` 里 `excludePathPatterns` 的 `/api/login` 删掉，再登录——会被自己的拦截器拦住，返回 401。改回来。
3. 把 `PasswordHasher` 的 cost 从 `10` 改成 `14`，重启，再登录，用 `curl -w "%{time_total}"` 看耗时涨了多少倍。
4. 在 `AuthController.login` 开头加一行 `log.info("收到登录请求: {}", request.username())`，跑一次看日志。之后记得删掉——日志里不要留密码。
5. 用 Navicat 或命令行 `UPDATE user SET password_hash='x' WHERE username='alice'`，再登录 alice，看报什么错、HTTP 码是多少，然后改回来。

## 六、读完再往下走

第 3 步（WebSocket 握手）会复用这一层的三个东西：`TokenService.verify()` 验票、`UserRepository` 查人、`ApiException` 的错误码约定。所以现在这层读透了，后面会明显顺。

如果某一站卡住，直接说出文件名和行号，我们逐行过。