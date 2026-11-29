package android.content.pm

import android.content.Intent

/**
 * STUB SOLO PARA VERIFICACIÓN FUERA DE ANDROID. NO forma parte de la app.
 *
 * Reproduce la resolución por acción, categorías y paquete, además del NameNotFoundException que
 * usa AppConnectorManager. Las listas de paquetes y resolutores son puntos de inyección del arnés.
 */
class PackageManager {

    var instalados: MutableSet<String> = mutableSetOf()

    val resolveInfos: MutableList<ResolveInfo> = mutableListOf()
    val launchIntents: MutableMap<String, Intent?> = mutableMapOf()

    fun getPackageInfo(packageName: String, flags: Int): Any {
        if (packageName !in instalados) throw NameNotFoundException(packageName)
        return Any()
    }

    fun queryIntentActivities(intent: Intent, flags: Int): List<ResolveInfo> = resolveInfos.filter { info ->
        val candidate = info.intent
        (intent.action == null || candidate.action == intent.action) &&
            intent.getCategories().all(candidate::hasCategory) &&
            (intent.packageName == null || candidate.packageName == intent.packageName ||
                info.activityInfo.packageName == intent.packageName)
    }

    fun getLaunchIntentForPackage(packageName: String): Intent? = launchIntents[packageName]
}

class ActivityInfo(val packageName: String)

class ResolveInfo(
    val activityInfo: ActivityInfo,
    private val label: String,
    val intent: Intent
) {
    fun loadLabel(pm: PackageManager): CharSequence = label
}

class NameNotFoundException(message: String) : Exception(message)

/** Paquetes del dispositivo para las pruebas: el arnés decide qué hay instalado. */
object FakePackages {
    val manager: PackageManager = PackageManager()

    fun reset() {
        manager.instalados.clear()
        manager.resolveInfos.clear()
        manager.launchIntents.clear()
    }
}
