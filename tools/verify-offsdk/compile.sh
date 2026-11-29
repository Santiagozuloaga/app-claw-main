#!/usr/bin/env bash
# Compila las fuentes REALES de la app (sin Android SDK) contra stubs mínimos de Android
# y los arneses de verificación. Kotlinc se invoca directamente sobre la JVM porque
# kotlinc.bat destroza el classpath separado por ';' bajo Git Bash.
# Todas las rutas se convierten a formato Windows: java.exe no entiende /c/...
set -euo pipefail

V="$(cd "$(dirname "$0")" && pwd)"
# El arnés vive a la vez en el árbol de trabajo (../app-claw-main) y versionado dentro del repo
# (tools/verify-offsdk). Se resuelve por tanteo para que el mismo fichero funcione en los dos sitios.
APP=""
for c in "$V/../../app/src/main/java/com/example/clawcode" "$V/../app-claw-main/app/src/main/java/com/example/clawcode"; do
  if [ -d "$c" ]; then APP="$c"; break; fi
done
[ -n "$APP" ] || { echo "no se localiza el árbol de fuentes del módulo app"; exit 1; }
# Igual con el árbol de tests del proyecto: versionado en el repo, duplicado en el árbol de trabajo.
TEST=""
for c in "$V/../../app/src/test/java/com/example/clawcode" "$V/../app-claw-main/app/src/test/java/com/example/clawcode"; do
  if [ -d "$c" ]; then TEST="$c"; break; fi
done
[ -n "$TEST" ] || { echo "no se localiza el árbol de tests del módulo app"; exit 1; }
JAVA_HOME="/c/Program Files/JetBrains/IntelliJ IDEA 2026.1.3/jbr"
KOTLINC_JAR="/c/Program Files/JetBrains/IntelliJ IDEA 2026.1.3/plugins/Kotlin/kotlinc/lib/kotlin-compiler.jar"

