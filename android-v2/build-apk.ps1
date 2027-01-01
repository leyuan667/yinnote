# 语音笔记 v2（端上识别版）构建脚本 —— 不依赖 Gradle
# 用法： pwsh -File build-apk.ps1
param(
  [string]$SdkRoot = 'C:\Users\ABC\android-build\sdk',
  [string]$JdkHome = '',
  [string]$Out = ''
)

$ErrorActionPreference = 'Continue'
$here  = Split-Path -Parent $MyInvocation.MyCommand.Path
$app   = Split-Path -Parent $here
$build = Join-Path $here 'build'

if (-not $JdkHome) {
  $cand = Get-ChildItem 'C:\Program Files\Microsoft' -Directory -ErrorAction SilentlyContinue |
          Where-Object Name -like 'jdk*' | Select-Object -First 1
  if ($cand) { $JdkHome = $cand.FullName }
}
if (-not $JdkHome -or -not (Test-Path "$JdkHome\bin\javac.exe")) { throw "找不到 JDK，请用 -JdkHome 指定" }
$env:JAVA_HOME = $JdkHome

$bt = Join-Path $SdkRoot 'build-tools\34.0.0'
$platform = Join-Path $SdkRoot 'platforms\android-34\android.jar'
foreach ($f in @("$bt\aapt2.exe", "$bt\zipalign.exe", "$bt\apksigner.bat", "$bt\d8.bat", $platform)) {
  if (-not (Test-Path $f)) { throw "缺少构建组件：$f" }
}
if (-not $Out) { $Out = Join-Path $app 'dist\VoiceNote-2.5.apk' }

Write-Host "JDK      : $JdkHome"
Write-Host "BuildTool: $bt"

if (Test-Path $build) { Remove-Item $build -Recurse -Force }
New-Item -ItemType Directory -Path $build, "$build\gen", "$build\classes", "$build\dex", "$build\assets\www", "$build\lib\arm64-v8a", (Split-Path -Parent $Out) -Force | Out-Null

# ---------- 网页资源（WebView 主界面） ----------
if (Test-Path "$app\public") {
  Copy-Item "$app\public\*" "$build\assets\www" -Recurse -Force
  Write-Host "网页资源：$((Get-ChildItem "$build\assets\www" -Recurse -File).Count) 个文件"
}

# ---------- Obsidian 插件（装进 assets，App 内一键写入用户库） ----------
$pluginSrc = Join-Path $app 'obsidian-plugin'
if (-not (Test-Path $pluginSrc)) { throw "缺少插件目录：$pluginSrc" }
New-Item -ItemType Directory -Path "$build\assets\plugin" -Force | Out-Null
foreach ($n in @('main.js', 'manifest.json')) {
  $pf = Join-Path $pluginSrc $n
  if (-not (Test-Path $pf)) { throw "缺少插件文件：$pf" }
  Copy-Item $pf "$build\assets\plugin" -Force
}
Write-Host "Obsidian 插件：$((Get-ChildItem "$build\assets\plugin" -File).Count) 个文件"

# ---------- native 库 ----------
$jniSrc = Join-Path $app 'android\jniLibs\arm64-v8a'
if (-not (Test-Path $jniSrc)) { throw "缺少 native 库目录：$jniSrc" }
Copy-Item "$jniSrc\*.so" "$build\lib\arm64-v8a" -Force
foreach ($f in Get-ChildItem "$build\lib\arm64-v8a") { Write-Host ("native: {0}  {1:N1} MB" -f $f.Name, ($f.Length/1MB)) }

# ---------- 端上模型（打进 assets，首启自解包到私有目录） ----------
$modelSrc = Join-Path $app 'android\models\sense-voice'
if (-not (Test-Path $modelSrc)) { throw "缺少模型目录：$modelSrc" }
New-Item -ItemType Directory -Path "$build\assets\models\sense-voice" -Force | Out-Null
foreach ($n in @('model.int8.onnx', 'tokens.txt', 'silero_vad.onnx', 'speaker_campplus.onnx')) {
  $sf = Join-Path $modelSrc $n
  if (-not (Test-Path $sf)) { throw "缺少模型文件：$sf" }
  Copy-Item $sf "$build\assets\models\sense-voice" -Force
}
Write-Host ("模型：{0:N1} MB（会一起打进安装包）" -f ((Get-ChildItem "$build\assets\models\sense-voice" | Measure-Object Length -Sum).Sum / 1048576))

# ---------- 1. 编译资源 ----------
& "$bt\aapt2.exe" compile --dir "$here\res" -o "$build\res.zip"
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile 失败' }

# ---------- 2. 链接资源 ----------
& "$bt\aapt2.exe" link -o "$build\base.apk" `
  -I $platform `
  --manifest "$here\AndroidManifest.xml" `
  -R "$build\res.zip" `
  --java "$build\gen" `
  --min-sdk-version 24 --target-sdk-version 34 `
  --auto-add-overlay
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link 失败' }

