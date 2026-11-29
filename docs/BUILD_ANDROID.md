# Compilar y probar CLAW Android en esta máquina

Estado comprobado el **2026-11-28**: el toolchain Android está instalado, el wrapper está versionado y
`:app:assembleDebug` terminó con `BUILD SUCCESSFUL`. El APK resultado se compiló con JDK 17 y SDK 35.
Esto **no** sustituye la verificación visual ni conductual en el teléfono: #15, #31, #57 y #59
siguen pendientes de dispositivo.

## Toolchain instalado

| Pieza | Ruta | Versión comprobada |
|---|---|---|
| JDK | `C:/Users/Admin/android-tools/jdk-17.0.21.1+2` | Temurin 17.0.21.1+2 |
| Android SDK | `C:/Users/Admin/android-tools/sdk` | platform 35 y build-tools 35.0.0 |
| Gradle | `gradle/wrapper/gradle-wrapper.properties` | 8.11.1 |
| Kotlin de la app | `gradle/libs.versions.toml` | 2.0.21 |
| Kotlin CLI del IDE | `IntelliJ IDEA 2026.1.3/plugins/Kotlin/kotlinc` | 2.3.10, sólo para `tools/verify-offsdk` |
| Ollama en el PC | `http://127.0.0.1:11434` | 0.34.4; apagado en la ronda de optimización |

`local.properties` apunta al SDK anterior. Java 8 sigue en el `PATH` general de la máquina: para
compilar hay que fijar `JAVA_HOME` explícitamente, como en el comando de abajo.

## Compilar el APK

Desde la raíz del repo, en Git Bash:

```bash
export JAVA_HOME="C:/Users/Admin/android-tools/jdk-17.0.21.1+2"
export PATH="$JAVA_HOME/bin:$PATH"
./gradlew :app:assembleDebug
```

Salida esperada y ya obtenida en esta ronda:

```text
BUILD SUCCESSFUL
app/build/outputs/apk/debug/app-debug.apk
```

APK final del cierre del 2026-11-28: **29.869.301 bytes**, generado a las
**20:55:54 (-05:00)**; SHA-256
`c789af2f16d67c32ccad89b47ae4960551670f1d85d0a4882dd467a139356adc`.
La compilación terminó con `BUILD SUCCESSFUL in 11m 30s`: **36 tareas accionables**, 5 ejecutadas
y 31 actualizadas. Este log incremental no emitió avisos. Ningún fichero de `app/src/main` es más
reciente que el APK, así que el artefacto cubre el aislamiento de runtime de Qwen, la negociación y
relevo de descargas, el motor, streaming y Compose. Log:
`C:/Users/Admin/AppData/Local/Temp/claw-build-final-20261128.log`.

## Verificación off-SDK

Estos arneses compilan y ejecutan las fuentes Kotlin reales contra stubs funcionales de Android.
No compilan las pantallas Compose ni `MainActivity.kt`; para eso está Gradle. Deben ejecutarse desde
su propio directorio porque varias pruebas resuelven rutas relativas:

```bash
cd tools/verify-offsdk
bash compile.sh
bash run.sh verify.VerifyStreamingKt
bash run.sh verify.VerifyConnectorsKt
bash run.sh verify.VerificarMotorKt
bash run.sh verify.VerifyOptimizationKt
bash run.sh verify.VerifyPersistenceKt
bash run.sh verify.VerifyQwenBridgeKt
```

La compilación general comprende **41 arneses** (40 con aserciones + `VerifyTelemetryLog`, que sólo
imprime un diagnóstico). `VerifyMobileActionReal` se compila aparte y ejecuta el motor de acciones
real. Con Ollama apagado, las secciones live imprimen `SKIP` y terminan con código 0; las pruebas
deterministas continúan ejecutándose. `RuntimeLocal.kt` sólo sondea loopback por defecto y nunca
arranca Ollama. El total de asserts y el resultado de la última corrida quedan registrados en
`docs/BITACORA_2026-11-11.md`; no se sustituye por una cifra heredada.

## Teléfono por USB y túnel adb

Sin abrir la LAN ni tocar el firewall:

```bat
adb devices
adb reverse tcp:11434 tcp:11434
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

En **Ajustes → Ollama** de la app se usa `http://127.0.0.1:11434`, que también es el host de fábrica.
`res/xml/network_security_config.xml` autoriza HTTP en claro sólo para loopback. Al terminar:

```bat
adb reverse --remove-all
```

Las alternativas siguen siendo: ejecutar Ollama en el propio teléfono, o configurar una IP LAN. La
segunda exige recompilar la lista de cleartext y arrancar Ollama con `OLLAMA_HOST=0.0.0.0:11434`;
no es la ruta recomendada aquí.

## Qué comprobar en el dispositivo

1. Chat: la burbuja crece mientras llega NDJSON y antes del primer token se ve el estado de espera.
2. Micrófono vacío: no publica turno ni petición; consola `[INPUT_REJECTED]`.
3. Dos envíos rápidos: `USER, JARVIS, USER, JARVIS`, nunca dos turnos simultáneos.
4. `/sys` y `/diag`: sin cifras inventadas; CPU como delta de `/proc/stat`; batería/RAM sin medir
   hasta que exista una lectura real.
5. `/bridge`: `Estado del socket: NUNCA ABIERTO`; la demo local no afirma envíos.
6. Reinicio de app: el historial vuelve desde las preferencias.
7. Ollama caído: una sola burbuja con `[Runtime local sin respuesta]` y la pista del host correcto.
8. Herramientas: los estados verificados se distinguen de los interruptores activados; una
   herramienta sin sonda queda «sin verificar».
9. Voz: confirmar en pantalla el botón «Probar Voz JARVIS» (#59).
