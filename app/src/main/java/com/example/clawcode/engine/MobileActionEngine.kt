package com.example.clawcode.engine

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.widget.Toast
import com.example.clawcode.data.model.InstalledApp
import com.example.clawcode.data.model.MobileActionCategory
import com.example.clawcode.data.model.MobileActionDef
import java.util.Locale

class MobileActionEngine(private val context: Context) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = null
    private var isTtsReady = false

    // Lo registra la pantalla con su propio ActivityResultLauncher. El motor no puede lanzar la
    // cámara por su cuenta: context.startActivity() con ACTION_IMAGE_CAPTURE se rechaza cuando la
    // app declara CAMERA sin tenerla concedida.
    var lanzadorCaptura: (() -> Unit)? = null

    init {
        try {
            tts = TextToSpeech(context, this)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        // El teléfono está en es-CO: se prueban variantes hispanohablantes en orden y se guarda la
        // primera que el motor acepte, en lugar de fijar es-ES a ciegas como hacía antes.
        val idiomaAceptado = listOf(Locale("es", "CO"), Locale("es", "US"), Locale("es", "ES"), Locale("es"))
            .firstOrNull {
                val r = tts?.setLanguage(it)
                r != null && r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
            }
        if (idiomaAceptado != null) {
            isTtsReady = true
            idiomaActivo = idiomaAceptado.toString()
            vozPreferida = leerVozGuardada()
            seleccionarMejorVoz()
        }
    }

    private var idiomaActivo: String? = null
    private var vozActiva: String? = null

    /** Voz elegida por el usuario, o null para "automática". Sobrevive a los reinicios. */
    var vozPreferida: String? = null
        private set

    private fun prefsVoz() = context.getSharedPreferences("claw_voice", Context.MODE_PRIVATE)

    private fun leerVozGuardada(): String? =
        runCatching { prefsVoz().getString("voz_preferida", null) }.getOrNull()

    /**
     * El `runCatching` de antes se tragaba en silencio cualquier fallo de las preferencias: la
     * pantalla confirmaba "voz guardada" y al reiniciar volvía la voz automática. Se guarda el
     * motivo y se publica en [estadoVoz], que es de donde sale el texto que ve el usuario.
     */
    private var falloGuardadoVoz: String? = null

    private fun guardarVoz(nombre: String?) {
        falloGuardadoVoz = runCatching {
            prefsVoz().edit().putString("voz_preferida", nombre).apply()
        }.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message ?: "sin mensaje"}" }
    }

    /**
     * Elige la voz en español que suene mejor de las que el motor tiene instaladas. Las pistas por
     * nombre van primero porque `quality` no distingue entre la voz neuronal embebida de Google y
     * la vieja voz de idioma, que sonaban igual en la pantalla y muy distinto por el altavoz.
     */
    private fun seleccionarMejorVoz() {
        val motor = tts ?: return
        val disponibles = runCatching { motor.voices }.getOrNull() ?: return
        val pedidaPorElUsuario = vozPreferida?.let { buscada -> disponibles.firstOrNull { it.name == buscada } }
        val preferida = pedidaPorElUsuario ?: run {
            val enEspanol = disponibles.filter { v ->
                v.locale?.language?.startsWith("es") == true && !v.isNetworkConnectionRequired
            }
            listOf("seanet", "neural", "embedded", "enhanced", "-ng.", "lo-", "google", "standard")
                .firstNotNullOfOrNull { pista ->
                    enEspanol.filter { it.name.contains(pista, ignoreCase = true) }.maxByOrNull { it.quality }
                }
                ?: enEspanol.maxByOrNull { it.quality }
        }
        if (preferida != null) {
            motor.setVoice(preferida)
            vozActiva = preferida.name
        }
    }

    /** Qué se está usando de verdad, para poder mostrarlo y no prometer una voz que no existe. */
    fun estadoVoz(): String {
        if (!isTtsReady) return "TTS no disponible (el motor no inicializó)"
        val sintetizador = runCatching { android.provider.Settings.Secure.getString(
            context.contentResolver, "tts_default_synth")?.split("/")?.firstOrNull() }.getOrNull()
        val motor = sintetizador ?: "motor del sistema"
        return "$motor · $idiomaActivo · voz: ${vozActiva ?: "la por defecto del sistema"}" +
            // Sin este aviso la pantalla diría "voz guardada" sobre una escritura que falló.
            falloGuardadoVoz?.let {
                " · [NO GUARDADA] la preferencia no quedó en el almacén ($it) y se perderá al reiniciar"
            }.orEmpty()
    }

    data class OpcionVoz(val nombre: String, val calidad: Int, val requiereRed: Boolean, val idioma: String)

    /** Inventario real del sintetizador, para que el usuario elija oyendo y no por fe. */
    fun opcionesDeVoz(): List<OpcionVoz> =
        runCatching { tts?.voices.orEmpty() }.getOrNull()
            ?.map { OpcionVoz(it.name, it.quality, it.isNetworkConnectionRequired, it.locale?.toString() ?: "?") }
            ?.sortedWith(compareByDescending<OpcionVoz> { it.calidad }.thenBy { it.nombre })
            .orEmpty()

    /**
     * Devuelve false si la voz pedida no existe en este motor: no se guarda una opción fantasma.
     * `true` significa que la voz quedó aplicada EN ESTA SESIÓN; si además no pudo escribirse en
     * las preferencias, [estadoVoz] lo dice en lugar de dar la guarda por hecha.
     */
    fun aplicarVoz(nombre: String?): Boolean {
        val pedida = nombre?.takeIf { it.isNotBlank() }
        val existe = pedida == null ||
            runCatching { tts?.voices.orEmpty().any { it.name == pedida } }.getOrDefault(false)
        if (!existe) return false
        vozPreferida = pedida
        guardarVoz(pedida)
        if (isTtsReady) seleccionarMejorVoz()
        return true
    }

    /** Devuelve true sólo si el texto quedó encolado de verdad; el llamador lo registra, no lo supone. */
    fun speak(
        text: String,
        voiceStyle: String = "Voz 1",
        pitchMultiplier: Float = 1.0f,
        speechRateMultiplier: Float = 1.0f
    ): Boolean {
        return if (isTtsReady && tts != null) {
            val basePitch = when {
                voiceStyle.contains("Voz 2", ignoreCase = true) || voiceStyle.contains("Aguda", ignoreCase = true) || voiceStyle.contains("Femenina", ignoreCase = true) -> 1.45f
                voiceStyle.contains("Robot", ignoreCase = true) || voiceStyle.contains("Sintética", ignoreCase = true) -> 0.45f
                else -> 1.0f
            }
            val baseRate = when {
                voiceStyle.contains("Voz 2", ignoreCase = true) || voiceStyle.contains("Aguda", ignoreCase = true) || voiceStyle.contains("Femenina", ignoreCase = true) -> 1.20f
                voiceStyle.contains("Robot", ignoreCase = true) || voiceStyle.contains("Sintética", ignoreCase = true) -> 0.80f
                else -> 1.0f
            }

            val finalPitch = (basePitch * pitchMultiplier).coerceIn(0.2f, 2.0f)
            val finalRate = (baseRate * speechRateMultiplier).coerceIn(0.2f, 2.0f)

            try {
                tts?.setPitch(finalPitch)
                tts?.setSpeechRate(finalRate)
                val encolado = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "JARVIS_VOICE_ID")
                encolado == TextToSpeech.SUCCESS
            } catch (e: Exception) {
                e.printStackTrace()
                false
            }
        } else false
    }

    fun getInstalledApps(): List<InstalledApp> {
        val pm = context.packageManager
        val installedAppsList = mutableListOf<InstalledApp>()

        try {
            val intent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val resolveInfos = pm.queryIntentActivities(intent, 0)
            for (info in resolveInfos) {
                val appName = info.loadLabel(pm).toString()
                val pkgName = info.activityInfo.packageName
                if (appName.isNotBlank() && pkgName.isNotBlank()) {
                    installedAppsList.add(
                        InstalledApp(
                            appName = appName,
                            packageName = pkgName,
                            categoryName = if (pkgName.contains("google")) "Google System" else "User App"
                        )
                    )
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Antes se pegaban aquí 14 apps de ejemplo (Gmail, Notion, WhatsApp, Spotify…).
        // Esa lista fusionada alimenta el lanzador y el chat, así que una app podía
        // "abrirse" aunque no estuviera instalada. Sólo se devuelve lo que el sistema reporta.
        return installedAppsList.distinctBy { it.packageName }
    }

    fun launchAppByName(appNameQuery: String): Pair<Boolean, String> {
        val apps = getInstalledApps()
        val match = apps.firstOrNull {
            it.appName.contains(appNameQuery, ignoreCase = true) ||
            it.packageName.contains(appNameQuery, ignoreCase = true)
        }

        return if (match != null) {
            val intent = context.packageManager.getLaunchIntentForPackage(match.packageName)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                speak("Abriendo la aplicación ${match.appName}")
                Pair(true, "Lanzada app '${match.appName}' (${match.packageName})")
            } else {
                // El paquete está en la lista pero el sistema no expone Activity de lanzamiento:
                // no se abrió la app, y decir lo contrario sería un falso éxito.
                speak("El sistema no expone cómo abrir ${match.appName}")
                Pair(
                    false,
                    "'${match.appName}' (${match.packageName}) no tiene Activity de lanzamiento accesible: no se abrió nada."
                )
            }
        } else {
            // Abrir el launcher genérico y reportarlo como éxito hacia parecer que la app se
            // había iniciado. Sin coincidencia real no hay acción que anunciar.
            speak("No encontré la aplicación $appNameQuery")
            Pair(false, "Ninguna app instalada coincide con '$appNameQuery': no se abrió nada.")
        }
    }

    fun getActionCatalog(): List<MobileActionDef> = listOf(
        MobileActionDef(
            id = "act_open_app",
            name = "open_any_installed_app",
            category = MobileActionCategory.APP_LAUNCHER,
            description = "Abre CUALQUIER aplicación instalada en el teléfono Android por su nombre (ej: Spotify, YouTube, Gmail, Notion, WhatsApp).",
            sampleUtterance = "Abre Spotify y pon música",
            functionSchemaJson = """
            {
              "name": "open_any_installed_app",
              "parameters": {
                "app_name": "STRING"
              }
            }
            """.trimIndent(),
            intentAction = "android.intent.action.MAIN"
        ),
        MobileActionDef(
            id = "act_gmail",
            name = "open_gmail_compose",
            category = MobileActionCategory.EMAIL,
            description = "Redacta o abre Gmail con destinatario, asunto y cuerpo del mensaje.",
            sampleUtterance = "Envía un correo a carlos@empresa.com asunto Reporte con el texto adjunto informe",
            functionSchemaJson = """
            {
              "name": "open_gmail_compose",
              "parameters": {
                "recipient": "STRING",
                "subject": "STRING",
                "body": "STRING"
              }
            }
            """.trimIndent(),
            intentAction = "android.intent.action.SENDTO"
        ),
        MobileActionDef(
            id = "act_notion",
            name = "open_notion_page",
            category = MobileActionCategory.PRODUCTIVITY,
            description = "Abre Notion o una página específica mediante enlace directo / deep-link.",
            sampleUtterance = "Abre Notion en mi página de Proyectos y Tareas de IA",
            functionSchemaJson = """
            {
              "name": "open_notion_page",
              "parameters": {
                "page_title": "STRING",
                "workspace": "STRING"
              }
            }
            """.trimIndent(),
            intentAction = "android.intent.action.VIEW"
        ),
        MobileActionDef(
            id = "act_whatsapp",
            name = "send_whatsapp_openclaw",
            category = MobileActionCategory.MESSAGING,
            // "Envía … a través del puente OpenClaw / WhatsApp Webhook" prometía dos cosas que no
            // existen: ningún mensaje sale solo del teléfono y el webhook no interviene en esta
            // ruta. Lo real es un ACTION_VIEW que abre WhatsApp con el texto ya redactado.
            description = "Abre WhatsApp con el mensaje ya redactado para ese contacto (Intent ACTION_VIEW " +
                "a api.whatsapp.com). El mensaje NO se envía solo: queda en la pantalla de redacción " +
                "y lo manda el usuario. El puente OpenClaw / WhatsApp Webhook no participa: esta build " +
                "no abre ninguna conexión con ese webhook.",
            sampleUtterance = "Mándale un WhatsApp a Maria diciendo que la reunión se posterga 10 mins",
            functionSchemaJson = """
            {
              "name": "send_whatsapp_openclaw",
              "parameters": {
                "phone_or_contact": "STRING",
                "message": "STRING",
                "via_openclaw_webhook": false
              }
            }
            """.trimIndent(),
            intentAction = "android.intent.action.VIEW"
        ),
        MobileActionDef(
            id = "act_spotify",
            name = "open_spotify_media",
            category = MobileActionCategory.MULTIMEDIA,
            description = "Abre Spotify o busca canciones/playlists de voz.",
            sampleUtterance = "Abre Spotify y reproduce playlist de concentración",
            functionSchemaJson = """
            {
              "name": "open_spotify_media",
              "parameters": {
                "search_query": "STRING"
              }
            }
            """.trimIndent(),
            intentAction = "android.media.action.MEDIA_PLAY_FROM_SEARCH"
        ),
        MobileActionDef(
            id = "act_youtube",
            name = "open_youtube_video",
            category = MobileActionCategory.MULTIMEDIA,
            description = "Busca o reproduce videos en YouTube.",
            sampleUtterance = "Busca en YouTube tutoriales de Qwen 3.5 Ollama",
            functionSchemaJson = """
            {
              "name": "open_youtube_video",
              "parameters": {
                "search_query": "STRING"
              }
            }
            """.trimIndent(),
            intentAction = "android.intent.action.SEARCH"
        ),
        MobileActionDef(
            id = "act_calendar",
            name = "create_calendar_event",
            category = MobileActionCategory.CALENDAR,
            description = "Crea un nuevo evento en Google Calendar con fecha, título y ubicación.",
            sampleUtterance = "Agrega un evento a mi calendario para la revisión del proyecto mañana a las 3pm",
            functionSchemaJson = """
            {
              "name": "create_calendar_event",
              "parameters": {
                "title": "STRING",
                "location": "STRING",
                "description": "STRING"
              }
            }
            """.trimIndent(),
            intentAction = "android.intent.action.INSERT"
        ),
        MobileActionDef(
            id = "act_map",
            name = "show_map_location",
            category = MobileActionCategory.NAVIGATION,
            description = "Busca y muestra una ubicación o ruta en Google Maps.",
            sampleUtterance = "Muestra la ubicación del restaurante italiano más cercano en el mapa",
            functionSchemaJson = """
            {
              "name": "show_map_location",
              "parameters": {
                "query": "STRING"
              }
            }
            """.trimIndent(),
            intentAction = "android.intent.action.VIEW"
        ),
        MobileActionDef(
            id = "act_contacts",
            name = "create_contact",
            category = MobileActionCategory.CONTACTS,
            description = "Guarda un nuevo contacto en la agenda del dispositivo.",
            sampleUtterance = "Agrega a Juan Pérez con el número +573001234567 a mis contactos",
            functionSchemaJson = """
            {
              "name": "create_contact",
              "parameters": {
                "name": "STRING",
                "phone": "STRING",
                "email": "STRING"
              }
            }
            """.trimIndent(),
            intentAction = "android.intent.action.INSERT"
        ),
        MobileActionDef(
            id = "act_wifi",
            name = "open_wifi_settings",
            category = MobileActionCategory.SYSTEM,
            description = "Abre la pantalla de configuración de Wi-Fi y redes del teléfono.",
            sampleUtterance = "Abre los ajustes de Wi-Fi",
            functionSchemaJson = """
            {
              "name": "open_wifi_settings",
              "parameters": {}
            }
            """.trimIndent(),
            intentAction = "android.settings.WIFI_SETTINGS"
        ),
        MobileActionDef(
            id = "act_google_search",
            name = "google_search",
            category = MobileActionCategory.AUTOMATION,
            description = "Ejecuta una búsqueda en Google Grounding para obtener información actualizada en tiempo real.",
            sampleUtterance = "Busca en Google las últimas noticias de IA",
            functionSchemaJson = """
            {
              "name": "google_search",
              "parameters": {
                "query": "STRING"
              }
            }
            """.trimIndent(),
            intentAction = "android.intent.action.WEB_SEARCH"
        ),
        MobileActionDef(
            id = "act_camera",
            name = "take_photo_camera",
            category = MobileActionCategory.SYSTEM,
            description = "Abre la cámara para tomar una foto o capturar un documento.",
            sampleUtterance = "Toma una foto con la cámara",
            functionSchemaJson = """
            {
              "name": "take_photo_camera",
              "parameters": {}
            }
            """.trimIndent(),
            intentAction = "android.media.action.IMAGE_CAPTURE"
        ),
        MobileActionDef(
            id = "act_ocr",
            name = "scan_image_ocr",
            category = MobileActionCategory.AUTOMATION,
            description = "Escanea y reconoce texto en una imagen adjunta utilizando OCR.",
            sampleUtterance = "Extrae el texto de esta imagen con OCR",
            functionSchemaJson = """
            {
              "name": "scan_image_ocr",
              "parameters": {
                "image_uri": "STRING"
              }
            }
            """.trimIndent(),
            intentAction = "android.intent.action.VIEW"
        ),
        MobileActionDef(
            id = "act_github",
            name = "open_github_repository",
            category = MobileActionCategory.AUTOMATION,
            description = "Navega a un repositorio o búsqueda en GitHub.",
            sampleUtterance = "Busca en GitHub repositorios de Android Jetpack Compose",
            functionSchemaJson = """
            {
              "name": "open_github_repository",
              "parameters": {
                "repo_or_search": "STRING"
              }
            }
            """.trimIndent(),
            intentAction = "android.intent.action.VIEW"
        )
    )

    fun executeActionIntent(
        actionName: String,
        params: Map<String, String>
    ): Pair<Boolean, String> {
        return try {
            when (actionName) {
                "open_any_installed_app" -> {
                    val appName = params["app_name"] ?: "Gmail"
                    launchAppByName(appName)
                }

                "open_gmail_compose" -> {
                    val recipient = params["recipient"] ?: ""
                    val subject = params["subject"] ?: "Mensaje enviado desde JARVIS AI"
                    val body = params["body"] ?: ""

                    val intent = Intent(Intent.ACTION_SENDTO).apply {
                        data = Uri.parse("mailto:$recipient")
                        putExtra(Intent.EXTRA_SUBJECT, subject)
                        putExtra(Intent.EXTRA_TEXT, body)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    speak("Redactando correo para $recipient")
                    Pair(true, "Gmail compose intent dispatched ($recipient)")
                }

                "open_notion_page" -> {
                    val pageTitle = params["page_title"] ?: "Proyectos"
                    val notionUri = Uri.parse("https://www.notion.so/search?q=${Uri.encode(pageTitle)}")
                    val intent = Intent(Intent.ACTION_VIEW, notionUri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    speak("Abriendo Notion en la página $pageTitle")
                    Pair(true, "Notion search deep-link launched for '$pageTitle'")
                }

                "send_whatsapp_openclaw" -> {
                    val contact = params["phone_or_contact"] ?: ""
                    val message = params["message"] ?: ""
                    val cleanPhone = contact.replace("[^0-9]".toRegex(), "")

                    val uri = if (cleanPhone.isNotEmpty()) {
                        Uri.parse("https://api.whatsapp.com/send?phone=$cleanPhone&text=${Uri.encode(message)}")
                    } else {
                        Uri.parse("https://api.whatsapp.com/send?text=${Uri.encode(message)}")
                    }

                    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    speak("Abriendo WhatsApp con el mensaje redactado para $contact")
                    Pair(
                        true,
                        "Se abrió WhatsApp con el mensaje redactado para $contact. El mensaje NO está " +
                            "enviado: lo tiene que confirmar el usuario, y ningún webhook de OpenClaw " +
                            "interviene en esta ruta."
                    )
                }

                "open_spotify_media" -> {
                    val query = params["search_query"] ?: ""
                    val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                        putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                        putExtra(SearchManager_QUERY, query)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        context.startActivity(intent)
                    } catch (e: Exception) {
                        launchAppByName("Spotify")
                    }
                    speak("Abriendo Spotify para reproducir $query")
                    Pair(true, "Spotify media intent dispatched for '$query'")
                }

                "open_youtube_video" -> {
                    val query = params["search_query"] ?: ""
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    speak("Buscando $query en YouTube")
                    Pair(true, "YouTube search intent dispatched for '$query'")
                }

                "create_calendar_event" -> {
                    val title = params["title"] ?: "Reunión de Agente IA"
                    val description = params["description"] ?: "Creado por JARVIS"
                    val location = params["location"] ?: ""

                    val intent = Intent(Intent.ACTION_INSERT).apply {
                        data = CalendarContract.Events.CONTENT_URI
                        putExtra(CalendarContract.Events.TITLE, title)
                        putExtra(CalendarContract.Events.DESCRIPTION, description)
                        putExtra(CalendarContract.Events.EVENT_LOCATION, location)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    // ACTION_INSERT abre el formulario de evento nuevo prellenado: el evento no
                    // existe hasta que el usuario pulsa guardar, así que la voz no lo da por creado.
                    speak("Abriendo el calendario con el evento $title escrito. Pulsa guardar para crearlo.")
                    Pair(true, "Formulario de evento nuevo abierto en el calendario con '$title' prellenado " +
                        "(el evento no queda creado hasta que el usuario lo guarda).")
                }

                "show_map_location" -> {
                    val query = params["query"] ?: "Restaurante"
                    val mapUri = Uri.parse("geo:0,0?q=${Uri.encode(query)}")
                    val intent = Intent(Intent.ACTION_VIEW, mapUri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    speak("Buscando $query en Google Maps")
                    Pair(true, "Google Maps location query launched for '$query'")
                }

                "create_contact" -> {
                    val name = params["name"] ?: "Nuevo Contacto"
                    val phone = params["phone"] ?: ""
                    val email = params["email"] ?: ""

                    val intent = Intent(Intent.ACTION_INSERT).apply {
                        type = ContactsContract.RawContacts.CONTENT_TYPE
                        putExtra(ContactsContract.Intents.Insert.NAME, name)
                        putExtra(ContactsContract.Intents.Insert.PHONE, phone)
                        putExtra(ContactsContract.Intents.Insert.EMAIL, email)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    speak("Agregando a $name a tus contactos")
                    Pair(true, "Contacts insert intent launched for '$name'")
                }

                "open_wifi_settings" -> {
                    val intent = Intent(Settings.ACTION_WIFI_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    speak("Abriendo ajustes de Wi-Fi")
                    Pair(true, "Wi-Fi Settings launched")
                }

                "google_search" -> {
                    val query = params["query"] ?: "Google Search AI"
                    val searchUri = Uri.parse("https://www.google.com/search?q=${Uri.encode(query)}")
                    val intent = Intent(Intent.ACTION_VIEW, searchUri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    speak("Abriendo la búsqueda de Google para $query")
                    Pair(
                        true,
                        "Se abrió la búsqueda '$query' en el navegador. No es búsqueda con grounding: " +
                            "la app no recibe los resultados de vuelta."
                    )
                }

                "toggle_flashlight" -> {
                    val state = params["state"]?.lowercase() ?: "on"
                    val turnOn = state != "off" && state != "apagar" && state != "false"
                    try {
                        val cameraManager = context.getSystemService(android.content.Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                        val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                            try {
                                cameraManager.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                            } catch (e: Exception) { false }
                        } ?: cameraManager.cameraIdList.firstOrNull()

                        if (cameraId != null) {
                            cameraManager.setTorchMode(cameraId, turnOn)
                            val stateText = if (turnOn) "encendida" else "apagada"
                            speak("Linterna $stateText")
                            Pair(true, "Linterna $stateText")
                        } else {
                            speak("Dispositivo no dispone de linterna")
                            Pair(false, "No camera with flash found")
                        }
                    } catch (e: Exception) {
                        // Este bloque es el camino de fallo: el LED no cambió. Antes decía (y voz)
                        // "Linterna encendida", exactamente lo contrario de lo que pasó.
                        speak("No pude controlar la linterna")
                        Pair(false, "El sistema rechazó el control de la linterna: ${e.message}")
                    }
                }

                "take_photo_camera" -> {
                    // context.startActivity() con ACTION_IMAGE_CAPTURE lo deniega Android para
                    // quien declara CAMERA sin tenerla concedida (medido en el Vivo: "Permission
                    // Denial ... with revoked permission"). El contrato del sistema, en cambio,
                    // concede el permiso efímero para ESA petición y además devuelve la foto.
                    val lanzador = lanzadorCaptura
                    if (lanzador == null) {
                        speak("No hay lanzador de captura en esta pantalla")
                        Pair(
                            false,
                            "Acción de cámara no iniciada: esta ruta no tiene registrado el " +
                                "ActivityResultLauncher de la pantalla, así que nadie puede abrir " +
                                "la cámara del sistema."
                        )
                    } else {
                        lanzador()
                        speak("Abriendo la cámara del sistema")
                        Pair(
                            true,
                            "Se pidió al sistema la captura por su propio contrato de cámara. " +
                                "El resultado llega como mensaje nuevo de esta conversación, con " +
                                "la ruta y los bytes reales del fichero si la foto se guarda. " +
                                "Ninguna imagen se analiza ni se convierte a texto: no hay motor OCR."
                        )
                    }
                }

                "scan_image_ocr" -> {
                    // No se captura ni se procesa ninguna imagen aquí: OcrProcessor se construía y se
                    // descartaba, y el chat mostraba "OCR Vision text engine active" como resultado.
                    speak("La acción de OCR no tiene ninguna imagen que procesar")
                    Pair(
                        false,
                        "Ninguna imagen llegó a OCR en esta ruta: no hay texto reconocido que informar."
                    )
                }

                "open_github_repository" -> {
                    val target = params["repo_or_search"] ?: "android"
                    val url = if (target.startsWith("http")) target else "https://github.com/search?q=${Uri.encode(target)}"
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    speak("Abriendo GitHub para $target")
                    Pair(
                        true,
                        "Se abrió $url en el navegador. No hay módulo GitHub conectado: la app no " +
                            "consulta la API ni lee el repositorio, solo abre el enlace."
                    )
                }

                "falta_datos" -> {
                    val accion = params["accion"] ?: "la acción"
                    val falta = params["falta"] ?: "un dato obligatorio"
                    speak("Necesito $falta para $accion")
                    Toast.makeText(context, "Falta $falta", Toast.LENGTH_SHORT).show()
                    Pair(false, "No se ejecutó '$accion': falta $falta. La app no rellena ese dato por su cuenta.")
                }

                else -> {
                    // Antes esta rama devolvía true con un texto de ejecución inventado: el chat lo
                    // mostraba como "Acción ejecutada en el dispositivo" y el modelo recibía ese
                    // texto como si fuera el resultado real del sistema. Sin Intent mapeado no se
                    // ejecuta nada, y eso es lo que hay que devolver.
                    Toast.makeText(context, "Sin acción del sistema para: $actionName", Toast.LENGTH_SHORT).show()
                    Pair(
                        false,
                        "Ningún Intent mapeado para la acción '$actionName': no se ejecutó nada en el dispositivo."
                    )
                }
            }
        } catch (e: Exception) {
            Pair(false, "Intent dispatch error: ${e.message}")
        }
    }

    /**
     * Heurística en español que mapea la frase del usuario a una acción del catálogo: palabras
     * clave y unas cuantas regex. NO hay ningún modelo detrás: el KDoc anterior prometía una
     * "FunctionGemma / Qwen 3.5 simulator" y en esta build no se carga ningún modelo en el proceso,
     * así que quien interpreta es este `when`. Si la frase no cae en ninguna rama devuelve acción
     * vacía y el turno se manda tal cual al runtime HTTP configurado.
     */
    fun parseNaturalLanguageToFunctionCall(prompt: String): Pair<String, Map<String, String>> {
        val lower = prompt.lowercase()
        return when {
            lower.contains("youtube") || lower.contains("video") -> {
                Pair(
                    "open_youtube_video",
                    mapOf("search_query" to prompt.replace("busca en youtube", "").replace("youtube", "").trim())
                )
            }
            lower.contains("spotify") || lower.contains("música") || lower.contains("canción") -> {
                Pair(
                    "open_spotify_media",
                    mapOf("search_query" to prompt.replace("pon en spotify", "").replace("spotify", "").trim())
                )
            }
            lower.contains("mapa") || lower.contains("donde queda") || lower.contains("ubicación") || lower.contains("restaurante") -> {
                Pair(
                    "show_map_location",
                    mapOf("query" to prompt)
                )
            }
            lower.contains("correo") || lower.contains("gmail") || lower.contains("email") -> {
                val destinatario = Regex("(?:a|para)\\s+([\\w.+-]+@[\\w.-]+)").find(prompt)?.groupValues?.get(1)
                if (destinatario == null) {
                    // Antes caía en "contacto@ejemplo.com": un Intent real de redacción con un
                    // destinatario inventado por la app.
                    Pair("falta_datos", mapOf("accion" to "open_gmail_compose", "falta" to "el destinatario con su dirección de correo"))
                } else {
                    Pair(
                        "open_gmail_compose",
                        mapOf("recipient" to destinatario, "subject" to "Mensaje enviado desde CLAW", "body" to prompt)
                    )
                }
            }
            lower.contains("notion") -> {
                val query = prompt.substringAfter("notion", "Proyectos").trim()
                Pair(
                    "open_notion_page",
                    mapOf("page_title" to if (query.isNotBlank()) query else "Notas de CLAW")
                )
            }
            lower.contains("whatsapp") || lower.contains("mensaj") || lower.contains("openclaw") -> {
                val numero = Regex("\\+?\\d[\\d\\s-]{6,}").find(prompt)?.value?.trim()
                if (numero == null) {
                    // "+573000000000" era el valor por defecto: se abría WhatsApp con un número
                    // que nadie pidió y que puede no existir.
                    Pair("falta_datos", mapOf("accion" to "send_whatsapp_openclaw", "falta" to "el número o contacto de destino"))
                } else {
                    Pair("send_whatsapp_openclaw", mapOf("phone_or_contact" to numero, "message" to prompt))
                }
            }
            lower.contains("calendario") || lower.contains("evento") || lower.contains("reunión") || lower.contains("almuerzo") -> {
                Pair(
                    "create_calendar_event",
                    // "Oficina / Remoto" se escribía como ubicación que el usuario nunca dijo: el
                    // formulario del calendario la mostraba como si fuera su pedido. Sin ubicación
                    // en la frase, el campo queda vacío.
                    mapOf("title" to prompt, "description" to "Creado por CLAW")
                )
            }
            lower.contains("contacto") || lower.contains("agrega a") || lower.contains("guarda a") -> {
                val telefono = Regex("\\+?\\d[\\d\\s-]{6,}").find(prompt)?.value?.trim()
                val nombre = Regex("(?:agrega|agregar|guarda|guardar)\\s+a?\\s*(.+?)\\s+con").find(prompt)?.groupValues?.get(1)?.trim()
                if (nombre.isNullOrBlank() || telefono == null) {
                    // "Nuevo Contacto IA" + "+573001234567" se escribían en la agenda del usuario.
                    Pair("falta_datos", mapOf("accion" to "create_contact", "falta" to "el nombre y el teléfono de la persona"))
                } else {
                    Pair("create_contact", mapOf("name" to nombre, "phone" to telefono))
                }
            }
            lower.contains("wifi") || lower.contains("red") || lower.contains("ajustes") -> {
                Pair(
                    "open_wifi_settings",
                    emptyMap()
                )
            }
            lower.contains("busca en google") || lower.contains("investiga") || lower.contains("google search") -> {
                val searchQuery = prompt.replace("busca en google", "").replace("investiga", "").trim()
                Pair(
                    "google_search",
                    mapOf("query" to if (searchQuery.isNotBlank()) searchQuery else prompt)
                )
            }
            lower.contains("linterna") || lower.contains("flash") -> {
                val turnOn = !lower.contains("apaga") && !lower.contains("desactiva")
                Pair("toggle_flashlight", mapOf("state" to if (turnOn) "on" else "off"))
            }
            lower.contains("cámara") || lower.contains("foto") || lower.contains("tomar foto") -> {
                Pair("take_photo_camera", emptyMap())
            }
            lower.contains("ocr") || lower.contains("escanea") || lower.contains("extrae texto") -> {
                Pair("scan_image_ocr", emptyMap())
            }
            lower.contains("github") || lower.contains("repositorio") -> {
                val query = prompt.replace("busca en github", "").replace("github", "").trim()
                Pair("open_github_repository", mapOf("repo_or_search" to if (query.isNotBlank()) query else "android"))
            }
            lower.contains("abre ") || lower.contains("abrir ") || lower.contains("inicia ") || lower.contains("launch ") || lower.contains("chrome") -> {
                val appTarget = if (lower.contains("chrome") || lower.contains("google")) {
                    "Chrome"
                } else {
                    prompt.substringAfter("abre ").substringAfter("abrir ").substringAfter("inicia ").trim().takeWhile { it != ' ' && it != '.' }
                }
                
                Pair(
                    "open_any_installed_app",
                    mapOf("app_name" to if (appTarget.isNotBlank()) appTarget else "Google")
                )
            }
            else -> {
                Pair("", emptyMap())
            }
        }
    }
    companion object {
        private const val SearchManager_QUERY = "query"
    }
}
