# MAPA — CLAW Android (`app-claw-main`)

Alcance de este índice: **núcleo del motor** (engine + core + viewmodel) y las pantallas que
tocan el runtime. Ficheros `.kt` de `app/src/main`: **63** (medido el 2026-11-28).
Paquete raíz: `app/src/main/java/com/example/clawcode/`.

Cifras de líneas medidas el 2026-11-28 con `wc -l`. Símbolos verificados con `grep` el mismo día
contra el árbol actual. Ruta y símbolo verificados por separado.

## Capas y dependencias

- `viewmodel/ClawViewModel.kt` → `engine/ClawEngine.kt` → `engine/ProveedorInferencia.kt`
  (implementaciones: `OllamaClient`, `OpenAiCompatibleClient`, `SageClient`).
- `ui/screens/ModelManagerScreen.kt` → `core/model/QwenModelBridgeService.kt` → `ProveedorInferencia`.
- `engine/ClawEngine.kt` → `engine/MobileActionEngine.kt` (lo instancia el ViewModel, no el motor).
- `engine/ClawEngine.kt` → `core/storage/OllamaConfigStore.kt`, `core/storage/SesionesChatStore.kt`,
  `core/storage/ChatHistoryStore.kt`, `core/memory/MemoryStore.kt` (Room).
- Toda la capa `core/` → `data/model/Models.kt` (tipos de datos compartidos).

## Ficheros clave

- `engine/ClawEngine.kt` (2511 líneas) — estado global de la app y orquestación. StateFlows
  expuestos: `tasks`, `memories`, `tools`, `stats`, `ollamaConfig`, `chatAwaitingRuntime`,
  `consoleLogs`, `isCompacting`, `whatsAppMessages`, `jarvisModfile`, `fileAttachments`,
  `chatMessages`, `sesiones`, `sesionActiva`, `hardwareTelemetry`.
  - `class ClawEngine(ollamaClient: ProveedorInferencia, configStore, chatStore, sesionesStore)`.
  - `runLocalInference()` es la única vía de inferencia del chat: aplica el presupuesto de
    contexto, captura una instantánea `RuntimeTurno(config, cliente, modeloResuelto)` y devuelve
    `ResultadoInferencia.Exito/Fallo`; una respuesta tardía no reescribe otro runtime.
  - `chatTurnMutex` serializa chat, acciones rápidas, tareas, compactación y sondeo del puente.
  - `cerebroActivo()` decide el backend según `OllamaConfig.proveedor` (`ollama`,
    `openai-compatible`, `sage`).
- `engine/ProveedorInferencia.kt` (53 líneas) — puerto de cerebro: `nombre`, `chat(...)`,
  `listCompletionModels(...)`, `loadedModelFootprint(...)` y `unloadModel(...)` (con
  implementación por defecto que declara la ausencia del endpoint).
- `engine/OllamaClient.kt` (529 líneas) — cliente HTTP real contra Ollama: `POST /api/chat`
  (`stream`, `think:false`, `num_predict`, `num_ctx`), `GET /api/tags`, `GET /api/ps` y
  `POST /api/generate` con `keep_alive:0` para descargar el modelo.
- `engine/OpenAiCompatibleClient.kt`, `engine/SageClient.kt` — otros dos backends tras el mismo
  puerto. No exponen huella de RAM: devuelven `failure` para que la interfaz diga "sin medir".
- `engine/MobileActionEngine.kt` — acciones de dispositivo y TTS: `executeActionIntent(...)`,
  `parseNaturalLanguageToFunctionCall(prompt)`, `getActionCatalog()`, `launchAppByName(...)`.
- `core/model/QwenModelBridgeService.kt` (484 líneas) — verificación del modelo servido por HTTP.
  `QwenModelBridgeState` (`Unloaded`, `Loading`, `Ready`, `Inferring`, `Error`),
  `QwenTestInferenceResult`, `loadQwenModelAsync(...)`, `runTestInference(...)`,
  `unloadModelAsync()`. `operationMutex` serializa las operaciones; una inferencia completada fija
  el modelo nuevo aunque cancele el footprint. `activeRuntime` identifica el modelo verificado y
  `estadoRuntime` la identidad completa del estado publicado; una instantánea sólo se restaura si
  su origen sigue vigente. `Ready` publica `sizeMb` **y** `sizeOrigin` para no confundir peso en
  disco con RAM cargada.
