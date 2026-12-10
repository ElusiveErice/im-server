# 部署指南

这份文档假设你有一台能 SSH 登录的 Linux 服务器（2 核 2G 就够），要把 M0 跑成"别人打开网址就能用"的样子。

## 一、先认清 M0 的部署形状

M0 **只能单实例部署**。原因在 `ws/ConnectionRegistry.java`：在线连接表就是一张内存里的 `Map<Long, Set<WebSocketSession>>`，只属于当前进程。

起两个实例会怎样：消息照常走数据库所以能通，但"谁在线"各算各的。alice 连在实例 A，bob 连在实例 B，两个人互相看不见在线状态，实时推送也送不到对方——因为推送是顺着本地那张表找连接的。

要多实例，得把这张表换成 Redis 之类的共享存储，M0 没做。所以：**一台机器、一个进程、一个 MySQL**。

## 二、打包

本地执行：

```powershell
.\mvnw.cmd clean package -DskipTests
```

产物：`target\im-server-0.0.1-SNAPSHOT.jar`。这是一个可执行 fat jar，里面带着 Tomcat 和内嵌的一切，服务器上只要装 JRE 就能跑，不需要装 Tomcat。

`-DskipTests` 是因为这个项目的测试全在 `scripts\smoke-test.mjs` 里，是端到端的，跑构建时连不上数据库所以必须跳过。

## 三、服务器准备

（一）装 JDK 21

Ubuntu / Debian：

```bash
sudo apt update
sudo apt install -y openjdk-21-jre-headless
java -version    # 必须是 21
```

CentOS / 阿里云 Linux 用 `yum install -y java-21-openjdk-headless`。

注意装的是 **JRE** 不是 JDK——服务器只负责运行，不编译。

（二）装 MySQL 8

```bash
sudo apt install -y mysql-server
sudo systemctl enable --now mysql
```

建库建账号（密码换成你自己的，别用 `im123456`）：

```sql
CREATE DATABASE im_m0 CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE USER 'im'@'localhost' IDENTIFIED BY '换成强密码';
GRANT ALL PRIVILEGES ON im_m0.* TO 'im'@'localhost';
FLUSH PRIVILEGES;
```

`'im'@'localhost'` 这个写法意味着**只允许本机连**，外网连不上。这是有意的：数据库不该暴露在公网。

（三）建表

```bash
mysql -u im -p im_m0 < docs/schema.sql
```

`schema.sql` 可以重复执行，不会报错。

## 四、配置：三分法

这个项目把配置分成了三层，部署时别搞混：

| 文件 | 在哪 | 谁看得到 | 放什么 |
| --- | --- | --- | --- |
| `src/main/resources/application.yml` | 打进 jar | public 仓库里人人可见 | 非敏感的默认值和结构 |
| `application-local.yml` | 项目根目录，gitignore | 只有你 | 本地开发时的数据库密码 |
| 生产环境变量 | 服务器上，不进仓库 | 只有你 | 真密码、真密钥 |

生产**不建议**再摆一个 `application-local.yml` 上去，因为 `application.yml` 里有 `spring.config.import: optional:file:./application-local.yml`，它读的是**当前工作目录**下的文件，位置一旦搞错就是"启动成功但连的库不对"。用环境变量最不容易错。

（一）生成密钥

```bash
openssl rand -base64 48
```

（二）建一个环境变量文件 `/opt/im-server/env`，权限设 600：

```bash
# 应用配置
IM_AUTH_SECRET=把上面生成的字符串粘这里
SPRING_DATASOURCE_URL=jdbc:mysql://127.0.0.1:3306/im_m0?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai
SPRING_DATASOURCE_USERNAME=im
SPRING_DATASOURCE_PASSWORD=换成强密码

# 只监听本机，外面只能通过 Nginx 进来
SERVER_ADDRESS=127.0.0.1
SERVER_PORT=3000
```

```bash
sudo chmod 600 /opt/im-server/env
```

这里用到了 Spring Boot 的**松散绑定**：环境变量 `SPRING_DATASOURCE_PASSWORD` 会自动映射到配置项 `spring.datasource.password`。规矩是"环境变量名 = 配置名的大写、点换成下划线"。所以 `IM_AUTH_SECRET` 能覆盖 `im.auth.secret`，正是 `application.yml` 里 `${IM_AUTH_SECRET:默认值}` 那个占位符的作用。

## 五、运行：交给 systemd

直接把 jar 挂在前台跑，SSH 一断服务就没了。用 systemd 托管，开机自启、崩了自动重启、日志进 journal。