# ---------- 3. 编译 Java ----------
$libs = @(Get-ChildItem "$here\libs" -Filter *.jar | ForEach-Object FullName)
$cpA = @($platform) + $libs
$srcs = @(Get-ChildItem "$here\src" -Recurse -Filter *.java | ForEach-Object FullName) +
        @(Get-ChildItem "$build\gen" -Recurse -Filter *.java | ForEach-Object FullName)
if ($srcs.Count -eq 0) { throw '没有 Java 源文件' }
& "$JdkHome\bin\javac.exe" -encoding UTF-8 -nowarn -source 11 -target 11 `
  -classpath ($cpA -join ';') -d "$build\classes" $srcs
if ($LASTEXITCODE -ne 0) { throw 'javac 编译失败' }

# ---------- 4. 转 dex（合并 sherpa + kotlin 标准库） ----------
$inputs = @(Get-ChildItem "$build\classes" -Recurse -Filter *.class | ForEach-Object FullName) + $libs
& "$bt\d8.bat" --release --min-api 24 --lib $platform --output "$build\dex" @inputs
if ($LASTEXITCODE -ne 0) { throw 'd8 转 dex 失败' }
$dexFiles = Get-ChildItem "$build\dex" -Filter *.dex
foreach ($d in $dexFiles) { Write-Host ("dex: {0}  {1:N0} KB" -f $d.Name, ($d.Length/1KB)) }

# ---------- 5. 塞进 APK ----------
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::Open("$build\base.apk", 'Update')
try {
  foreach ($d in $dexFiles) {
    $entry = $zip.CreateEntry($d.Name, [System.IO.Compression.CompressionLevel]::NoCompression)
    $s = $entry.Open(); $bytes = [System.IO.File]::ReadAllBytes($d.FullName); $s.Write($bytes, 0, $bytes.Length); $s.Dispose()
  }
  # assets/www + assets/models（模型不压缩：AssetManager 才能按文件描述符直接读，且省解压时间）
  $assetsRoot = (Resolve-Path "$build\assets").Path
  $count = 0
  foreach ($f in Get-ChildItem $assetsRoot -Recurse -File) {
    $rel = $f.FullName.Substring($assetsRoot.Length + 1).Replace('\', '/')
    $store = ($f.Extension -in @('.onnx', '.wav', '.mp3', '.so', '.txt')) -or ($f.Length -gt 8388608)
    $lvl = if ($store) { [System.IO.Compression.CompressionLevel]::NoCompression }
           else { [System.IO.Compression.CompressionLevel]::Optimal }
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
      $zip, $f.FullName, ('assets/' + $rel), $lvl) | Out-Null
    $count++
  }
  # lib/arm64-v8a/*.so
  $libRoot = (Resolve-Path "$build\lib").Path
  foreach ($f in Get-ChildItem $libRoot -Recurse -File) {
    $rel = $f.FullName.Substring($libRoot.Length + 1).Replace('\', '/')
    [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
      $zip, $f.FullName, ('lib/' + $rel), [System.IO.Compression.CompressionLevel]::Optimal) | Out-Null
    $count++
  }
  Write-Host "已写入 $count 个资源/native 条目"
} finally { $zip.Dispose() }

# ---------- 6. 对齐 ----------
& "$bt\zipalign.exe" -f -p 4 "$build\base.apk" "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw 'zipalign 失败' }

# ---------- 7. 签名 ----------
$ks = Join-Path $here 'keystore\voicenote.jks'
if (-not (Test-Path $ks)) { $ks = Join-Path $app 'android\keystore\voicenote.jks' }
# 签名密码从环境变量读取，避免明文写死在脚本里（同 README 中的安全约定）
$pass = $env:APK_SIGN_PASS
if (-not $pass) { throw "缺少签名证书密码：请设置环境变量 APK_SIGN_PASS 后再构建" }
if (-not (Test-Path $ks)) { throw "缺少签名证书：$ks" }
& "$bt\apksigner.bat" sign --ks $ks --ks-pass "pass:$pass" --key-pass "pass:$pass" `
  --v1-signing-enabled true --v2-signing-enabled true --out $Out "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw 'apksigner 签名失败' }

# ---------- 8. 校验 ----------
& "$bt\apksigner.bat" verify --verbose $Out | Select-Object -First 6
& "$bt\aapt2.exe" dump badging $Out 2>$null | Select-String 'package:|application-label:|sdkVersion|targetSdkVersion|launchable-activity'

Write-Host ""
Write-Host ("完成：{0}  ({1:N1} MB)" -f $Out, ((Get-Item $Out).Length / 1048576)) -ForegroundColor Green

