# 打包成 Windows 上双击就能运行的应用
#
# 产物：dist\IM Server\IM Server.exe
#   - 自带 JRE（约 60~80MB），换台没装 Java 的电脑也能跑
#   - 双击后没有黑窗口，只在右下角托盘留一个图标
#   - 会在桌面建一个「IM 聊天服务」的快捷方式
#
# 用法：.\pack-desktop.ps1
#
# 注意：application-local.yml（数据库密码 + 签名密钥）会被复制到 exe 同目录，
# 这个文件不进仓库，所以每次重新打包都要靠这一句带过去。

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

$env:JAVA_HOME = 'E:\Java\jdk-21.0.2+13'
$jdk = $env:JAVA_HOME
$jarName = 'im-server-0.0.1-SNAPSHOT.jar'
$appDir = 'dist\IM Server'
$exeName = 'IM Server.exe'

if (-not (Test-Path "$jdk\bin\jpackage.exe")) {
    throw "找不到 jpackage，检查 JAVA_HOME：$jdk（需要 JDK 14+）"
}
if (-not (Test-Path 'application-local.yml')) {
    throw '缺少 application-local.yml：里面是数据库密码和签名密钥，打包版要用'
}

Write-Host '==> 1/3 打包 jar' -ForegroundColor Cyan
& .\mvnw.cmd -q clean package -DskipTests
if (-not (Test-Path "target\$jarName")) { throw "没有生成 target\$jarName" }

# jpackage 的 --input 目录会被整个复制进安装包。
# 只把 jar 放进去，别把 target 里的 classes、日志、测试报告一起拖进去。
Write-Host '==> 2/3 jpackage 生成 exe' -ForegroundColor Cyan
$input = 'target\desktop-input'
if (Test-Path $input) { Remove-Item $input -Recurse -Force }
New-Item -ItemType Directory -Force -Path $input | Out-Null
Copy-Item "target\$jarName" $input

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

& "$jdk\bin\jpackage.exe" `
    --type app-image `
    --name 'IM Server' `
    --app-version '1.0.0' `
    --input $input `
    --main-jar $jarName `
    --main-class 'org.springframework.boot.loader.launch.JarLauncher' `
    --icon 'packaging\app.ico' `
    --dest 'dist' `
    --description 'IM 聊天服务（M0）' `
    --java-options '-Dim.desktop=true' `
    --java-options '-Dfile.encoding=UTF-8'
if ($LASTEXITCODE -ne 0) { throw 'jpackage 执行失败' }

# 本地配置跟着 exe 走：Spring 读的是工作目录下的 ./application-local.yml
Copy-Item 'application-local.yml' "$appDir\application-local.yml" -Force

Write-Host '==> 3/3 建桌面快捷方式' -ForegroundColor Cyan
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
Write-Host "体积：$size MB（含自带 JRE）"
Write-Host "快捷方式：$lnkPath"
Write-Host '日志：%LOCALAPPDATA%\IMServer\logs\im.log'