package verify

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Arnés de no-vacuidad del manifiesto (tarea #48, decisión D6 de
 * docs/CONTRADICCIONES_Y_DECISIONES.md): la app no puede declarar permisos que no usa.
 *
 * Dos decisiones de diseño que le dan dientes:
 *  - Los asserts sobre el MANIFIESTO leen el DOM, y cuando leen el texto lo trabajan con los
 *    comentarios XML enmascarados. Así los comentarios que el propio manifiesto escribe para
 *    documentar permisos RETIRADOS no pueden colarse como una declaración (ni hacer fallar
 *    PM-1 por nombrar `MANAGE_EXTERNAL_STORAGE` en la prosa).
 *  - Los asserts sobre el CÓDIGO limpian comentarios antes de buscar. Un permiso que sólo
 *    aparece en un comentario o en un KDoc NO está consumido: "existe en el fichero" no es
 *    "funciona en el dispositivo".
 */

private var failures = 0

private fun check(nombre: String, condicion: Boolean, detalle: String) {
    if (condicion) println("  PASS  $nombre -> $detalle")
    else { failures++; println("  FAIL  $nombre -> $detalle") }
}

// ---------------------------------------------------------------------------------
// Raíz del repo: la misma convención que compile.sh (por tanteo), de modo que el
// arnés funciona tanto en el árbol de trabajo como versionado dentro del repo.
// ---------------------------------------------------------------------------------
private tailrec fun buscaRaiz(dir: File?, profundidad: Int): File? {
    if (dir == null || profundidad > 6) return null
    if (File(dir, "app/src/main/AndroidManifest.xml").isFile) return dir
    return buscaRaiz(dir.parentFile, profundidad + 1)
}

private val RAIZ: File? = buscaRaiz(File(System.getProperty("claw.repo") ?: System.getProperty("user.dir")), 0)
private val MANIFIESTO: File? = RAIZ?.let { File(it, "app/src/main/AndroidManifest.xml") }
private val CODIGO: File? = RAIZ?.let { File(it, "app/src/main/java/com/example/clawcode") }

// ---------------------------------------------------------------------------------
// Limpieza de comentarios de fuentes Kotlin: máquina de estados mínima (comentario de
// línea, comentario de bloque, cadena normal y cadena cruda """ """). Los literales se
// conservan porque una clave de `when` como "MANAGE_EXTERNAL_STORAGE" es código real.
// ---------------------------------------------------------------------------------
private fun sinComentarios(src: String): String {
    val out = StringBuilder(src.length)
    var i = 0
    while (i < src.length) {
        val c = src[i]
        val siguiente = if (i + 1 < src.length) src[i + 1] else ' '
        val despues = if (i + 2 < src.length) src[i + 2] else ' '
        when {
            c == '/' && siguiente == '/' -> {
                while (i < src.length && src[i] != '\n') i++
            }
            c == '/' && siguiente == '*' -> {
                val inicio = i
                i += 2
                while (i + 1 < src.length && !(src[i] == '*' && src[i + 1] == '/')) i++
                val fin = minOf(i + 2, src.length)
                // Se conservan los saltos de línea que ocupaba el bloque: si no, todo lo que viene
                // después cambiaría de número y el arnés citaría líneas falsas.
                repeat(src.substring(inicio, fin).count { it == '\n' }) { out.append('\n') }
                i = fin
            }
            c == '"' && siguiente == '"' && despues == '"' -> {
                out.append("\"\"\""); i += 3
                while (i + 2 < src.length && !(src[i] == '"' && src[i + 1] == '"' && src[i + 2] == '"')) {
                    if (src[i] == '\\') { out.append(src[i]); i++ }
                    if (i < src.length) { out.append(src[i]); i++ }
                }
                i = minOf(i + 3, src.length)
                out.append("\"\"\"")
            }
            c == '"' -> {
                out.append(c); i++
                while (i < src.length && src[i] != '"' && src[i] != '\n') {
                    if (src[i] == '\\' && i + 1 < src.length) { out.append(src[i]); i++ }
                    if (i < src.length && src[i] != '"' && src[i] != '\n') { out.append(src[i]); i++ }
                }
                if (i < src.length && src[i] == '"') { out.append('"'); i++ }
            }
            else -> { out.append(c); i++ }
        }
    }
    return out.toString()
}

