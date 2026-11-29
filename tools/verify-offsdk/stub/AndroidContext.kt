package android.content

import android.app.ActivityManager
import android.os.BatteryManager

/**
 * STUB SOLO PARA VERIFICACIÓN FUERA DE ANDROID. NO forma parte de la app.
 *
 * Sustituye android.content.Context y android.content.SharedPreferences. A diferencia de
 * un stub vacío, aquí SharedPreferences es FUNCIONAL (mapa en memoria compartido por
 * nombre de fichero), de modo que la persistencia se puede probar de verdad: lo que escribe
 * un ClawEngine lo lee otro ClawEngine construido después, igual que en un reinicio real.
 */
open class Context {

    open val applicationContext: Context get() = this

    fun getSharedPreferences(name: String, mode: Int): SharedPreferences = FakePrefsDisk.open(name)

    // Suficientes para SystemMonitor: el registro de batería devuelve el Intent pegajoso real
    // y getSystemService entrega el ActivityManager del sistema.
    open fun registerReceiver(receiver: Any?, filter: IntentFilter): Intent? = FakeSystemServices.batteryIntent
    open fun getSystemService(name: String): Any? = FakeSystemServices.activityManager
    open val contentResolver: ContentResolver get() = ContentResolver()

    // Suficiente para AppConnectorManager: esAppInstalada() sólo necesita que getPackageInfo lance
    // NameNotFoundException cuando el paquete no está, y startActivity() registra el Intent enviado.
    open val packageManager: android.content.pm.PackageManager get() = android.content.pm.FakePackages.manager
    open fun startActivity(intent: Intent) { FakeSystemServices.ultimIntent = intent }

    // Directorios reales de cara al código de la app: ModelStorage/ModelDownloadManager escriben
    // y leen ficheros de verdad, así que la descarga se puede verificar con bytes reales.
    val filesDir: java.io.File get() = FakeFileDirs.forContext(this)
    // Nullable igual que el Context real: el código de la app tiene que poder tomar la rama de
    // "almacén externo no disponible" aunque el arnés siempre entregue carpeta.
    open fun getExternalFilesDir(@Suppress("UNUSED_PARAMETER") type: String?): java.io.File? =
        FakeFileDirs.forContext(this)

    // Las tres cachés que DiskSpaceManager vacía: carpetas reales bajo la raíz del Context, para que
    // deleteRecursively() borre ficheros de verdad y el arnés pueda medir los bytes liberados.
    val cacheDir: java.io.File get() = FakeFileDirs.subDir(this, "cache")
    open val externalCacheDir: java.io.File? get() = FakeFileDirs.subDir(this, "external-cache")
    open val codeCacheDir: java.io.File get() = FakeFileDirs.subDir(this, "code-cache")

    companion object {
        const val MODE_PRIVATE = 0
        const val ACTIVITY_SERVICE = "activity"
        const val CAMERA_SERVICE = "camera"
    }
}

class ContentResolver

/** Carpeta temporal por instancia de Context; sustituye a /data/data/... en el arnés. */
object FakeFileDirs {

    private val dirs = mutableMapOf<Int, java.io.File>()

    @Synchronized
    fun forContext(context: Context): java.io.File =
        dirs.getOrPut(System.identityHashCode(context)) {
            java.io.File(System.getProperty("java.io.tmpdir"), "claw-harness-${System.nanoTime()}").apply { mkdirs() }
        }

    @Synchronized
    fun subDir(context: Context, nombre: String): java.io.File =
        java.io.File(forContext(context), nombre).apply { mkdirs() }

    @Synchronized
    fun clearAll() {
        dirs.values.forEach { it.deleteRecursively() }
        dirs.clear()
    }
}

/** android.content.Intent / IntentFilter mínimos, con extras y categorías para el motor de acciones. */
class Intent(private val extras: Map<String, Any?> = emptyMap()) {

    private val extrasMutables = linkedMapOf<String, Any?>()
    private val categories = linkedSetOf<String>()

    constructor(action: String) : this(emptyMap()) {
        this.action = action
    }

    constructor(action: String, data: android.net.Uri?) : this(emptyMap()) {
        this.action = action
        this.data = data
    }

    var action: String? = null
    var data: android.net.Uri? = null
    var type: String? = null
    var packageName: String? = null
    var flags: Int = 0