- `core/download/ModelDownloadManager.kt` (625 líneas) — descarga con OkHttp, `Range` + `If-Range`,
  negociación estricta de `206`/`Content-Range`, reinicio del temporal ante un `200`, sidecar
  `<modelId>.part.meta`, cancelación activa, integridad SHA-256 y sustitución atómica mediante
  `android.system.Os.rename`.
- `core/storage/OllamaConfigStore.kt` — `interface OllamaConfigStore` (`load()`, `save(config)`),
  `InMemoryOllamaConfigStore` y `PrefsOllamaConfigStore(context)`.
- `core/EventBus.kt` — `object EventBus` con `events: SharedFlow<AppEvent>`, `publish(event)`,
  `tryPublish(event)`.
- `viewmodel/ClawViewModel.kt` — `class ClawViewModel(application) : AndroidViewModel`; espeja cada
  StateFlow del motor con `stateIn(WhileSubscribed)`. **Trampa conocida**: un espejo sin
  suscriptor se queda congelado en su valor inicial.
- `data/model/Models.kt` — vocabulario compartido: `TaskStatus`, `Priority`, `AgentTask`,
  `MemoryItem`, `McpTool`, `AgentStats`, `ConsoleLog`, `JarvisModfile`, `ChatMessage`,
  `HardwareTelemetry`, `OllamaConfig`, entre otros.

## Pantallas que tocan el runtime

`ui/screens/`: `JarvisChatScreen`, `DashboardScreen`, `UnifiedConsoleScreen`,
`DiagnosticConsole`, `OpenClawOllamaScreen`, `ModelManagerScreen`, `ConfigModfileScreen`,
`JarvisAgentDesignerScreen`, `ClawLiveScreen`, `SystemPerformanceReportScreen`,
`DiskSpaceManagerScreen`, `MemoryScreen`, `TasksScreen`, `ToolsScreen`, `TerminalScreen`,
`MobileActionsScreen`, `PermissionsScreen`, `AvatarSelectionScreen`.

`service/`: `ClawLiveBackgroundService.kt`, `AnunciadorAccesibilidad.kt`.
`widget/`: `ClawAppWidgetProvider.kt`.

## Puntos de entrada

- `ClawApplication.kt` — `class ClawApplication : Application()`.
- `MainActivity.kt` — `class MainActivity : ComponentActivity()`, `enum class NavigationTab(...)`.

## Verificación sin Android SDK

```bash
cd tools/verify-offsdk
bash compile.sh                 # compila las fuentes REALES del módulo + los arneses
bash run.sh verify.VerifyE2EKt  # ejecuta un arnés concreto
```

Ficheros de arnés en `tools/verify-offsdk/`: **42** (41 en la compilación general y
`VerifyMobileActionReal` aparte). Compilan el Kotlin real del módulo contra stubs funcionales de
Android; `compile.sh` **no** compila las pantallas Compose ni `MainActivity.kt` (eso lo detecta
Gradle). `RuntimeLocal.kt` omite las secciones live cuando Ollama está apagado, sin arrancarlo ni
escanear la red.

Build real de Android (wrapper versionado en el repo):

```bash
./gradlew :app:assembleDebug
```

## Cómo validar este mapa

```bash
grep -c "chatMessages" app/src/main/java/com/example/clawcode/engine/ClawEngine.kt
grep -n "class OllamaClient" app/src/main/java/com/example/clawcode/engine/OllamaClient.kt
grep -rn "ProveedorInferencia" app/src/main/java/com/example/clawcode --include=*.kt
```

Si un grep de símbolo citado falla, la sección está obsoleta: regenerarla antes de volver a usarla.

## Límites de este índice

Índice estático producido por búsqueda: no sabe quién llama a qué dentro de un fichero, ni tipos
resueltos, ni reflexividad. Los ficheros de `ui/` aparecen por su nombre, no por su grafo de
llamadas. La lista de pantallas se comprobó con `ls`, no con navegación en runtime.