/** Comentarios XML sustituidos por espacios: conserva líneas y columnas, borra el prose. */
private fun enmascaraComentariosXml(src: String): String {
    val out = StringBuilder(src.length)
    var i = 0
    while (i < src.length) {
        if (src[i] == '<' && src.regionMatches(i, "<!--", 0, 4)) {
            val fin = src.indexOf("-->", i + 4)
            val corte = if (fin < 0) src.length else fin + 3
            for (k in i until corte) out.append(if (src[k] == '\n') '\n' else ' ')
            i = corte
        } else {
            out.append(src[i]); i++
        }
    }
    return out.toString()
}

/** Todas las fuentes .kt del módulo app, ya sin comentarios, con su ruta relativa. */
private data class Fuente(val relativa: String, val limpio: String, val lineas: List<String>)

private fun fuentes(): List<Fuente> {
    val raiz = CODIGO ?: return emptyList()
    return raiz.walkTopDown().filter { it.isFile && it.extension == "kt" }.map { f ->
        val texto = f.readText()
        val limpio = sinComentarios(texto)
        Fuente(f.relativeTo(raiz).path.replace('\\', '/'), limpio, limpio.lines())
    }.sortedBy { it.relativa }.toList()
}

/**
 * Formas en las que un código consume de verdad un permiso: la constante de la platform, el
 * literal `"android.permission.X"`, la clave literal `"X"` que usan las pantallas de ajuste,
 * o la ACTION del sistema que lleva el nombre del permiso pegado (convención de Android:
 * `Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` exige declarar ese permiso).
 */
private fun formasDe(nombre: String): List<String> = listOf(
    "android.permission.$nombre",
    "Manifest.permission.$nombre",
    "\"$nombre\"",
    "ACTION_$nombre"
)

/** `archivo:linea` de los sitios donde el permiso se usa fuera de comentarios. */
private fun evidencia(fuentes: List<Fuente>, nombre: String): List<String> {
    val formas = formasDe(nombre)
    val golpes = mutableListOf<String>()
    for (f in fuentes) {
        if (!formas.any { f.limpio.contains(it) }) continue
        f.lineas.forEachIndexed { idx, linea ->
            if (golpes.size < 3 && formas.any { linea.contains(it) }) golpes += "${f.relativa}:${idx + 1}"
        }
    }
    return golpes
}

/** Primera `archivo:linea` cuyo contenido coincide con `texto`. */
private fun buscaLinea(fuentes: List<Fuente>, texto: String): String? {
    for (f in fuentes) {
        val n = f.lineas.indexOfFirst { it.contains(texto) }
        if (n >= 0) return "${f.relativa}:${n + 1}"
    }
    return null
}

/** Permisos legítimos que no exigen ninguna API en código. */
private val BLANCA = linkedMapOf(
    "INTERNET" to "no hay API de permiso: lo exige el stack HTTP del motor y de las descargas",
    "FOREGROUND_SERVICE" to "se consume con startForeground(), no con checkSelfPermission()",
    "FOREGROUND_SERVICE_MICROPHONE" to "es el tipo del servicio en primer plano (API 34); su API es el atributo del manifiesto",
    "WAKE_LOCK" to "blanco legítimo SI existiera un PowerManager.newWakeLock; hoy está retirado porque no hay ninguno (PM-4 lo vigila)"
)

/** Retirados en la tarea #48 por no tener ningún consumidor. Si vuelven sin consumidor, FAIL. */
private val RETIRADOS = listOf(
    "ACCESS_NETWORK_STATE", "ACCESS_WIFI_STATE", "CHANGE_WIFI_STATE", "VIBRATE",
    "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION", "READ_EXTERNAL_STORAGE",
    "WRITE_EXTERNAL_STORAGE", "MANAGE_EXTERNAL_STORAGE", "READ_MEDIA_IMAGES",
    "READ_MEDIA_VIDEO", "READ_MEDIA_AUDIO", "RECEIVE_BOOT_COMPLETED", "SCHEDULE_EXACT_ALARM",
    "WAKE_LOCK", "QUERY_ALL_PACKAGES", "SYSTEM_ALERT_WINDOW", "WRITE_SETTINGS",
    "READ_CONTACTS", "READ_CALENDAR", "WRITE_CALENDAR"
)

