package com.example.clawcode.data.model

enum class TaskStatus {
    RUNNING, COMPLETED, PENDING, ERROR
}

enum class Priority {
    LOW, MEDIUM, HIGH, CRITICAL
}

data class AgentTask(
    val id: String,
    val title: String,
    val description: String,
    val agentName: String,
    val status: TaskStatus,
    val priority: Priority,
    val progress: Float, // 0.0f to 1.0f
    val createdAt: String,
    val logs: List<String> = emptyList()
)

data class MemoryItem(
    val id: String,
    val key: String,
    val category: String, // Core, Context, Skill, Session
    val value: String,
    val tokenCount: Int,
    val isCompacted: Boolean = false,
    val updatedAt: String
)

data class McpTool(
    val id: String,
    val name: String,
    val description: String,
    val category: String,
    val isEnabled: Boolean = true,
    // Cero = "sin medición". Estos dos campos eran de las pocas cifras de fábrica que quedaban:
    // `latencyMs = 12` se pintaba como latencia observada del conector cuando todavía no se le
    // había llamado ninguna vez. Nadie escribe aquí tras una llamada real, así que cualquier
    // valor de fábrica distinto de 0 es una afirmación falsa por construcción.
    val callCount: Int = 0,
    val latencyMs: Int = 0
)

// Cero significa "sin actividad medida". Antes estos valores de fabrica (4 agentes, 28 tareas,
// 14250 tokens, ratio 0,68 y un "OPERATIONAL" que nadie recalculaba) eran la unica cifra que
// alguna vez podia salir de aqui sin haber sido producida por el motor.
data class AgentStats(
    val activeAgents: Int = 0,
    val totalTasks: Int = 0,
    val completedTasks: Int = 0,
    val totalMemoryTokens: Int = 0,
    val compactionRatio: Float = 0f,
    val systemStatus: String = "SIN MEDIR"
)

data class ConsoleLog(
    val id: String,
    val timestamp: String,
    val sender: String, // User, ClawAgent, ToolExecutor, MemoryEngine
    val message: String,
    val isCode: Boolean = false
)

enum class MobileActionCategory {
    MESSAGING, EMAIL, PRODUCTIVITY, CALENDAR, SYSTEM, NAVIGATION, CONTACTS, APP_LAUNCHER, MULTIMEDIA, AUTOMATION
}

data class InstalledApp(
    val appName: String,
    val packageName: String,
    val categoryName: String = "Application",
    val isSystemApp: Boolean = false
)

enum class ModelTaskMode(val displayName: String) {
    CODING_TERMINAL("Desarrollo y Terminal"),
    REASONING_CHAT("Razonamiento y Chat"),
    MULTIMEDIA_VISION("Análisis Visión"),
    AUTOMATION_MOBILE("Acciones y OS"),
    IDLE_STANDBY("Modo Reposo")
}

enum class AgentPersonality(val displayName: String, val tag: String) {
    JARVIS_ANALYST("JARVIS Analista", "Equilibrado, Cian y Púrpura"),
    CYBERPUNK_HACKER("Cyberpunk Hacker", "Verde Matrix Terminal"),
    ZEN_COUNSELOR("Consejero Zen", "Lila y Azul Mente Calma"),
    TURBO_OPTIMIZER("Optimizador Turbo", "Ámbar Fuego y Carmesí")
}

enum class CustomThemeColorPreset(
    val displayName: String,
    val hexColor: String,
    val description: String
) {
    CYAN("Cian Eléctrico", "#00F0FF", "Derivados suaves (Cian Mente) y fuertes (Cobalto Profundo)"),
    EMERALD("Esmeralda Matrix", "#00FF66", "Derivados suaves (Menta Liger) y fuertes (Bosque Oscuro)"),
    PURPLE("Púrpura Neón", "#9D4EDD", "Derivados suaves (Lila Lavanda) y fuertes (Violeta Noche)"),
    AMBER("Ámbar Fuego", "#FF9100", "Derivados suaves (Crema Dorado) y fuertes (Naranja Escarlata)"),
    CRIMSON("Rojo Carmesí", "#FF1744", "Derivados suaves (Coral Rosado) y fuertes (Borgoña Intenso)"),
    PINK("Rosa Neón", "#FF2A6D", "Derivados suaves (Fucsia Pastel) y fuertes (Magenta Oscuro)"),
    ROYAL_BLUE("Azul Real", "#0088FF", "Derivados suaves (Celeste Agua) y fuertes (Azul Marino)"),
    GOLD("Dorado Neón", "#FFD700", "Derivados suaves (Amarillo Sol) y fuertes (Ámbar Oscuro)")
}