    fun getIntExtra(name: String, defaultValue: Int): Int =
        (extras[name] ?: extrasMutables[name]) as? Int ?: defaultValue

    fun getStringExtra(name: String, defaultValue: String?): String? =
        (extrasMutables[name] ?: extras[name]) as? String ?: defaultValue

    fun putExtra(name: String, value: String): Intent {
        extrasMutables[name] = value
        return this
    }

    fun setPackage(nombre: String) { packageName = nombre }

    fun addCategory(category: String) { categories += category }

    fun hasCategory(category: String): Boolean = category in categories

    fun getCategories(): Set<String> = categories.toSet()

    fun addFlags(f: Int) { flags = flags or f }

    companion object {
        const val ACTION_BATTERY_CHANGED = "android.intent.action.BATTERY_CHANGED"
        const val ACTION_MAIN = "android.intent.action.MAIN"
        const val ACTION_VIEW = "android.intent.action.VIEW"
        const val ACTION_SENDTO = "android.intent.action.SENDTO"
        const val ACTION_INSERT = "android.intent.action.INSERT"
        const val CATEGORY_LAUNCHER = "android.intent.category.LAUNCHER"
        const val EXTRA_SUBJECT = "android.intent.extra.SUBJECT"
        const val EXTRA_TEXT = "android.intent.extra.TEXT"
        const val FLAG_ACTIVITY_NEW_TASK = 0x10000000
    }
}

class IntentFilter(@Suppress("UNUSED_PARAMETER") action: String)

/** Puntos de inyección del arnés: cada test pone la batería y la RAM que quiere ver. */
object FakeSystemServices {

    var batteryIntent: Intent? = null
    var ultimIntent: Intent? = null
    val activityManager: ActivityManager = ActivityManager()

    fun setBattery(level: Int, scale: Int, temperatureTenths: Int) {
        batteryIntent = Intent(
            mapOf(
                BatteryManager.EXTRA_LEVEL to level,
                BatteryManager.EXTRA_SCALE to scale,
                BatteryManager.EXTRA_TEMPERATURE to temperatureTenths
            )
        )
    }

    fun setMemory(totalBytes: Long, availableBytes: Long) {
        activityManager.totalMemBytes = totalBytes
        activityManager.availMemBytes = availableBytes
    }

    fun reset() {
        batteryIntent = null
        ultimIntent = null
        activityManager.totalMemBytes = 0L
        activityManager.availMemBytes = 0L
    }
}

interface SharedPreferences {

    fun contains(key: String): Boolean

    fun getString(key: String, defValue: String?): String?

    fun getBoolean(key: String, defValue: Boolean): Boolean

    fun edit(): SharedPreferences.Editor

    interface Editor {
        fun putString(key: String, value: String?): SharedPreferences.Editor
        fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor
        fun remove(key: String): SharedPreferences.Editor
        fun apply()
    }
}

/** Emula el XML de SharedPreferences en disco: sobrevive a nuevas instancias de Context. */
object FakePrefsDisk {

    private val files = mutableMapOf<String, MutableMap<String, Any?>>()

    fun open(name: String): SharedPreferences =
        FakeSharedPreferences(files.getOrPut(name) { mutableMapOf() })

    fun snapshot(name: String): Map<String, Any?> = files[name].orEmpty().toMap()

    fun reset() = files.clear()
}

private class FakeSharedPreferences(
    private val backing: MutableMap<String, Any?>
) : SharedPreferences {

    override fun contains(key: String): Boolean = backing.containsKey(key)

    override fun getString(key: String, defValue: String?): String? =
        backing[key] as? String ?: defValue

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        backing[key] as? Boolean ?: defValue

    override fun edit(): SharedPreferences.Editor = FakeEditor(backing)

    private class FakeEditor(
        private val backing: MutableMap<String, Any?>
    ) : SharedPreferences.Editor {

        private val pending = mutableMapOf<String, Any?>()

        override fun putString(key: String, value: String?): SharedPreferences.Editor =
            apply { pending[key] = value }

        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor =
            apply { pending[key] = value }

        override fun remove(key: String): SharedPreferences.Editor =
            apply { pending[key] = null }

        override fun apply() {
            pending.forEach { (k, v) -> if (v == null) backing.remove(k) else backing[k] = v }
        }
    }
}
