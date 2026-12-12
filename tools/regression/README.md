# JVM regression

Runs the real `LaiManHua.kt` without Android or a device:

- `stubs/` replaces extensions-lib and `android.util.Base64` with minimal JVM stand-ins.
- `fixtures/` holds saved GB18030 pages (detail, chapter, latest, rank, letter, category).
- `Regression.kt` covers search pagination, rank isolation, URL/host boundaries,
  details, chapters, picTree and the error classes.

Requires JDK 17+. If `java` is not on PATH, set `JAVA_HOME` first.

Run locally (Git Bash on Windows or bash on Linux):

```bash
bash tools/regression/run.sh
```

The script downloads Kotlin 1.9.22 and five small jars on first run into
`~/.cache/kotlinc` and `~/.cache/regression-libs`; CI caches the same paths.

Add a case to `Regression.kt` and a saved page to `fixtures/` when fixing a
site-specific bug. Do not hit the live site from this suite.