enum class ThermalState(val displayName: String) {
    COOL("Temperatura Óptima (< 35°C)"),
    WARM("Dispositivo Tibio (35 - 41.9°C)"),
    HOT_THROTTLE("Alerta Térmica (>= 42°C)")
}

data class JarvisModfile(
    val id: String = "modfile-1",
    val agentName: String = "JARVIS_Claw_Standard",
    val baseModel: String = "Runtime HTTP externo (la app no trae pesos embebidos)",
    val systemPrompt: String = """
    You are JARVIS, an assistant whose reasoning is served by an external Ollama runtime reached over HTTP;
    this Android app embeds no model weights and performs no on-device NPU/LiteRT/GGUF inference.
    You can trigger Android system intents: when the user asks to open apps, send emails, schedule meetings,
    create notion notes, or speak, execute the corresponding Mobile Action.
    When asked how or where you run, describe only what the configured host and model can actually do, and say
    plainly if the runtime did not answer instead of inventing an on-device answer.
    """.trimIndent(),
    val temperature: Float = 0.7f,
    val topP: Float = 0.9f,
    val stopTokens: List<String> = listOf("<|im_end|>", "</s>", "[END]"),
    val enableVoiceTTS: Boolean = true,
    val enableWakeWord: Boolean = true,
    val wakeWord: String = "Jarvis",
    val voiceStyle: String = "Voz 1",
    val pitchMultiplier: Float = 1.0f,
    val speechRateMultiplier: Float = 1.0f,
    val personality: AgentPersonality = AgentPersonality.JARVIS_ANALYST,
    val currentTaskMode: ModelTaskMode = ModelTaskMode.IDLE_STANDBY,
    val useAutoDynamicTheme: Boolean = true,
    val customThemeColorPreset: CustomThemeColorPreset = CustomThemeColorPreset.CYAN,
    val selectedAvatarId: Int = 1
)

data class TaskPerformanceMetrics(
    val timeLabel: String,
    val successRatePct: Float, // 0 to 100
    val avgDurationSeconds: Float,
    val totalCompleted: Int,
    val totalFailed: Int
)

data class FileAttachmentItem(
    val id: String,
    val fileName: String,
    val fileType: String, // PDF, Image, Code, JSON, Audio
    val sizeKb: Int,
    val contentSummary: String,
    val isParsedByJarvis: Boolean = true
)

data class MobileActionDef(
    val id: String,
    val name: String,
    val category: MobileActionCategory,
    val description: String,
    val sampleUtterance: String,
    val functionSchemaJson: String,
    val intentAction: String
)

data class WhatsAppMessage(
    val id: String,
    val senderPhone: String,
    val senderName: String,
    val content: String,
    val timestamp: String,
    val actionTriggered: String? = null,
    val responseSent: String? = null
)

data class ChatMessage(
    val id: String,
    val sender: String, // "USER" or "JARVIS"
    val text: String,
    val timestamp: String,
    val attachedFile: String? = null,
    val attachedImageUri: String? = null,
    val isActionExecuted: Boolean = false,
    val actionExecutedName: String? = null
)