/** Inventario congelado: cambiarlo tiene que ser una decisión explícita, no un descuido. */
private val ESPERADO = listOf(
    "INTERNET", "RECORD_AUDIO", "CAMERA", "FOREGROUND_SERVICE",
    "FOREGROUND_SERVICE_MICROPHONE", "POST_NOTIFICATIONS", "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS"
)

/**
 * La API que exige de verdad cada permiso conservado. Es la comprobación de "existe != funciona":
 * si el nombre aparece pero la API no, el permiso vuelve a ser decorativo.
 */
private val API_OBLIGATORIA = linkedMapOf(
    "INTERNET" to "newCall(",
    "RECORD_AUDIO" to "createSpeechRecognizer",
    "CAMERA" to "setTorchMode",
    "FOREGROUND_SERVICE" to "startForeground(",
    "FOREGROUND_SERVICE_MICROPHONE" to "startForeground(",
    "POST_NOTIFICATIONS" to "createNotificationChannel",
    "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" to "isIgnoringBatteryOptimizations"
)

/**
 * Prueba negativa del recorte: la API que obligaría a declarar cada permiso retirado. Si alguien
 * introduce una de estas llamadas, el permiso dejó de ser decorativo y la decisión D6 tiene que
 * reabrirse a propósito (moviendo la fila de RETIRADOS a ESPERADO), no por accidente.
 */
private val API_PROHIBIDA = linkedMapOf(
    "ACCESS_NETWORK_STATE" to listOf("ConnectivityManager"),
    "ACCESS_WIFI_STATE" to listOf("WifiManager"),
    "CHANGE_WIFI_STATE" to listOf("setWifiEnabled"),
    "VIBRATE" to listOf("Vibrator"),
    "ACCESS_FINE_LOCATION" to listOf("LocationManager"),
    "ACCESS_COARSE_LOCATION" to listOf("requestLocationUpdates", "FusedLocationProviderClient"),
    "READ_EXTERNAL_STORAGE" to listOf("getExternalStoragePublicDirectory", "contentResolver.query("),
    "WRITE_EXTERNAL_STORAGE" to listOf("getExternalStorageDirectory"),
    "MANAGE_EXTERNAL_STORAGE" to listOf("getExternalStorageDirectory", "getExternalStoragePublicDirectory", "/storage/"),
    "READ_MEDIA_IMAGES" to listOf("MediaStore.Images"),
    "READ_MEDIA_VIDEO" to listOf("MediaStore.Video"),
    "READ_MEDIA_AUDIO" to listOf("MediaStore.Audio"),
    "RECEIVE_BOOT_COMPLETED" to listOf("BOOT_COMPLETED"),
    "SCHEDULE_EXACT_ALARM" to listOf("AlarmManager"),
    "WAKE_LOCK" to listOf("newWakeLock"),
    "QUERY_ALL_PACKAGES" to listOf("getInstalledPackages", "getInstalledApplications"),
    "SYSTEM_ALERT_WINDOW" to listOf("TYPE_APPLICATION_OVERLAY", "WindowManager"),
    "WRITE_SETTINGS" to listOf("Settings.System.put", "Settings.Secure.putString"),
    "READ_CONTACTS" to listOf("contentResolver.query(", "ContactsContract.Data", "ContactsContract.Contacts"),
    "READ_CALENDAR" to listOf("contentResolver.query(", "CalendarContract.Instances"),
    "WRITE_CALENDAR" to listOf("contentResolver.insert(", "CalendarContract.Events.CONTENT_URI.buildUpon")
)

private val CITA = Regex("[A-Za-z0-9_./\\-]+\\.kt:\\d+")

private fun parsea(f: File): Element =
    DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
        .newDocumentBuilder().parse(f).documentElement

/** Nombres cortos de los `<uses-permission>` leídos del DOM: por eso los comentarios no cuentan. */
private fun declarados(raiz: Element): List<String> {
    val nodos = raiz.getElementsByTagName("uses-permission")
    return (0 until nodos.length)
        .map { (nodos.item(it) as Element).getAttribute("android:name") }
        .filter { it.isNotBlank() }
        .map { it.substringAfterLast('.') }
}

