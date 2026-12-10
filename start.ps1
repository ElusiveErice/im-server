# IM M0 一键启动
#
# 用法（在项目根目录下）：
#   .\start.ps1              # 默认 3000 端口
#   .\start.ps1 -Port 3001   # 换端口
#   .\start.ps1 -SkipChecks  # 跳过环境检查，直接启动
#
# 它做的事：把"启动前该检查的东西"检查一遍，报错信息说人话，然后交给 mvnw。
# 之所以要这些检查，是因为下面每一个都真实地卡过人：
#   - JAVA_HOME 指向 JDK 8  -> Maven 直接编译失败，报错还很难懂
#   - 忘了 application-local.yml -> 连库报 Access denied
#   - MySQL 服务没启动 -> 启动到一半抛 CannotGetJdbcConnectionException

param(
    [int]$Port = 3000,
    [switch]$SkipChecks
)

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

function Write-Step($text) { Write-Host "==> $text" -ForegroundColor Cyan }
function Write-Ok($text)   { Write-Host "    OK  $text" -ForegroundColor Green }
function Write-Warn2($text){ Write-Host "    注意 $text" -ForegroundColor Yellow }
function Fail($text) {
    Write-Host "    失败 $text" -ForegroundColor Red
    exit 1
}

if (-not $SkipChecks) {
    # ---------- 1. JDK ----------
    Write-Step '检查 JDK'

    # 这个项目要求 JDK 21。如果 JAVA_HOME 没设或指向旧版本，这里顺手指向本机 21。
    $candidate = 'E:\Java\jdk-21.0.2+13'
    if (-not $env:JAVA_HOME -or -not (Test-Path $env:JAVA_HOME)) {
        if (Test-Path $candidate) {
            $env:JAVA_HOME = $candidate
            Write-Warn2 "JAVA_HOME 没设置，本次临时使用 $candidate（只对当前窗口生效）"
        } else {
            Fail '找不到 JDK。请设置用户环境变量 JAVA_HOME 指向 JDK 21 的安装目录。'
        }
    }

    $javaExe = Join-Path $env:JAVA_HOME 'bin\java.exe'
    if (-not (Test-Path $javaExe)) { Fail "JAVA_HOME=$env:JAVA_HOME 下没有 bin\java.exe，路径不对。" }

    # 只取版本号的第一段做比较，输出形如 "21.0.2"
    $versionText = (& $javaExe -version 2>&1 | Select-Object -First 1) -replace '.*"(.*)".*', '$1'
    $major = [int]($versionText.Split('.')[0])
    if ($major -lt 21) {
        Fail "JDK 版本是 $versionText，项目要求 21。把 JAVA_HOME 改成 JDK 21 再试。"
    }
    Write-Ok "JDK $versionText（JAVA_HOME=$env:JAVA_HOME）"

    # ---------- 2. 数据库密码 ----------
    Write-Step '检查本地配置'

    if (-not (Test-Path 'application-local.yml')) {
        Write-Host @'
    缺少 application-local.yml（这个文件被 .gitignore 排除，所以 clone 下来不会有）。
    在项目根目录新建它，内容一行即可：

        spring:
          datasource:
            password: im123456

'@
        Fail '缺 application-local.yml'
    }
    Write-Ok 'application-local.yml 存在'

    # 签名密钥是必填项，缺了服务会在启动一半时抛异常，报错藏在几十行堆栈的最后。
    # 在这里先拦一道，给句话就能看懂的提示。
    $hasSecret = $env:IM_AUTH_SECRET -or
                 (Select-String -Path 'application-local.yml' -Pattern '^\s*secret:' -Quiet -ErrorAction SilentlyContinue)
    if (-not $hasSecret) {
        Write-Host @'
    application-local.yml 里缺 im.auth.secret（token 的签名密钥），服务会拒绝启动。

    在 application-local.yml 里加：

        im:
          auth:
            secret: <一长串随机字符>

    生成一串（PowerShell）：
        [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(48))

'@
        Fail '缺 im.auth.secret'
    }
    Write-Ok 'im.auth.secret 已配置'

    # ---------- 3. MySQL 是否在监听 ----------
    Write-Step '检查 MySQL'

    $listening = Get-NetTCPConnection -LocalPort 3306 -State Listen -ErrorAction SilentlyContinue
    if (-not $listening) {
        Fail '3306 端口没有监听。先确认 MySQL80 服务已启动：Get-Service MySQL80 | Start-Service'
    }
    Write-Ok 'MySQL 正在监听 3306'

    # ---------- 4. 端口是否被占用 ----------
    Write-Step "检查端口 $Port"

    $busy = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
    if ($busy) {
        Write-Warn2 "端口 $Port 已被进程 $($busy.OwningProcess) 占用（可能就是你上一个没关掉的实例）"
        Write-Warn2 "要么先关掉它，要么换个端口：.\start.ps1 -Port 3001"
        Fail '端口被占用'
    }
    Write-Ok "端口 $Port 空闲"
}

# ---------- 启动 ----------
Write-Step "启动 IM M0（端口 $Port）"
Write-Host "    浏览器打开： http://127.0.0.1:$Port/    （Ctrl+C 停止）" -ForegroundColor DarkGray
Write-Host ""

# 用 spring-boot:run 而不是 java -jar：改动代码后重启就能生效，不用每次打包
& .\mvnw.cmd spring-boot:run "-Dspring-boot.run.arguments=--server.port=$Port"