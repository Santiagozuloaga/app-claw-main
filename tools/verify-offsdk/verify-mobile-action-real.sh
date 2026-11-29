#!/usr/bin/env bash
# Compila y ejecuta MobileActionEngine.kt REAL contra stubs funcionales de Android.
set -euo pipefail

V="$(cd "$(dirname "$0")" && pwd)"
APP=""
for c in "$V/../../app/src/main/java/com/example/clawcode" "$V/../app-claw-main/app/src/main/java/com/example/clawcode"; do
  if [ -d "$c" ]; then APP="$c"; break; fi
done
[ -n "$APP" ] || { echo "no se localiza el árbol de fuentes del módulo app"; exit 1; }

JAVA="$(find "/c/Program Files/JetBrains" -maxdepth 7 -path '*/jbr/bin/java.exe' -print -quit)"
KOTLINC_JAR="$(find "/c/Program Files/JetBrains" -maxdepth 7 -name kotlin-compiler.jar -print -quit)"
[ -n "$JAVA" ] && [ -n "$KOTLINC_JAR" ] || { echo "no se localiza kotlinc o el JBR de IntelliJ"; exit 1; }
KOTLINC_LIB="$(dirname "$KOTLINC_JAR")"

CP=""
for j in "$V"/libs/*.jar; do
  CP="$CP$(cygpath -w "$j");"
done
CP="${CP%;}"

OUT="$V/out-mobile-real"
rm -rf "$OUT"

SRC=(
  "$APP/data/model/Models.kt"
  "$APP/engine/MobileActionEngine.kt"
  "$V/stub/AndroidApp.kt"
  "$V/stub/AndroidContext.kt"
  "$V/stub/AndroidOs.kt"
  "$V/stub/AndroidPackageManager.kt"
  "$V/stub/AndroidUri.kt"
  "$V/stub/AndroidSpeech.kt"
  "$V/stub/AndroidCamera2.kt"
  "$V/stub/AndroidProviders.kt"
  "$V/stub/AndroidWidget.kt"
  "$V/VerifyMobileActionReal.kt"
)

SRC_WIN=()
for f in "${SRC[@]}"; do
  [ -f "$f" ] || { echo "FALTA FUENTE: $f"; exit 1; }
  SRC_WIN+=("$(cygpath -w "$f")")
done

"$JAVA" -cp "$(cygpath -w "$KOTLINC_JAR")" \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -nowarn -jvm-target 11 \
  -cp "$CP" -d "$(cygpath -w "$OUT")" \
  "${SRC_WIN[@]}"

echo "COMPILACIÓN MOTOR REAL OK"
export MSYS2_ARG_CONV_EXCL="*"
"$JAVA" -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
  -cp "$(cygpath -w "$OUT");$(cygpath -w "$KOTLINC_LIB/kotlin-stdlib.jar");$CP" \
  verify.VerifyMobileActionRealKt