CP=""
for j in "$V"/libs/*.jar; do
  CP="$CP$(cygpath -w "$j");"
done
CP="${CP%;}"

OUT="$V/out5"
rm -rf "$OUT"

SRC=(
  "$APP/data/model/Models.kt"
  "$APP/core/AppEvent.kt"
  "$APP/core/EventBus.kt"
  "$APP/core/WidgetEventBridge.kt"
  "$APP/core/model/ModelDescriptor.kt"
  "$APP/core/model/QwenModelBridgeService.kt"
  "$APP/core/config/ModelRuntimeConfig.kt"
  "$APP/core/manifest/ManifestParser.kt"
  "$APP/core/repository/ModelRepository.kt"
  "$APP/core/integrity/Sha256Verifier.kt"
  "$APP/core/download/ModelDownloadManager.kt"
  "$APP/core/storage/ModelStorage.kt"
  "$APP/core/storage/OllamaConfigStore.kt"
  "$APP/core/storage/ChatHistoryStore.kt"
  "$APP/core/storage/SesionesChatStore.kt"
  "$APP/core/telemetry/SystemMonitor.kt"
  "$APP/core/memory/MemoryStore.kt"
  # DiskSpaceManager entra en el arnés porque VerifyDiskSpace mide el borrado de caché sobre
  # ficheros reales: sin él, clearCache() podría seguir devolviendo un true no calculado.
  "$APP/core/storage/DiskSpaceManager.kt"
  "$APP/engine/ClawEngine.kt"
  "$APP/engine/OllamaClient.kt"
  "$APP/engine/ProveedorInferencia.kt"
  "$APP/engine/OpenAiCompatibleClient.kt"
  "$APP/engine/SageClient.kt"
  "$APP/ui/util/MarkdownInline.kt"
  "$APP/engine/voice/GatePalabraClave.kt"
  "$APP/viewmodel/ClawViewModel.kt"
  "$V/stub/AndroidApp.kt"
  "$V/stub/AndroidContext.kt"
  # El adaptador real de la bóveda es Room y no compila fuera del SDK; aquí entra su stub.
  "$V/stub/MemoryStorePara.kt"
  "$V/stub/AndroidOs.kt"
  "$V/stub/AndroidSystemOs.kt"
  "$V/stub/Json.kt"
  "$V/stub/AndroidxLifecycle.kt"
  "$V/stub/HardwareTelemetryUtils.kt"
  # Bitmap funcional: la ruta de la cámara (ClawViewModel.recibirCapturaDeCamara) escribe PNGs de
  # verdad, así que los bytes que declara el chat se pueden medir en disco y el fallo se puede forzar.
  "$V/stub/AndroidGraphics.kt"
  # Regla de anuncio de accesibilidad: es Kotlin puro (sin Android), así que entra ejecutable.
  "$APP/service/AnunciadorAccesibilidad.kt"

  "$V/stub/MobileActionEngine.kt"
  "$V/RuntimeLocal.kt"
  "$V/VerifyMain.kt"
  "$V/VerifyE2E.kt"
  "$V/VerifyQwenBridge.kt"
  "$V/VerifyPersistence.kt"
  "$V/VerifyPayload.kt"
  "$V/VerifyQuickActions.kt"
  "$V/VerifyViewModel.kt"
  "$V/VerifyNetSec.kt"
  # Arnés del manifiesto: parsea AndroidManifest.xml y exige consumidor real a cada permiso (tarea #48).
  "$V/VerifyPermisos.kt"
  "$V/VerifyTelemetryLog.kt"
  "$V/VerifyHostHints.kt"
  "$V/VerifyDiagCommands.kt"
  "$V/VerifyChatLoading.kt"
  "$V/VerifyContextBudget.kt"
  # Baseline y regresión de rendimiento del turno: proveedor falso, sin Ollama ni teléfono.
  "$V/VerifyOptimization.kt"
  "$V/VerifyAsyncLoop.kt"
  "$V/VerifyActionResult.kt"
  # Arnés de la captura de cámara real (tarea #58): ejecuta ClawViewModel.recibirCapturaDeCamara
  # contra un Bitmap funcional y fija por fuente el contrato de MainActivity y del motor.
  "$V/VerifyCaptura.kt"
  # Accesibilidad v1 (tarea #52): ejecuta la regla de qué se anuncia y fija por fuente el tendido en
  # MainActivity, el manifiesto sin AccessibilityService y el XML que ya no debe existir.
  "$V/VerifyAccesibilidad.kt"
  "$V/VerifyStreaming.kt"
  "$V/VerifySystemMonitor.kt"
  "$V/VerifyDownload.kt"
  "$V/VerifyManifest.kt"
  "$V/VerifyChatHistory.kt"
  # D9: conversaciones múltiples con historial y modelo por sesión, y migración del hilo único.
  "$V/VerifySesiones.kt"
  "$V/VerifyMemory.kt"
  "$V/VerifyEventBus.kt"
  # Cáscaras de core/ sin instanciadores y valores de fábrica que afirman mediciones; y la
  # limpieza de caché medida sobre ficheros reales.
  "$V/VerifyShells.kt"
  "$V/VerifyDiskSpace.kt"
  "$V/VerifyGrounding.kt"
  "$V/VerifyUiClaims.kt"
  # Barrido del anidamiento LazyColumn-dentro-de-verticalScroll que reventaba al medir (crash
  # capturado en el movil el 18-10 en files/claw_crash_log.txt).
  "$V/VerifyScrollNesting.kt"
  "$V/VerifyMarkdown.kt"
  "$V/VerifySha256.kt"
  "$V/VerifyProviders.kt"
  # Adaptador SAGE contra un servidor falso con el contrato de sage_runtime/web/server.py:577.
  "$V/VerifySage.kt"
  "$V/VerifyVoiceGate.kt"
  "$V/VerifyConnectors.kt"
  # Arnés del barrido de mentiras de motor en engine/** (auditoría 15-10): saludo, semillas de hora,
  # telemetría por el bus, tareas sin ejecutor, cancelación de compactar y stopReason del proveedor.
  "$V/VerificarMotor.kt"
  # AppConnectorManager real, con stubs de PackageManager/Uri/cliente Gemini para poder ejecutarlo.
  "$APP/AppConnectorManager.kt"
  "$V/stub/AndroidPackageManager.kt"
  "$V/stub/AndroidUri.kt"
  "$V/stub/GenerativeAi.kt"
  "$V/VerifyConnectorBehavior.kt"
  # Pruebas JUnit propias ejecutadas con stubs; Gradle sigue verificando la build Android real.
  "$TEST/JarvisVoiceUnitTest.kt"
  "$TEST/ChatRealInferenceTest.kt"
  "$TEST/RealOllamaIntegrationTest.kt"
  "$V/VerifyProjectTests.kt"
)

SRC_WIN=()
for f in "${SRC[@]}"; do
  [ -f "$f" ] || { echo "FALTA FUENTE: $f"; exit 1; }
  SRC_WIN+=("$(cygpath -w "$f")")
done

"$JAVA_HOME/bin/java.exe" -cp "$(cygpath -w "$KOTLINC_JAR")" \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -nowarn -jvm-target 11 \
  -cp "$CP" -d "$(cygpath -w "$OUT")" \
  "${SRC_WIN[@]}"

echo "COMPILACIÓN OK"
find "$OUT" -name '*.class' | wc -l