data class HardwareTelemetry(
    // 0 = sin medir. El 24 de fábrica se mostraba como carga de CPU real antes de cualquier sondeo.
    val cpuUsagePercent: Int = 0,
    val cpuCores: Int = Runtime.getRuntime().availableProcessors(),
    // Nada de esta build ejecuta inferencia en NPU/GPU; el antiguo "LiteRT Vulkan (NPU/Adreno)"
    // describía un acelerador que la app no tiene ni consulta.
    val npuGpuAccelerator: String = "Ninguno (esta build no acelera inferencia en NPU/GPU)",
    val ramUsedGb: Float = 0f,
    val ramTotalGb: Float = 0f,
    val batteryLevelPercent: Int = -1,
    val batteryTemperatureC: Float = -1f,
    // 0 hasta que una inferencia real lo mida: el antiguo 42.8f de fábrica se mostraba
    // en el Dashboard como si fuera una velocidad obtenida del modelo.
    val tokensPerSecond: Float = 0f,
    // Instantánea anterior de /proc/stat, necesaria para calcular la carga como delta entre
    // dos sondeos. 0 = todavía sin lectura previa.
    val cpuTotalJiffies: Long = 0L,
    val cpuIdleJiffies: Long = 0L,
    // 0 = sin medir. El valor de la tarjeta "Tokens" lo publica el runtime en /api/ps; antes venía
    // fijado en 16384, que no correspondía a ningún modelo cargado.
    val totalContextTokens: Int = 0
)

data class SearchGroundingSource(
    val title: String,
    val url: String,
    val snippet: String
)

data class SearchGroundingResult(
    val id: String = java.util.UUID.randomUUID().toString(),
    val query: String,
    val summaryText: String,
    val sources: List<SearchGroundingSource>,
    val timestamp: String,
    val isGroundingActive: Boolean = true
)

data class OllamaConfig(
    // 127.0.0.1 es la via que funciona en un telefono real con `adb reverse tcp:11434`. El alias
    // del emulador (10.0.2.2) no existe fuera de ese emulador, y era el valor con el que la app
    // arrancaba de fabrica: en el Vivo el primer turno moria con ConnectException.
    val hostUrl: String = "http://127.0.0.1:11434",
    val modelName: String = "qwen3.5:custom-claw",
    val openClawWebhookUrl: String = "https://api.openclaw.io/v1/whatsapp/webhook",
    // La app no tiene runtime en proceso: el valor de fábrica no puede decir "local".
    // El usuario sigue pudiendo marcarlo en Ajustes ("Procesamiento Local").
    val useOnDeviceLiteRTFallback: Boolean = false,
    // Qué backend sirve cada turno. "ollama" es el valor de fábrica, pero que exista el otro
    // valor y el motor lo respete es lo que cumple la regla escrita del proyecto: "ninguna
    // decisión debe depender exclusivamente de Ollama".
    val proveedor: String = PROVEEDOR_OLLAMA,
    // Necesaria para cualquier endpoint compatible que pida Bearer. Se guarda en
    // SharedPreferences de la app (privadas del usuario, accesibles solo con root o en debug):
    // aquí no hay Keystore ni EncryptedSharedPreferences en las dependencias, así que decir
    // "guardada, sin cifrar" es lo honesto en vez de fingir un cifrado que no existe.
    val apiKey: String = "",
    // false = todavía sin sondear. Este valor de fábrica era el último sitio que afirmaba
    // "Conectado" sin haber hecho una petición: `ClawEngine` arranca con `OllamaConfig()` cuando no
    // hay configuración persistida, y la pantalla Terminal leía el badge CONECTADO antes del primer
    // turno. `PrefsOllamaConfigStore.load()` ya restauraba false por el mismo motivo; ahora la
    // fábrica coincide con lo que la pantalla afirma (isConnected sólo lo pone a true una inferencia
    // real, ver ClawEngine.sondaRuntime).
    val isConnected: Boolean = false
) {
    companion object {
        const val PROVEEDOR_OLLAMA = "ollama"
        const val PROVEEDOR_OPENAI = "openai-compatible"
        const val PROVEEDOR_SAGE = "sage"

        /** Los únicos valores que la UI puede ofrecer: nada de aceptar cadenas sueltas. */
        val PROVEEDORES = listOf(PROVEEDOR_OLLAMA, PROVEEDOR_OPENAI, PROVEEDOR_SAGE)

        fun esProveedorValido(valor: String): Boolean = valor in PROVEEDORES

        /** Un valor desconocido se muestra tal cual: disfrazarlo de uno conocido sería mentir. */
        fun etiquetaProveedor(valor: String): String = when (valor) {
            PROVEEDOR_OLLAMA -> "Ollama"
            PROVEEDOR_OPENAI -> "OpenAI-compatible"
            PROVEEDOR_SAGE -> "SAGE"
            else -> valor
        }
    }
}