`/etc/systemd/system/im-server.service`：

```ini
[Unit]
Description=IM Server (M0)
After=network.target mysql.service
Wants=mysql.service

[Service]
Type=simple
User=im
WorkingDirectory=/opt/im-server
EnvironmentFile=/opt/im-server/env
ExecStart=/usr/bin/java -Xms256m -Xmx512m -jar /opt/im-server/im-server.jar
Restart=always
RestartSec=5
StandardOutput=journal
StandardError=journal

[Install]
WantedBy=multi-user.target
```

```bash
sudo useradd -r -s /usr/sbin/nologin im      # 专用低权限账号，别用 root 跑
sudo mkdir -p /opt/im-server
# 把 jar 传上去：scp target/im-server-0.0.1-SNAPSHOT.jar root@服务器:/opt/im-server/im-server.jar
sudo chown -R im:im /opt/im-server

sudo systemctl daemon-reload
sudo systemctl enable --now im-server
sudo systemctl status im-server
```

`-Xmx512m` 是给 2G 内存的机器留余地——MySQL 自己也要内存，堆开太大容易触发 OOM Killer 把进程干掉。

看日志：

```bash
sudo journalctl -u im-server -f
```

## 六、Nginx 与 HTTPS：坑最多的一步

WebSocket 不是普通 HTTP。Nginx 默认按 HTTP/1.0 转发、还会在 60 秒没数据时把连接掐掉，接上就表现为"能用，但每隔一分钟掉一次线"。

`/etc/nginx/sites-available/im`：

```nginx
server {
    listen 80;
    server_name im.example.com;
    return 301 https://$host$request_uri;
}

server {
    listen 443 ssl;
    http2 on;
    server_name im.example.com;

    ssl_certificate     /etc/letsencrypt/live/im.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/im.example.com/privkey.pem;

    location / {
        proxy_pass http://127.0.0.1:3000;

        # 下面三行是 WebSocket 能升级的前提，缺一行就连不上
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection "upgrade";

        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;

        # 长连接不能被反代掐断。默认 60s 太短，设成 1 小时。
        # 服务端自己有 60 秒心跳巡检负责清理死连接，反代不需要管这件事。
        proxy_read_timeout 3600s;
        proxy_send_timeout 3600s;

        # token 在 URL 里（/ws?token=xxx），默认日志格式会把整个 URL 记下来，
        # 等于把别人的登录凭证写进磁盘。这里关掉这一段的访问日志。
        access_log off;
    }
}
```

启用并申请证书：

```bash
sudo ln -s /etc/nginx/sites-available/im /etc/nginx/sites-enabled/im
sudo nginx -t && sudo systemctl reload nginx

sudo apt install -y certbot python3-certbot-nginx
sudo certbot --nginx -d im.example.com
```

证书 90 天过期，certbot 装好会自动加一个续期定时任务。

**为什么一定要 HTTPS**：`index.html` 里是这么连的——

```js
const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
return `${proto}//${location.host}/ws?token=...`;
```

页面走 HTTPS 就自动用 `wss://`，不用改代码。反过来，如果页面是 HTTPS 而 WebSocket 写死 `ws://`，浏览器会按"混合内容"直接拦掉。

（`ws-debug.html` 里那个 `ws://` 就是写死的，它是纯调试页，临时用可以，别指望它在 HTTPS 站点里工作。）

## 七、验证

按顺序来，每一步都能定位问题：

```bash
# 1. 进程活着吗
sudo systemctl status im-server

# 2. 应用自己的健康检查（本机）
curl http://127.0.0.1:3000/api/ping

# 3. 反代通了吗
curl https://im.example.com/api/ping

# 4. 端到端 47 项
node scripts/smoke-test.mjs https://im.example.com
```

第 4 步是最好用的：脚本里 `WS_BASE = BASE.replace(/^http/, 'ws')`，传 `https://` 过去它会自动用 `wss://`，所以远程一样能跑。如果这一关过了，说明 HTTP、HTTPS、WebSocket 升级、心跳、推送、补拉全通。

然后浏览器开两个窗口（一个隐身），登两个账号实际聊几句，看一眼在线状态对不对。

## 八、上线前必须处理的三件事

这三条不是"优化建议"，是不改就会出事。前两条代码里已经做好了机制，你只要按要求配置；第三条还是待办。

（一）配置 `IM_AUTH_SECRET`

`application.yml` 里这一项**没有默认值**，留空的话服务直接拒绝启动：

