# 局域网运行（不依赖 IDEA）
#
# 用法：
#   .\mvnw.cmd clean package -DskipTests   # 先打包，只需要在代码改动后做一次
#   .\start-lan.ps1                        # 默认 3000 端口
#   .\start-lan.ps1 -Port 3001
#
# 和 start.ps1 的区别：
#   start.ps1    用 mvnw spring-boot:run，适合开发，改代码重启就生效
#   start-lan.ps1 跑打包好的 jar，适合"当服务用"，别人能访问，不依赖 IDE
#
# 两者不能同时占用同一个端口。跑这个之前先把 IDEA 里那个实例停掉。

param(
    [int]$Port = 3000
)

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

function Fail($text) {
    Write-Host "    $text" -ForegroundColor Red
    exit 1
}

# ---------- 1. jar 在不在 ----------
$jar = Get-ChildItem -Path 'target' -Filter '*.jar' -File -ErrorAction SilentlyContinue |
       Where-Object { $_.Name -notlike '*sources*' -and $_.Name -notlike '*javadoc*' } |
       Sort-Object LastWriteTime -Descending |
       Select-Object -First 1

if (-not $jar) {
    Fail @'
找不到 target 下的 jar。先打包：
    .\mvnw.cmd clean package -DskipTests
'@
}

# ---------- 2. JDK ----------
if (-not $env:JAVA_HOME -or -not (Test-Path "$env:JAVA_HOME\bin\java.exe")) {
    $candidate = 'E:\Java\jdk-21.0.2+13'
    if (Test-Path "$candidate\bin\java.exe") { $env:JAVA_HOME = $candidate }
    else { Fail '找不到 JDK 21，请设置 JAVA_HOME' }
}
$javaExe = Join-Path $env:JAVA_HOME 'bin\java.exe'

# ---------- 3. 端口 ----------
$busy = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
if ($busy) {
    Write-Host "    端口 $Port 已被进程 $($busy.OwningProcess) 占用" -ForegroundColor Yellow
    Write-Host "    如果是 IDEA 里的实例，先在 IDEA 里点红色停止按钮；或者换个端口：.\start-lan.ps1 -Port 3001" -ForegroundColor Yellow
    exit 1
}

# ---------- 4. 把局域网地址打出来，省得每次自己查 ----------
# 只取"有默认网关的网卡"上的地址。这样能自动排除 VirtualBox 的 Host-Only、
# VMware 的虚拟网卡、以及各种隧道适配器——它们的 IP 也能连，但手机根本走不到。
$defaultIfIndexes = (Get-NetRoute -DestinationPrefix '0.0.0.0/0' -ErrorAction SilentlyContinue).InterfaceIndex |
                     Sort-Object -Unique
$lanIps = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction SilentlyContinue |
          Where-Object {
              $_.InterfaceIndex -in $defaultIfIndexes -and
              $_.IPAddress -notlike '127.*' -and
              $_.IPAddress -notlike '169.254.*'
          } |
          Select-Object -ExpandProperty IPAddress

Write-Host ''
Write-Host "IM M0 正在启动（端口 $Port）" -ForegroundColor Cyan
Write-Host "  本机：   http://127.0.0.1:$Port/"
foreach ($ip in $lanIps) {
    Write-Host "  局域网： http://${ip}:$Port/    <- 手机/其他电脑用这个" -ForegroundColor Green
}
Write-Host ''
Write-Host '  第一次在手机上打不开，检查两件事：' -ForegroundColor DarkGray
Write-Host '    1. 防火墙放行：New-NetFirewallRule -DisplayName "IM Server 3000" -Direction Inbound -LocalPort 3000 -Protocol TCP -Action Allow' -ForegroundColor DarkGray
Write-Host '    2. 手机和电脑是不是连的同一个 WiFi（有些路由器开了"AP 隔离"，会挡住设备互访）' -ForegroundColor DarkGray
Write-Host ''
Write-Host '  Ctrl+C 停止' -ForegroundColor DarkGray
Write-Host ''

& $javaExe -Xms128m -Xmx512m -jar $jar.FullName "--server.port=$Port"