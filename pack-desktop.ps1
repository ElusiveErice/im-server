# 打包成 Windows 上双击就能运行的应用（不带 Java 运行时）
#
# 产物：dist\IM Server\
#   IM Server.exe       启动器，约 15KB，双击后找系统 Java 把 jar 拉起来
#   im-server.jar       应用本体，约 26MB
#   application-local.yml  数据库密码 + 签名密钥（不进仓库，每次打包重新复制）
#   java-home.txt       告诉启动器用哪个 JDK
#
# 前提：这台机器装了 JDK 21。想连 Java 一起打包（换电脑免装），
# 那是另一种做法，体积会涨到 176MB 左右，现在这版故意不做。
#
# 用法：.\pack-desktop.ps1

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

$env:JAVA_HOME = 'E:\Java\jdk-21.0.2+13'
$jdk = $env:JAVA_HOME
$appDir = 'dist\IM Server'
$exeName = 'IM Server.exe'

if (-not (Test-Path "$jdk\bin\javaw.exe")) {
    throw "JAVA_HOME 下没有 javaw.exe：$jdk"
}
if (-not (Test-Path 'application-local.yml')) {
    throw '缺少 application-local.yml：里面是数据库密码和签名密钥，打包版要用'
}

# csc 是 .NET Framework 自带的 C# 编译器，Windows 上一定有，不用装 VS
$csc = "$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319\csc.exe"
if (-not (Test-Path $csc)) {
    $csc = "$env:WINDIR\Microsoft.NET\Framework\v4.0.30319\csc.exe"
}
if (-not (Test-Path $csc)) {
    throw '找不到 csc.exe（.NET Framework 4 的 C# 编译器）'
}

Write-Host '==> 1/3 打包 jar' -ForegroundColor Cyan
& .\mvnw.cmd -q clean package -DskipTests
$jar = Get-ChildItem 'target\im-server-*.jar' -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -notlike '*sources*' -and $_.Name -notlike '*javadoc*' } |
    Select-Object -First 1
if (-not $jar) { throw '没有生成 target\im-server-*.jar' }

# 旧产物不直接删，按习惯移到「待删除」
if (Test-Path $appDir) {
    $trashRoot = 'G:\待删除'
    New-Item -ItemType Directory -Force -Path $trashRoot | Out-Null
    $trash = Join-Path $trashRoot ('im-desktop-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
    # 旧 exe 可能刚被关掉、文件句柄还没释放，挪不动就等两秒再试
    $tries = 0
    while ($true) {
        try { Move-Item $appDir $trash; break }
        catch {
            $tries++
            if ($tries -ge 5) { throw "旧目录挪不动，先把正在运行的 IM Server 退掉再打包：$appDir" }
            Start-Sleep -Seconds 2
        }
    }
    Write-Host "    旧产物已移到 $trash" -ForegroundColor DarkGray
}
New-Item -ItemType Directory -Force -Path $appDir | Out-Null

Write-Host '==> 2/3 组装目录' -ForegroundColor Cyan
Copy-Item $jar.FullName "$appDir\im-server.jar"
Copy-Item 'application-local.yml' "$appDir\application-local.yml"
# 启动器优先读这个文件，写上就锁定用哪个 JDK
Set-Content -Path "$appDir\java-home.txt" -Value $jdk -Encoding utf8 -NoNewline

Write-Host '==> 3/3 编译启动器 + 建桌面快捷方式' -ForegroundColor Cyan
# /codepage:65001 必须加：launcher.cs 是 UTF-8 无 BOM，不加这句 csc 会按 GBK 解析，中文弹窗全乱码
& $csc /nologo /target:winexe /codepage:65001 /win32icon:"packaging\app.ico" `
    "/out:$appDir\$exeName" 'packaging\launcher.cs'
if ($LASTEXITCODE -ne 0) { throw '启动器编译失败' }

$exe = (Resolve-Path "$appDir\$exeName").Path
$lnkPath = Join-Path ([Environment]::GetFolderPath('Desktop')) 'IM 聊天服务.lnk'
$ws = New-Object -ComObject WScript.Shell
$lnk = $ws.CreateShortcut($lnkPath)
$lnk.TargetPath = $exe
# 起始位置必须是 app 目录，否则 ./application-local.yml 找不到，启动会因为缺密钥失败
$lnk.WorkingDirectory = (Resolve-Path $appDir).Path
$lnk.IconLocation = "$exe,0"
$lnk.Description = 'IM 聊天服务'
$lnk.Save()

$size = [math]::Round(((Get-ChildItem $appDir -Recurse -File | Measure-Object Length -Sum).Sum / 1MB), 1)
Write-Host ''
Write-Host "完成：$exe" -ForegroundColor Green
Write-Host "体积：$size MB（不含 Java 运行时，用的是 $jdk）"
Write-Host "快捷方式：$lnkPath"
Write-Host '日志：%LOCALAPPDATA%\IMServer\logs\im.log'