```
Caused by: java.lang.IllegalStateException: im.auth.secret 没有配置，服务拒绝启动。
```

这是有意选的失败方式。如果留一个人人都能看到的默认密钥，服务照常启动、日志一切正常，实际上任何人都能离线签出一个 `1.9999999999.xxxx` 形式的合法 token 冒充任意用户——这种错误没有任何征兆，只有被别人冒用时才暴露。宁可起不来。

生成并配置：

```bash
openssl rand -base64 48
```

本地开发写进 `application-local.yml`（不进仓库），部署写进环境变量 `IM_AUTH_SECRET`。长度下限 32 个字符，短了同样拒绝启动。

改了密钥，**已有的 token 全部失效**，浏览器里那些页面会掉回登录框——这正是"改密钥 = 强制所有人重新登录"的机制。

（二）关掉演示账号

`DemoDataInitializer` 启动时会确保 alice / bob / charlie 存在，密码统一 `123456`。开关是 `im.demo.enabled`，本地默认 `true`，部署时设环境变量：

```bash
IM_DEMO_ENABLED=false
```

关掉之后启动日志里会有一行 `演示账号已关闭（im.demo.enabled=false）`，方便确认生效了。

**注意它只影响"创建"，不会删掉已经存在的账号。** alice 已经在库里了，关开关不会让她消失，她还是能用 123456 登录。真要清掉，执行：

```sql
-- 先确认这些账号没有真实聊天记录，有的话先备份
SELECT id, username FROM user WHERE username IN ('alice','bob','charlie');

DELETE FROM message
 WHERE sender_id IN (SELECT id FROM user WHERE username IN ('alice','bob','charlie'));

DELETE FROM conversation
 WHERE user_a IN (SELECT id FROM user WHERE username IN ('alice','bob','charlie'))
    OR user_b IN (SELECT id FROM user WHERE username IN ('alice','bob','charlie'));

DELETE FROM user WHERE username IN ('alice','bob','charlie');
```

清完之后会遇到 M0 的一个真缺口：**没有注册接口，也没有建号工具**。M0 的账号只能靠 `DemoDataInitializer` 或手写 SQL 产生，而手写 SQL 需要自己算 BCrypt 哈希。所以现阶段的现实做法是：先别删，改成给这几个账号换一个强密码（哈希得用程序算，不能直接写 SQL），或者等注册接口补上。

（三）收窄 WebSocket 的 Origin

`ws/WebSocketConfig.java` 现在是 `.setAllowedOriginPatterns("*")`。这意味着任何网站都能让访问者的浏览器往你的服务发起 WebSocket 连接。虽然还得有 token 才连得上，但结合"token 存在 localStorage"这个事实，等于把风险面放大了。

**这一条代码里还没改**，因为需要先知道你的域名。有了域名之后改成：

```java
.setAllowedOriginPatterns("https://im.example.com")
```

同理，如果以后前端拆出去单独部署，HTTP 接口也要配 CORS 白名单。

## 九、日常运维

**备份**（数据只有这一个副本，别赌）：

```bash
# 每天凌晨 3 点备份，保留 14 天
0 3 * * * mysqldump -u im -p'密码' im_m0 | gzip > /opt/backup/im_m0_$(date +\%F).sql.gz
find /opt/backup -name '*.sql.gz' -mtime +14 -delete
```

密码写在 crontab 里不理想，正经做法是建 `~/.my.cnf` 放账号密码并 chmod 600，然后 `mysqldump im_m0` 不带参数。

**升级**：

```bash
# 本地打包后上传，替换 jar，重启
scp target/im-server-0.0.1-SNAPSHOT.jar root@服务器:/opt/im-server/im-server.jar
ssh root@服务器 "systemctl restart im-server && journalctl -u im-server -n 50"
```

重启会断开所有 WebSocket 连接。客户端有指数退避重连（1s→2s→4s，最多 10s），几秒内会自己连回来，并靠补拉把断线期间的消息取回来——这正是第 7 步做的事。

**看资源**：

```bash
htop                    # 内存够不够
ss -tn state established '( sport = :3000 )' | wc -l   # 当前多少条连接
```

## 十、它的能力边界

上线之后仍然不能做的事，别到时候以为是 bug：

