#!/usr/bin/env bash
# JVM regression without Gradle/Android: compiles the real source plus stubs,
# then runs against saved GB18030 fixtures. Used locally and in CI.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
KOTLIN_VERSION="${KOTLIN_VERSION:-1.9.22}"
CACHE_BASE="${XDG_CACHE_HOME:-$HOME/.cache}"
KOTLINC_HOME="$CACHE_BASE/kotlinc"
LIBS="$CACHE_BASE/regression-libs"
mkdir -p "$LIBS" "$CACHE_BASE"

KOTLINC="$KOTLINC_HOME/kotlinc/bin/kotlinc"
if [ ! -x "$KOTLINC" ]; then
  echo "Downloading Kotlin $KOTLIN_VERSION compiler..."
  curl -fsSL \
    "https://github.com/JetBrains/kotlin/releases/download/v$KOTLIN_VERSION/kotlin-compiler-$KOTLIN_VERSION.zip" \
    -o "$CACHE_BASE/kotlinc.zip"
  unzip -q -o "$CACHE_BASE/kotlinc.zip" -d "$KOTLINC_HOME"
fi
chmod +x "$KOTLINC"

fetch() {
  [ -f "$LIBS/$2" ] || curl -fsSL "$1" -o "$LIBS/$2"
}
fetch https://repo1.maven.org/maven2/org/jsoup/jsoup/1.17.2/jsoup-1.17.2.jar jsoup.jar
fetch https://repo1.maven.org/maven2/com/squareup/okhttp3/okhttp/4.12.0/okhttp-4.12.0.jar okhttp.jar
fetch https://repo1.maven.org/maven2/com/squareup/okio/okio-jvm/3.9.0/okio-jvm-3.9.0.jar okio.jar
fetch https://repo1.maven.org/maven2/io/reactivex/rxjava/1.3.8/rxjava-1.3.8.jar rxjava.jar
fetch https://repo1.maven.org/maven2/org/jetbrains/annotations/13.0/annotations-13.0.jar annotations.jar

CP="$LIBS/jsoup.jar:$LIBS/okhttp.jar:$LIBS/okio.jar:$LIBS/rxjava.jar:$LIBS/annotations.jar:$KOTLINC_HOME/kotlinc/lib/kotlin-stdlib.jar"

OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT

# Git Bash / MSYS: JVM tools need Windows paths and ';' separators.
if command -v cygpath >/dev/null 2>&1; then
  SEP=';'
  CP_ARG="$(cygpath -wp "$CP")"
  OUT_ARG="$(cygpath -w "$OUT")"
  SRC_ARG="$(cygpath -w "$ROOT/src/main/kotlin/eu/kanade/tachiyomi/extension/zh/laimanhua/LaiManHua.kt")"
  STUBS_ARG=()
  for f in "$ROOT"/tools/regression/stubs/*.kt; do
    STUBS_ARG+=("$(cygpath -w "$f")")
  done
  TEST_ARG="$(cygpath -w "$ROOT/tools/regression/Regression.kt")"
  FIX_ARG="$(cygpath -w "$ROOT/tools/regression/fixtures")"
else
  SEP=':'
  CP_ARG="$CP"
  OUT_ARG="$OUT"
  SRC_ARG="$ROOT/src/main/kotlin/eu/kanade/tachiyomi/extension/zh/laimanhua/LaiManHua.kt"
  STUBS_ARG=("$ROOT"/tools/regression/stubs/*.kt)
  TEST_ARG="$ROOT/tools/regression/Regression.kt"
  FIX_ARG="$ROOT/tools/regression/fixtures"
fi

# Prefer JAVA_HOME (CI setup-java, local JDKs); fall back to PATH.
if [ -n "${JAVA_HOME:-}" ]; then
  if command -v cygpath >/dev/null 2>&1; then
    JAVA_HOME_UNIX="$(cygpath -u "$JAVA_HOME")"
  else
    JAVA_HOME_UNIX="$JAVA_HOME"
  fi
  JAVA="$JAVA_HOME_UNIX/bin/java"
else
  JAVA="java"
fi
if ! command -v "$JAVA" >/dev/null 2>&1 && [ ! -x "$JAVA" ]; then
  echo "Java not found. Set JAVA_HOME to a JDK 17+ or put java on PATH." >&2
  exit 1
fi

"$KOTLINC" -no-stdlib -no-reflect -jvm-target 17 -classpath "$CP_ARG" -d "$OUT_ARG" \
  "$SRC_ARG" "${STUBS_ARG[@]}" "$TEST_ARG"

"$JAVA" -Dfile.encoding=UTF-8 -cp "$OUT_ARG$SEP$CP_ARG" \
  eu.kanade.tachiyomi.extension.zh.laimanhua.Regression "$FIX_ARG"