/** Una cita `ruta.kt:NN` es válida si ese fichero existe en el árbol y NN cae dentro de sus líneas. */
private fun citaValida(cita: String, fuentes: List<Fuente>): Boolean {
    val ruta = cita.substringBeforeLast(':')
    val numero = cita.substringAfterLast(':').toIntOrNull() ?: return false
    val f = fuentes.firstOrNull { it.relativa == ruta }
        ?: fuentes.firstOrNull { it.relativa.endsWith("/$ruta") }
        ?: return false
    return numero in 1..f.lineas.size
}

fun main() {
    println("=== VerifyPermisos: el manifiesto sólo declara permisos que la app usa de verdad ===")

    val mf = MANIFIESTO
    val cd = CODIGO
    check("PM-0 manifiesto localizado", mf != null && mf.isFile, mf?.path ?: "sin raíz de repo")
    check("PM-0b árbol de fuentes localizado", cd != null && cd.isDirectory, cd?.path ?: "sin raíz de repo")
    if (mf == null || !mf.isFile || cd == null || !cd.isDirectory) {
        println()
        println("RESULTADO PERMISOS: $failures FAIL (sin árbol no hay nada que verificar)")
        kotlin.system.exitProcess(1)
    }

    val raizXml = parsea(mf)
    val declarados = declarados(raizXml)
    val fuentes = fuentes()
    val manifiestoEnmascarado = enmascaraComentariosXml(mf.readText()).lines()
    val manifiestoOriginal = mf.readText().lines()

    println("    ficheros .kt leídos (comentarios ya limpiados): ${fuentes.size}")
    println("    permisos declarados (${declarados.size}): ${declarados.sorted()}")

    println()
    println("=== PM-1: MANAGE_EXTERNAL_STORAGE fuera del manifiesto (D6: sin límite bien concreto es un riesgo) ===")
    check("PM-1 no declarado en el DOM", "MANAGE_EXTERNAL_STORAGE" !in declarados,
        if ("MANAGE_EXTERNAL_STORAGE" !in declarados) "ausente del manifiesto" else "¡REINTRODUCIDO como <uses-permission>!")
    val etiquetasAlmacen = Regex("android:name=\"[^\"]*(MANAGE_EXTERNAL_STORAGE|READ_EXTERNAL_STORAGE|WRITE_EXTERNAL_STORAGE)")
        .findAll(manifiestoEnmascarado.joinToString("\n")).map { it.value }.toList()
    check("PM-1b ninguna etiqueta uses-permission de almacenamiento total", etiquetasAlmacen.isEmpty(),
        if (etiquetasAlmacen.isEmpty()) "el texto (con comentarios enmascarados) tampoco las contiene" else etiquetasAlmacen.joinToString())

    println()
    println("=== PM-2: cada permiso declarado tiene consumidor en el código (o está en la lista blanca) ===")
    for (permiso in declarados.sorted()) {
        val golpes = evidencia(fuentes, permiso)
        val motivo = BLANCA[permiso]
        check("PM-2.$permiso", motivo != null || golpes.isNotEmpty(),
            if (motivo != null) "blanco del sistema: $motivo" else golpes.joinToString(", ")
                .ifBlank { "NINGÚN consumo fuera de comentarios" })
    }

    println()
    println("=== PM-2b: la API que exige cada permiso conservado está llamada de verdad ===")
    for (permiso in declarados.sorted()) {
        val api = API_OBLIGATORIA[permiso] ?: continue
        val donde = buscaLinea(fuentes, api)
        check("PM-2b.$permiso", donde != null, "$api -> ${donde ?: "NO LLAMADA: el permiso volvería a ser decorativo"}")
    }

    println()
    println("=== PM-3: sin permisos duplicados ===")
    val duplicados = declarados.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    check("PM-3 sin duplicados", duplicados.isEmpty(),
        if (duplicados.isEmpty()) "${declarados.size} declarados, ${declarados.distinct().size} únicos"
        else "duplicados: $duplicados")

    println()
    println("=== PM-4: ningún permiso retirado en la tarea #48 ha vuelto ===")
    val regresiones = RETIRADOS.filter { it in declarados }
    check("PM-4 sin regresiones", regresiones.isEmpty(),
        if (regresiones.isEmpty()) "${RETIRADOS.size} retirados, ninguno de vuelta" else "han vuelto: $regresiones")

    println()
    println("=== PM-5: inventario congelado (lo declarado == lo esperado, ni más ni menos) ===")
    val sobran = declarados.sorted() - ESPERADO.toSet()
    val faltan = ESPERADO.toSet() - declarados.toSet()
    check("PM-5 conjunto exacto", sobran.isEmpty() && faltan.isEmpty(),
        if (sobran.isEmpty() && faltan.isEmpty()) "${ESPERADO.size} permisos, el inventario de la auditoría"
        else "sobran=$sobran faltan=$faltan")

    println()
    println("=== PM-6: la visibilidad de apps sigue funcionando sin QUERY_ALL_PACKAGES ===")
    val queries = raizXml.getElementsByTagName("queries")
    val acciones = (0 until queries.length).flatMap { q ->
        val el = queries.item(q) as Element
        val a = el.getElementsByTagName("action")
        (0 until a.length).map { (a.item(it) as Element).getAttribute("android:name") }
    }
    val categorias = (0 until queries.length).flatMap { q ->
        val el = queries.item(q) as Element
        val c = el.getElementsByTagName("category")
        (0 until c.length).map { (c.item(it) as Element).getAttribute("android:name") }
    }
    check("PM-6 <queries> MAIN+LAUNCHER declarado",
        "android.intent.action.MAIN" in acciones && "android.intent.category.LAUNCHER" in categorias,
        "acciones=${acciones.map { it.substringAfterLast('.') }} categorías=${categorias.map { it.substringAfterLast('.') }}")
    val navegante = buscaLinea(fuentes, "queryIntentActivities")
    check("PM-6b el consumidor de <queries> sigue vivo", navegante != null, navegante ?: "nadie llama a queryIntentActivities")
    check("PM-6c QUERY_ALL_PACKAGES sigue fuera", "QUERY_ALL_PACKAGES" !in declarados,
        "la visibilidad la da <queries>, no el permiso global")

    println()
    println("=== PM-7: coherencia del servicio en primer plano (tipo microphone) ===")
    val servicios = raizXml.getElementsByTagName("service")
    val tipos = (0 until servicios.length).map { (servicios.item(it) as Element).getAttribute("android:foregroundServiceType") }
    check("PM-7 el <service> declara foregroundServiceType=microphone", tipos.any { it.contains("microphone") },
        "tipos=$tipos")
    check("PM-7b FOREGROUND_SERVICE y FOREGROUND_SERVICE_MICROPHONE declarados",
        "FOREGROUND_SERVICE" in declarados && "FOREGROUND_SERVICE_MICROPHONE" in declarados,
        "sin ellos el startForeground con tipo microphone revienta en API 34+")
    val primerPlano = buscaLinea(fuentes, "startForeground(")
    check("PM-7c el código llama de verdad a startForeground", primerPlano != null, primerPlano ?: "ningún startForeground")
    println("    el micro real lo abre: ${buscaLinea(fuentes, "createSpeechRecognizer") ?: "ningún SpeechRecognizer"}")

    println()
    println("=== PM-8: los <uses-feature> son eco de permisos vivos, no decorativos ===")
    val nodosFeature = raizXml.getElementsByTagName("uses-feature")
    val features = (0 until nodosFeature.length).map { nodosFeature.item(it) as Element }
    val mapaFeature = mapOf("android.hardware.camera" to "CAMERA", "android.hardware.microphone" to "RECORD_AUDIO")
    for (f in features) {
        val nombre = f.getAttribute("android:name")
        val permiso = mapaFeature[nombre]
        check("PM-8 $nombre", permiso != null && permiso in declarados,
            if (permiso == null) "feature sin permiso conocido detrás"
            else "$nombre <- permiso $permiso ${if (permiso in declarados) "declarado" else "AUSENTE"}")
        check("PM-8b $nombre con required=false", f.getAttribute("android:required") == "false",
            "la app arranca sin ese hardware")
    }
    check("PM-8c ninguna feature huérfana", features.size == 2, "${features.size} uses-feature declarados")

    println()
    println("=== PM-9: las citas `archivo:linea` del manifiesto apuntan a un consumidor real ===")
    for (permiso in ESPERADO.sorted()) {
        val idx = manifiestoEnmascarado.indexOfFirst {
            Regex("android:name=\"android\\.permission\\.$permiso\"").containsMatchIn(it)
        }
        if (idx < 0) {
            check("PM-9.$permiso", false, "no se encuentra su <uses-permission> en el manifiesto")
            continue
        }
        val ventana = manifiestoOriginal.drop(idx + 1).take(3).firstOrNull { it.contains("consumidor:") }
        val citas = ventana?.let { v -> CITA.findAll(v).map { it.value }.toList() } ?: emptyList()
        val validas = citas.filter { citaValida(it, fuentes) }
        check("PM-9.$permiso", citas.isNotEmpty() && validas.size == citas.size,
            (ventana?.trim() ?: "sin comentario 'consumidor:' bajo la declaración") + " | citas=$citas validas=$validas")
    }

    println()
    println("=== PM-10: prueba negativa -> los permisos retirados siguen sin API en el código ===")
    val regresionesApi = mutableListOf<String>()
    for ((permiso, apis) in API_PROHIBIDA) {
        val encontradas = apis.mapNotNull { api -> buscaLinea(fuentes, api)?.let { "$api -> $it" } }
        if (encontradas.isNotEmpty()) regresionesApi += "$permiso: ${encontradas.joinToString("; ")}"
    }
    check("PM-10 ninguna API de los permisos retirados", regresionesApi.isEmpty(),
        if (regresionesApi.isEmpty()) "${API_PROHIBIDA.size} retirados comprobados por su API: ninguno ha vuelto a ser necesario"
        else "el recorte ya no es cierto -> $regresionesApi")
    val sinComprobar = RETIRADOS.toSet() - API_PROHIBIDA.keys
    check("PM-10b cada retirado tiene su comprobación por API", sinComprobar.isEmpty(),
        if (sinComprobar.isEmpty()) "cobertura completa de los ${RETIRADOS.size} retirados" else "sin comprobación: $sinComprobar")

    // PM-11: la pantalla de permisos y el manifiesto no pueden divergir. El recorte del manifiesto
    // dejó filas que ofrecían permisos ya inexistentes; esto es lo que impide que vuelva a pasar.
    println("=== PM-11: la pantalla de permisos solo ofrece lo que el manifiesto declara ===")
    val pantalla = CODIGO?.resolve("ui/screens/PermissionsScreen.kt")?.takeIf { it.isFile }
    if (pantalla == null) {
        check("PM-11 pantalla de permisos localizable", false, "no se encuentra ui/screens/PermissionsScreen.kt")
    } else {
        val textoPantalla = sinComentarios(pantalla.readText())
        val ofrecidos = Regex("PermissionItem\\(([^\\n]*)").findAll(textoPantalla).flatMap { m ->
            val fila = m.groupValues[1]
            Regex("Manifest\\.permission\\.([A-Z_]+)").findAll(fila).map { it.groupValues[1] }.toList() +
                Regex("\"([A-Z][A-Z_]{3,})\"").findAll(fila).map { it.groupValues[1] }
                    .filter { !it.startsWith("android.permission.") }.toList()
        }.toSet()
        val declaradosCortos = declarados.map { it.substringAfterLast('.') }.toSet()
        // Clave que no es un permiso de la platform: la ACTION de bateria se comprueba por PowerManager.
        val especiales = setOf("IGNORE_BATTERY_OPTIMIZATIONS", "POST_NOTIFICATIONS")
        val fantasma = ofrecidos.filter { it !in declaradosCortos && it !in especiales }
        check("PM-11 cada fila de PermissionsScreen corresponde a un permiso declarado",
            fantasma.isEmpty(),
            "ofrecidos=${ofrecidos.size} declarados=${declaradosCortos.size} fueraDelManifiesto=${fantasma.ifEmpty { "ninguno" }}")
    }

    println()
    println("Inventario final (permiso -> evidencia en código | API que lo exige):")
    declarados.sorted().forEach { p ->
        val golpes = evidencia(fuentes, p)
        val api = API_OBLIGATORIA[p]?.let { buscaLinea(fuentes, it) } ?: "-"
        println("    ${p.padEnd(36)} ${golpes.joinToString(", ").ifBlank { "[blanco del sistema]" }.padEnd(52)} API=$api")
    }

    println()
    println(if (failures == 0) "RESULTADO PERMISOS: 0 FAIL" else "RESULTADO PERMISOS: $failures FAIL")
    if (failures != 0) kotlin.system.exitProcess(1)
}