1. 用户注册。演示账号关了以后，怎么产生新用户？现在的答案是"没有接口"，得靠手写 SQL 插。这是 M0 的缺口。
2. 多实例。前面说过了，内存表决定的。
3. 离线消息推送。用户没开页面时，消息只躺在数据库里，等他下次打开才补出来。
4. token 吊销。改密钥是核弹级手段，改完所有人掉线。没有"封禁某个用户"的能力。
5. 图片和文件。只有纯文本，单条上限 2000 字。

## 十一、成本参考

- 云服务器：轻量应用服务器 2 核 2G，新用户首年大概一两百，学生机更便宜
- 域名：`.top` / `.xyz` 这类一年几十块
- 备案：服务器在大陆且绑域名必须备案，流程约 2～3 周；不想等就用香港或海外节点，或者干脆先只用 IP 访问（浏览器会提示不安全）
- 证书：Let's Encrypt 免费

最小可行组合：一台轻量服务器 + 一个便宜域名 + 免费证书，一年一百多块。

## 十二、附：Windows 本机局域网部署（不上云）

想把手机、平板、另一台电脑接进来，但暂时不买服务器，那就走这条路：服务跑在你这台 Windows 上，同一个 WiFi 下的设备直接访问。

它不能从外网访问——家庭宽带在路由器后面，没有公网入口。要外网可达就得内网穿透（Cloudflare Tunnel 之类），那是另一件事。

（一）两个脚本的分工

| 脚本 | 跑什么 | 适合 |
| --- | --- | --- |
| `start.ps1` | `mvnw spring-boot:run` | 开发。改代码重启就生效，启动约 30 秒 |
| `start-lan.ps1` | 打包好的 jar | 当服务用。启动约 2 秒，不依赖 IDEA |

两个都会检查 JDK、本地配置、端口占用，不能同时占同一个端口。

（二）打包与启动

```powershell
.\mvnw.cmd clean package -DskipTests
.\start-lan.ps1
```

脚本会自己把局域网地址打出来，形如：

```
  本机：   http://127.0.0.1:3000/
  局域网： http://192.168.1.7:3000/    <- 手机/其他电脑用这个
```

手机浏览器打开那个 `192.168.x.x` 的地址即可。

注意脚本只列"有默认网关的网卡"上的地址。这台机器上 VirtualBox 的 Host-Only 网卡（`192.168.56.1`）也有 IP，但手机根本走不到那个网段，显示出来只会误导。

（三）放行防火墙

Windows 默认拦截所有入站连接，不放行就是"电脑自己能开、手机打不开"。需要管理员权限：

```powershell
New-NetFirewallRule -DisplayName "IM Server 3000" `
    -Direction Inbound -LocalPort 3000 -Protocol TCP `
    -Action Allow -Profile Private
```

`-Profile Private` 表示只在"专用网络"下生效。家里 WiFi 一般是专用网络；如果 `Get-NetConnectionProfile` 显示成 `Public`，这条规则不会生效，需要把网络改成专用，或者把 `-Profile` 改成 `Any`（不推荐，公共网络下等于放开）。

用 `netsh advfirewall firewall show rule name="IM Server 3000"` 可以确认规则是否生效。

（四）手机打不开时的排查顺序

1. 地址对不对：必须是 `192.168.x.x`，不能是 `127.0.0.1`（那是手机自己）
2. 是不是同一个 WiFi：手机连了 4G 就访问不到
3. 防火墙放行了没有
4. 路由器有没有开"AP 隔离 / 客户端隔离"：开了之后同一 WiFi 下的设备互相不可见，这是路由器的设置，得去管理后台关
5. 电脑是不是睡眠了：电源设置里把睡眠关掉

（五）让它在不登录的情况下也能跑

`start-lan.ps1` 是个前台进程，关窗口就停。想开机自启，用任务计划程序：

- 触发器：登录时（或"计算机启动时"，后者需要勾选"不管用户是否登录都运行"）
- 操作：程序 `pwsh.exe`，参数 `-NoProfile -ExecutionPolicy Bypass -File "G:\projects\java\im-server\start-lan.ps1"`
- 起始于：`G:\projects\java\im-server`

想做成真正的 Windows 服务（不需要登录桌面），用 NSSM：

```powershell
nssm install im-server "E:\Java\jdk-21.0.2+13\bin\java.exe" "-Xms128m -Xmx512m -jar G:\projects\java\im-server\target\im-server-0.0.1-SNAPSHOT.jar"
nssm start im-server
```

（六）这条路的局限

