#!/usr/bin/env pwsh
# Windows 入口：与 run.sh 等价，直接调 kotlinc 编译器 jar，不依赖 bash/cygpath。
# 用法：pwsh tools/regression/run.ps1
#   可选 -JdkPath / -KotlinJar 指定现成工具链；缺省从 JAVA_HOME 与 ~/.cache 查找，找不到就下载。
[CmdletBinding()]
param(
    [string]$JdkPath,
    [string]$KotlinJar
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$KotlinVersion = if ($env:KOTLIN_VERSION) { $env:KOTLIN_VERSION } else { '1.9.22' }
$Root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$CacheBase = if ($env:XDG_CACHE_HOME) { $env:XDG_CACHE_HOME } else { Join-Path $HOME '.cache' }
$Libs = Join-Path $CacheBase 'regression-libs'
$KotlinCache = Join-Path $CacheBase 'kotlinc'
New-Item -ItemType Directory -Force -Path $Libs, $KotlinCache | Out-Null

# ---- java ----
if (-not $JdkPath -and $env:JAVA_HOME) { $JdkPath = $env:JAVA_HOME }
if (-not $JdkPath) {
    $cmd = Get-Command java.exe -ErrorAction SilentlyContinue
    if ($cmd) { $JdkPath = Split-Path (Split-Path $cmd.Source -Parent) -Parent }
}
if (-not $JdkPath -or -not (Test-Path (Join-Path $JdkPath 'bin\java.exe'))) {
    throw "找不到 JDK。请设置 JAVA_HOME，或用 -JdkPath 指定 JDK 17+ 目录。"
}
$Java = Join-Path $JdkPath 'bin\java.exe'

# ---- kotlin compiler ----
# kotlin-compiler.jar 本身不含 stdlib/reflect/trove，编译器进程需要它们才能启动。
if (-not $KotlinJar) {
    $KotlinJar = Join-Path $KotlinCache "kotlin-compiler-$KotlinVersion.jar"
    if (-not (Test-Path $KotlinJar)) {
        Write-Host "下载 Kotlin $KotlinVersion 编译器..."
        Invoke-WebRequest -UseBasicParsing -Uri `
            "https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-compiler/$KotlinVersion/kotlin-compiler-$KotlinVersion.jar" `
            -OutFile $KotlinJar
    }
}
$compilerJars = @($KotlinJar)
$compilerSupport = @{
    "kotlin-stdlib-$KotlinVersion.jar"  = "https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/$KotlinVersion/kotlin-stdlib-$KotlinVersion.jar"
    "kotlin-reflect-$KotlinVersion.jar" = "https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-reflect/$KotlinVersion/kotlin-reflect-$KotlinVersion.jar"
    'trove4j-1.0.20200330.jar'          = 'https://repo1.maven.org/maven2/org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330.jar'
    # 代码生成阶段会写入 org.jetbrains.annotations.NotNull，缺它编译器直接崩在 IR lowering。
    'annotations-13.0.jar'              = 'https://repo1.maven.org/maven2/org/jetbrains/annotations/13.0/annotations-13.0.jar'
}
foreach ($name in $compilerSupport.Keys) {
    $dest = Join-Path $Libs $name
    if (-not (Test-Path $dest)) { Invoke-WebRequest -UseBasicParsing -Uri $compilerSupport[$name] -OutFile $dest }
    $compilerJars += $dest
}
$compilerCp = $compilerJars -join ';'

# ---- 依赖 jar ----
$deps = @{
    'jsoup-1.17.2.jar'     = 'https://repo1.maven.org/maven2/org/jsoup/jsoup/1.17.2/jsoup-1.17.2.jar'
    'okhttp-4.12.0.jar'    = 'https://repo1.maven.org/maven2/com/squareup/okhttp3/okhttp/4.12.0/okhttp-4.12.0.jar'
    'okio-jvm-3.9.0.jar'   = 'https://repo1.maven.org/maven2/com/squareup/okio/okio-jvm/3.9.0/okio-jvm-3.9.0.jar'
    'rxjava-1.3.8.jar'     = 'https://repo1.maven.org/maven2/io/reactivex/rxjava/1.3.8/rxjava-1.3.8.jar'
    'annotations-13.0.jar' = 'https://repo1.maven.org/maven2/org/jetbrains/annotations/13.0/annotations-13.0.jar'
    'kotlin-stdlib-1.9.22.jar' = "https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-stdlib/$KotlinVersion/kotlin-stdlib-$KotlinVersion.jar"
}
$classpath = @()
foreach ($name in $deps.Keys) {
    $dest = Join-Path $Libs $name
    if (-not (Test-Path $dest)) { Invoke-WebRequest -UseBasicParsing -Uri $deps[$name] -OutFile $dest }
    $classpath += $dest
}
$classpathStr = $classpath -join ';'

# ---- 编译 ----
$src = Join-Path $Root 'src\main\kotlin\eu\kanade\tachiyomi\extension\zh\laimanhua\LaiManHua.kt'
$stubs = @(Get-ChildItem -Path (Join-Path $PSScriptRoot 'stubs\*.kt') | ForEach-Object { $_.FullName })
$test = Join-Path $PSScriptRoot 'Regression.kt'
$out = Join-Path ([IO.Path]::GetTempPath()) ("lmh-regression-" + [Guid]::NewGuid().ToString('N').Substring(0, 8))
New-Item -ItemType Directory -Force -Path $out | Out-Null

# 必须预置失败值：下面编译失败会 throw 跳过 $code 赋值，
# 未初始化时 finally 之后的 exit $code 拿到 $null —— 进程静默退出 0，
# CI 会把编译失败当成回归通过。
$code = 1

try {
    Write-Host "编译真实源码 + 桩 + 回归用例..."
    & $Java -Xmx2g -cp $compilerCp org.jetbrains.kotlin.cli.jvm.K2JVMCompiler `
        -no-stdlib -no-reflect -jvm-target 17 `
        -classpath $classpathStr -d $out `
        $src @stubs $test
    if ($LASTEXITCODE -ne 0) { throw "Kotlin 编译失败（exit $LASTEXITCODE）" }

    Write-Host "运行回归..."
    # -Dfile.encoding 必须整体作为单个参数，拆开会被当成 classpath 片段。
    & $Java '-Dfile.encoding=UTF-8' -cp "$out;$classpathStr" `
        eu.kanade.tachiyomi.extension.zh.laimanhua.Regression (Join-Path $PSScriptRoot 'fixtures')
    $code = $LASTEXITCODE
} finally {
    Remove-Item -Recurse -Force $out -ErrorAction SilentlyContinue
}
exit $code
