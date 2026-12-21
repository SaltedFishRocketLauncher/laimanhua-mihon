# JVM regression

Runs the real `LaiManHua.kt` without Android or a device:

- `stubs/` replaces extensions-lib and `android.util.Base64` with minimal JVM stand-ins.
- `fixtures/` holds saved GB18030 pages and live UTF-8 search pages (including pagination and no results).
- `Regression.kt` covers live search pagination, rank isolation, URL/host boundaries,
  details, chapters, picTree and the error classes.

Requires JDK 17+. If `java` is not on PATH, set `JAVA_HOME` first.

Run locally:

```bash
bash tools/regression/run.sh          # Linux / macOS / Git Bash
```

```powershell
pwsh tools/regression/run.ps1         # Windows，无需 bash
pwsh tools/regression/run.ps1 -JdkPath "C:\path\to\jdk" -KotlinJar "C:\path\to\kotlin-compiler-1.9.22.jar"
```

`run.ps1` 用同一份缓存目录（`~/.cache/kotlinc`、`~/.cache/regression-libs`），CI 缓存的也是这两个路径。
首次运行会下载 Kotlin 编译器与依赖 jar；编译器进程本身需要 stdlib / reflect / trove4j。

Add a case to `Regression.kt` and a saved page to `fixtures/` when fixing a
site-specific bug. Do not hit the live site from this suite.