1. 电脑关机 / 睡眠 = 服务消失
2. 外网访问不到，除非做内网穿透
3. 局域网是 HTTP 而不是 HTTPS，所以 token 在同一个 WiFi 内是明文传输的——家里用没问题，公司或咖啡厅的公共 WiFi 不要这么干
4. 演示账号仍然开着一组（alice/bob/charlie，密码 123456）。局域网自己人玩没事，一旦做了内网穿透暴露到公网，就得处理掉

（七）验证

```powershell
node scripts\smoke-test.mjs http://192.168.1.7:3000
```

把 IP 换成脚本启动时打印的那个。47 项全过，说明 HTTP、WebSocket 升级、心跳、推送、补拉在这条网络路径上都是通的。

## 十三、附：做成双击就能运行的应用

跑 jar 要开终端敲命令，对"我就想打开聊天"这件事来说太重。所以加了一个桌面模式：打成一个 exe，双击没有黑窗口，只在任务栏右下角留一个托盘图标。

（一）怎么打包

```powershell
.\pack-desktop.ps1
```

脚本做四件事：`mvnw package` 出 jar、用 Windows 自带的 C# 编译器编译一个几十 KB 的启动器、把 `application-local.yml` 复制过去、在桌面建快捷方式。

产物在 `dist\IM Server\`，共约 26MB：

| 文件 | 作用 |
| --- | --- |
| `IM Server.exe` | 启动器，47KB。找 Java、拉起 jar，然后自己退出 |
| `im-server.jar` | 应用本体 |
| `application-local.yml` | 数据库密码和签名密钥 |
| `java-home.txt` | 告诉启动器用哪个 JDK |

**不打包 Java 运行时**是有意的：那会让体积从 26MB 涨到 176MB。代价是这台机器上得装着 JDK 21（`java-home.txt` 里写着路径，换机器要改这一行）。

启动器找 Java 的顺序：`java-home.txt` → 环境变量 `JAVA_HOME` → `PATH` → 几个常见安装目录（版本号大的优先）。全找不到就弹窗告诉你三种解决办法，不会静默失败。

用 `javaw.exe` 而不是 `java.exe`：前者不带控制台窗口，双击后不会闪一个黑框。

（二）双击之后

1. 启动约 2 秒，右下角托盘出现蓝色气泡图标，并弹一条"已启动"的通知
2. 双击图标 = 浏览器打开聊天页面
3. 右键菜单：打开聊天页面 / 复制手机地址 / 查看日志 / 退出

"复制手机地址"给的是本机局域网 IP（如 `http://192.168.1.7:3000/`），粘到手机上就能用，不用再去翻 `ipconfig`。

（三）重复双击不会起第二个进程

启动前先请求一次 `/api/ping`，回 `pong` 说明服务已经在跑，第二次双击就只打开浏览器，不再占用端口。判断依据是接口响应而不是"端口能不能连上"——否则别的程序占了 3000 也会被误判成自己。

（四）三个位置要记住

| 东西 | 位置 |
| --- | --- |
| 程序本体 | `G:\projects\java\im-server\dist\IM Server\IM Server.exe` |
| 日志 | `%LOCALAPPDATA%\IMServer\logs\im.log`（滚动，5MB × 3 份） |
| 本地配置 | 和 exe 同一个目录的 `application-local.yml` |

日志不在 exe 旁边是有意的：`Program Files` 这类目录普通用户没有写权限，而 `%LOCALAPPDATA%` 是 Windows 给"每用户程序数据"准备的固定可写位置。

（五）启动失败会弹窗说人话

打包版没有控制台，堆栈打出来也没人看得见。所以 `DesktopMode` 会把根异常翻译成具体提示：连不上 MySQL、密码被拒、缺签名密钥、端口被占。看到弹窗就按上面那句话排查，不用去猜。

（六）重新打包时要注意

1. `application-local.yml` 不在仓库里，脚本每次都会重新复制过去，所以别手动改 `dist` 里的那份（下次打包会被覆盖），改项目根目录的那份
2. 旧产物不直接删，会移到 `G:\待删除\im-desktop-<时间戳>`
3. 打包后 exe 是指向新目录的，桌面快捷方式会自动重建

（七）这条路仍然依赖 MySQL

exe 自带的是 Java 运行时，不带数据库。MySQL80 服务没启动，双击后只会看到"连不上 MySQL"的弹窗。想做到"完全免安装"，得把数据库也换成嵌入式——那是换技术选型，不是打包能解决的。

（八）卸载

删掉 `dist\IM Server` 目录、桌面快捷方式、`%LOCALAPPDATA%\IMServer` 三处即可，没有注册表残留（app-image 不写注册表）。