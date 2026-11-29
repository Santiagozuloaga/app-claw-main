# Verificación fuera del SDK de Android

Arnés que compila y ejecuta de verdad las fuentes Kotlin del módulo `app` en una máquina sin
Android SDK, usando el `kotlinc` y el JBR que trae IntelliJ, `stubs` funcionales de Android y un
servidor Ollama falso (`com.sun.net.httpserver`).

- `compile.sh` lista explícitamente los ficheros del proyecto que se compilan: si algo no
  compila, el arnés falla.
- `run.sh verify.<Clase>Kt` ejecuta una batería de asserts `PASS/FAIL` sobre el código real.
- `stub/` sustituye APIs de Android con comportamiento real (SharedPreferences en memoria
  persistente entre instancias, ActivityManager/BatteryManager inyectables, ficheros temporales).
- `libs/` NO está en el repositorio: hacen falta `kotlin-stdlib`, `kotlinx-coroutines-core-jvm`,
  `kotlinx-serialization-{core,json}-jvm`, `okhttp-4.12.0` y `okio-jvm` (mismas versiones que
  `app/build.gradle.kts`). Para `verify.VerifyProjectTestsKt` añades `junit-4.13.2.jar` y
  `hamcrest-core-1.3.jar`, que es lo que permite ejecutar el JUnit del propio proyecto sin Gradle.

La compilación general enumera **41 arneses**; `VerifyMobileActionReal.kt` se compila aparte con
`verify-mobile-action-real.sh` para ejecutar el motor de acciones real, no su stub. La última
corrida, del 2026-11-28, produjo **608 clases**, **1173 PASS, 0 FAIL y 22 SKIP** en 41/41 procesos;
el motor real aportó **16 PASS**. Los resultados detallados están en
`docs/BITACORA_2026-11-11.md`. Las pruebas de no-vacuidad sabotean la conducta cubierta,
recompilan, exigen el FAIL exacto y restauran desde una copia antes de reconfirmar el PASS.

Lo que este arnés **no** puede probar: nada que dependa de Compose (pantallas renderizadas) ni de un
dispositivo. Desde 2026-10-12 hay además un build Android real: `gradlew` + wrapper versionados,
JDK 17 y SDK 35 fuera del control de versiones (`local.properties` está ignorado).
`./gradlew :app:assembleDebug` compila las pantallas que el arnés JVM no toca. Ver
`docs/BUILD_ANDROID.md`.
