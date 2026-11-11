package com.example.clawcode

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import com.example.clawcode.ui.screens.*
import com.example.clawcode.ui.theme.*
import com.example.clawcode.viewmodel.ClawViewModel

enum class NavigationTab(val route: String, val title: String, val icon: ImageVector) {
    DASHBOARD("dashboard", "Inicio", Icons.Default.Dashboard),
    JARVIS_AGENT("jarvis_agent", "Chat", Icons.Default.BubbleChart),
    CLAW_LIVE("claw_live", "Jarvis", Icons.Default.GraphicEq),
    TASKS_LOGS("tasks_logs", "Tareas", Icons.Default.Checklist),
    MEMORY("memory", "Memoria", Icons.Default.Memory),
    CONFIG_MODFILE("config_modfile", "Sistema", Icons.Default.Settings),
    CONSOLE("console", "Consola", Icons.Default.Terminal),
    // Estas dos pantallas existian y compilan desde el principio, pero no estaban en ninguna
    // navegacion: nadie podia abrirlas. El drawer recorre values(), asi que quedan accesibles.
    MOBILE_ACTIONS("mobile_actions", "Acciones", Icons.Default.PhoneAndroid),
    TERMINAL("terminal", "Terminal", Icons.Default.Code)
}

class MainActivity : ComponentActivity() {
    private val viewModel: ClawViewModel by viewModels()

    // El contrato de cámara del sistema es la única vía que abre la app de cámara desde una app que
    // declara CAMERA sin tenerla concedida: concede el permiso efímero para esa petición y devuelve
    // la imagen. TakePicturePreview entrega la vista previa, no la foto completa del sensor.
    private val lanzadorCaptura =
        registerForActivityResult(ActivityResultContracts.TakePicturePreview()) { bitmap ->
            viewModel.recibirCapturaDeCamara(bitmap)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        viewModel.mobileActionEngine.lanzadorCaptura = { lanzadorCaptura.launch(null) }
        setContent {
            val jarvisModfile by viewModel.jarvisModfile.collectAsStateWithLifecycle()
            val hardwareTelemetry by viewModel.hardwareTelemetry.collectAsStateWithLifecycle()

            ClawTheme(
                useAutoDynamicTheme = jarvisModfile.useAutoDynamicTheme,
                customThemeColorPreset = jarvisModfile.customThemeColorPreset,
                personality = jarvisModfile.personality,
                taskMode = jarvisModfile.currentTaskMode,
                temperatureC = hardwareTelemetry.batteryTemperatureC
            ) {
                MainAppScreen(viewModel = viewModel)
            }
        }
    }

    override fun onDestroy() {
        // El motor vive en el ViewModel y la pantalla no: si el lanzador se queda apuntando a esta
        // Activity, filtrarla no la libera.
        viewModel.mobileActionEngine.lanzadorCaptura = null
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainAppScreen(viewModel: ClawViewModel) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val activity = context as? android.app.Activity
    val coroutineScope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)

    // Check launch intent tab override (e.g. from Widget or Notification)
    val initialTab = remember {
        val navExtra = activity?.intent?.getStringExtra("navigate_to")
        when (navExtra) {
            "claw_live" -> NavigationTab.CLAW_LIVE
            "jarvis_agent" -> NavigationTab.JARVIS_AGENT
            "memory" -> NavigationTab.MEMORY
            else -> NavigationTab.DASHBOARD
        }
    }

    // El servicio de escucha no puede alcanzar el ViewModel, así que el comando dictado llega por
    // este bus y aquí se convierte en un turno de chat normal, con su paso por el runtime.
    DisposableEffect(viewModel) {
        com.example.clawcode.service.BusVoz.onComando = { comando ->
            viewModel.sendChatMessage(comando)
        }
        com.example.clawcode.service.BusVoz.onEstado = { estado ->
            viewModel.registrarEstadoVoz(estado)
        }
        onDispose {
            com.example.clawcode.service.BusVoz.onComando = null
            com.example.clawcode.service.BusVoz.onEstado = null
        }
    }

    // Accesibilidad v1 (tarea #52): la última respuesta TERMINADA se anuncia por la propia ventana,
    // con View.announceForAccessibility. Se decide aquí y no en el motor porque este effect es el que
    // ve el estado de carga del turno: con el stream la burbuja existe desde el primer token y
    // anunciarla la recitaría a medias. La regla vive en AnunciadorAccesibilidad, que sí se ejecuta
    // en el arnés. Sin lector de pantalla activo esto no suena: nada de aquí afirma que se leyó.
    val vistaAnclaje = androidx.compose.ui.platform.LocalView.current
    val mensajesChat by viewModel.chatMessages.collectAsStateWithLifecycle()
    val turnoEnCurso by viewModel.chatAwaitingRuntime.collectAsStateWithLifecycle()
    var ultimoAnuncioId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(mensajesChat, turnoEnCurso) {
        val anuncio = com.example.clawcode.service.AnunciadorAccesibilidad
            .siguienteAnuncio(mensajesChat, turnoEnCurso, ultimoAnuncioId) ?: return@LaunchedEffect
        // Se marca también el id aunque nadie escuche: si el usuario activa TalkBack más tarde, no
        // debe recitar todas las respuestas anteriores de la sesión.
        ultimoAnuncioId = anuncio.first
        vistaAnclaje.announceForAccessibility(anuncio.second)
    }

    var currentTab by remember { mutableStateOf(initialTab) }
    var tabStack by remember { mutableStateOf(listOf(initialTab)) }

    val jarvisModfile by viewModel.jarvisModfile.collectAsStateWithLifecycle()
    // El rótulo del cajón sale de ollamaConfig.modelName (persistido por PrefsOllamaConfigStore);
    // la lista de conversaciones, de las sesiones reales del motor.
    val ollamaConfig by viewModel.ollamaConfig.collectAsStateWithLifecycle()
    val sesiones by viewModel.sesiones.collectAsStateWithLifecycle()
    val sesionActiva by viewModel.sesionActiva.collectAsStateWithLifecycle()
    val consoleLogs by viewModel.consoleLogs.collectAsStateWithLifecycle()
    val drawerAvatarIcon = remember(jarvisModfile.selectedAvatarId) {
        when (jarvisModfile.selectedAvatarId) {
            1 -> Icons.Default.SmartToy
            2 -> Icons.Default.Psychology
            3 -> Icons.Default.SupportAgent
            4 -> Icons.Default.Memory
            5 -> Icons.Default.Face
            6 -> Icons.Default.AutoAwesome
            else -> Icons.Default.Terminal
        }
    }

    fun navigateTo(tab: NavigationTab) {
        if (currentTab != tab) {
            currentTab = tab
            tabStack = tabStack + tab
        }
        coroutineScope.launch { drawerState.close() }
    }

    // Android System Back Button Handling (<) - Minimizes app like Claude instead of closing process
    androidx.activity.compose.BackHandler(enabled = true) {
        if (drawerState.isOpen) {
            coroutineScope.launch { drawerState.close() }
        } else if (tabStack.size > 1 && currentTab != NavigationTab.DASHBOARD) {
            val newStack = tabStack.dropLast(1)
            tabStack = newStack
            currentTab = newStack.last()
        } else {
            // Move task to back (minimize app) so process remains alive in background
            activity?.moveTaskToBack(true)
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = DarkSurface,
                drawerContentColor = TextPrimary,
                modifier = Modifier.width(310.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp)
                ) {
                    // Drawer Header
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(vertical = 12.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = NeonEmerald.copy(alpha = 0.15f),
                            border = androidx.compose.foundation.BorderStroke(1.dp, NeonEmerald)
                        ) {
                            Icon(
                                imageVector = drawerAvatarIcon,
                                contentDescription = "Avatar",
                                tint = NeonEmerald,
                                modifier = Modifier
                                    .padding(8.dp)
                                    .size(24.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "CLAW ASSISTANT",
                                style = MaterialTheme.typography.titleMedium.copy(
                                    fontWeight = FontWeight.Bold,
                                    color = TextPrimary,
                                    letterSpacing = 1.sp
                                )
                            )
                            Text(
                                // "Gemini & Qwen 3.5 Local" prometía pesos locales que ninguna ruta
                                // carga: el nombre mostrado es ahora el modelo HTTP realmente configurado.
                                text = "v2.5 • runtime HTTP: ${ollamaConfig.modelName}",
                                style = MaterialTheme.typography.bodySmall.copy(color = TextMuted)
                            )
                        }
                    }

                    Divider(color = DarkBorder, thickness = 1.dp, modifier = Modifier.padding(vertical = 8.dp))

                    // "+ Nuevo Chat" Button (Gemini / Claude Style)
                    Button(
                        onClick = {
                            // D9: ya no es sólo un navigateTo al hilo único. Crea una conversación
                            // con su propio historial; con un turno en vuelo el motor la rechaza y
                            // hay que decirlo, porque abrir el chat sin sesión nueva parece que sí fue.
                            if (!viewModel.nuevaSesion()) {
                                Toast.makeText(
                                    context,
                                    "No se creó la conversación: hay una inferencia en curso " +
                                        "(se explica en la consola).",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            navigateTo(NavigationTab.JARVIS_AGENT)
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = NeonEmerald),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                            .testTag("btn_nueva_sesion")
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(imageVector = Icons.Default.Add, contentDescription = "Nuevo Chat", tint = Color.Black)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Nuevo Chat", color = Color.Black, fontWeight = FontWeight.Bold)
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // Conversaciones reales del motor. Antes esta lista pintaba 4 títulos inventados
                    // que no cargaban nada; ahora cada fila es una sesión con su propio hilo, y la
                    // marca de modelo sólo aparece si un turno de verdad se sirvió con él.
                    Text(
                        text = "💬 CONVERSACIONES (${sesiones.size})",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextMuted,
                        letterSpacing = 1.sp,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)
                    )

                    if (sesiones.isEmpty()) {
                        Text(
                            text = "Sin conversaciones todavía.",
                            fontSize = 11.sp,
                            color = TextMuted,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }

                    sesiones.forEach { sesion ->
                        val activa = sesion.id == sesionActiva
                        NavigationDrawerItem(
                            label = {
                                Column {
                                    Text(
                                        text = sesion.titulo,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        color = if (activa) TextPrimary else TextSecondary
                                    )
                                    Text(
                                        // El campo que se mira es el modelo de la sesion, no cuantos
                                        // turnos tiene: una sesion migrada con 15 turnos decia "sin turnos".
                                        text = if (sesion.modelo.isBlank()) "sin modelo" else "modelo: ${sesion.modelo}",
                                        fontSize = 10.sp,
                                        maxLines = 1,
                                        color = TextMuted
                                    )
                                }
                            },
                            icon = {
                                Icon(
                                    imageVector = Icons.Default.ChatBubbleOutline,
                                    contentDescription = null,
                                    tint = if (activa) NeonEmerald else TextMuted,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            selected = activa,
                            onClick = {
                                if (!viewModel.abrirSesion(sesion.id)) {
                                    Toast.makeText(
                                        context,
                                        "No se cambió de conversación: hay una inferencia en curso.",
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                                navigateTo(NavigationTab.JARVIS_AGENT)
                            },
                            badge = {
                                IconButton(
                                    onClick = { viewModel.borrarSesion(sesion.id) },
                                    modifier = Modifier
                                        .size(32.dp)
                                        .testTag("btn_borrar_sesion_${sesion.id}")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription = "Borrar ${sesion.titulo}",
                                        tint = RedError,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            },
                            colors = NavigationDrawerItemDefaults.colors(
                                unselectedContainerColor = Color.Transparent
                            ),
                            modifier = Modifier.height(56.dp).testTag("sesion_${sesion.id}")
                        )
                    }

                    Divider(color = DarkBorder, thickness = 1.dp, modifier = Modifier.padding(vertical = 12.dp))

                    // Secciones y Herramientas del Sistema
                    Text(
                        text = "🧭 SECCIONES Y HERRAMIENTAS",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextMuted,
                        letterSpacing = 1.sp,
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp)
                    )

                    NavigationTab.values().forEach { tab ->
                        val isSelected = currentTab == tab
                        NavigationDrawerItem(
                            label = {
                                Text(
                                    text = tab.title,
                                    fontSize = 13.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                    color = if (isSelected) NeonEmerald else TextPrimary
                                )
                            },
                            icon = {
                                Icon(
                                    imageVector = tab.icon,
                                    contentDescription = tab.title,
                                    tint = if (isSelected) NeonEmerald else TextMuted,
                                    modifier = Modifier.size(20.dp)
                                )
                            },
                            selected = isSelected,
                            onClick = { navigateTo(tab) },
                            colors = NavigationDrawerItemDefaults.colors(
                                selectedContainerColor = NeonEmerald.copy(alpha = 0.15f),
                                unselectedContainerColor = Color.Transparent
                            ),
                            modifier = Modifier.height(44.dp)
                        )
                    }
                }
            }
        }
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = DarkBackground,
            topBar = {
                ClawTopAppBar(
                    activeTab = currentTab,
                    viewModel = viewModel,
                    onOpenDrawer = { coroutineScope.launch { drawerState.open() } },
                    onNavigateToTab = { navigateTo(it) }
                )
            },
            bottomBar = {
                ClawBottomBar(
                    currentTab = currentTab,
                    onTabSelected = { navigateTo(it) }
                )
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                // El tema calculaba aviso termico y etiquetas de modo/personalidad y nadie los leia
                // nunca: se tiraban a la basura en cada recomposicion. Aqui se muestran.
                val palette = LocalDynamicThemePalette.current
                palette.thermalWarningText?.let { aviso ->
                    Text(
                        text = aviso,
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.5.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(RedError)
                            .padding(horizontal = 16.dp, vertical = 6.dp)
                    )
                }
                if (palette.activeTaskLabel.isNotBlank() || palette.activePersonalityLabel.isNotBlank()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "Modo: ${palette.activeTaskLabel}",
                            color = palette.secondary,
                            fontSize = 10.sp,
                            maxLines = 1
                        )
                        Text(
                            text = "Personalidad: ${palette.activePersonalityLabel}",
                            color = TextMuted,
                            fontSize = 10.sp,
                            maxLines = 1
                        )
                    }
                }
                when (currentTab) {
                    NavigationTab.DASHBOARD -> DashboardScreen(
                        viewModel = viewModel,
                        onNavigateToChat = { navigateTo(NavigationTab.JARVIS_AGENT) },
                        onNavigateToLive = { navigateTo(NavigationTab.CLAW_LIVE) },
                        onNavigateToConfig = { navigateTo(NavigationTab.CONFIG_MODFILE) },
                        onNavigateToConsole = { navigateTo(NavigationTab.CONSOLE) }
                    )
                    NavigationTab.JARVIS_AGENT -> JarvisChatScreen(
                        viewModel = viewModel,
                        onNavigateBack = { navigateTo(NavigationTab.DASHBOARD) },
                        onNavigateToLive = { navigateTo(NavigationTab.CLAW_LIVE) }
                    )
                    NavigationTab.CLAW_LIVE -> ClawLiveScreen(
                        viewModel = viewModel,
                        onNavigateToChat = { navigateTo(NavigationTab.JARVIS_AGENT) },
                        onNavigateBack = { navigateTo(NavigationTab.DASHBOARD) }
                    )
                    NavigationTab.TASKS_LOGS -> TasksScreen(
                        viewModel = viewModel
                    )
                    NavigationTab.MEMORY -> {
                        val memories by viewModel.memories.collectAsStateWithLifecycle()
                        val isCompacting by viewModel.isCompacting.collectAsStateWithLifecycle()
                        MemoryScreen(
                            memories = memories,
                            isCompacting = isCompacting,
                            onCompactMemory = { viewModel.compactMemory() },
                            onAddMemory = { k, c, v -> viewModel.addMemory(k, c, v) }
                        )
                    }
                    NavigationTab.CONFIG_MODFILE -> ConfigModfileScreen(
                        viewModel = viewModel
                    )
                    NavigationTab.CONSOLE -> UnifiedConsoleScreen(viewModel)
                    NavigationTab.MOBILE_ACTIONS -> MobileActionsScreen(viewModel)
                    NavigationTab.TERMINAL -> TerminalScreen(
                        viewModel = viewModel,
                        consoleLogs = consoleLogs,
                        onSendPrompt = { cmd -> viewModel.sendConsolePrompt(cmd) }
                    )
                }
                }
            }
        }
    }
}

@Composable
fun ClawTopAppBar(
    activeTab: NavigationTab,
    viewModel: ClawViewModel,
    onOpenDrawer: () -> Unit,
    onNavigateToTab: (NavigationTab) -> Unit
) {
    val palette = LocalDynamicThemePalette.current
    val jarvisModfile by viewModel.jarvisModfile.collectAsStateWithLifecycle()
    val activeGrounding by viewModel.activeGrounding.collectAsStateWithLifecycle()
    val ollamaConfig by viewModel.ollamaConfig.collectAsStateWithLifecycle()
    
    // La bandera de procesamiento local es una preferencia sin runtime detrás: mostrarla como
    // "SAFE MODE (Local)" vendía una ejecución en el dispositivo que no ocurre. El color ámbar se
    // conserva: sigue señalando el estado que requiere atención.
    val systemState = if (ollamaConfig.useOnDeviceLiteRTFallback) "PREFERENCIA LOCAL SIN RUNTIME" else "RUNTIME HTTP"
    val isSafeMode = ollamaConfig.useOnDeviceLiteRTFallback

    Column(modifier = Modifier.fillMaxWidth()) {
        Surface(
            color = palette.surface,
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, palette.border)
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .statusBarsPadding()
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // Left: Menu Hamburger Button & Logo
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = onOpenDrawer,
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Menu,
                                contentDescription = "Abrir Menú Principal",
                                tint = palette.primary,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "CLAW",
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontWeight = FontWeight.Bold,
                                color = palette.primary,
                                letterSpacing = 2.sp
                            )
                        )
                    }

                    // Middle: Indicators (System Status, Safe Mode, Grounding)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        // System Status
                        Box(
                            modifier = Modifier
                                .background(DarkBackground, RoundedCornerShape(6.dp))
                                .border(1.dp, if (isSafeMode) WarningAmber else NeonSecondary, RoundedCornerShape(6.dp))
                                .padding(horizontal = 6.dp, vertical = 3.dp)
                        ) {
                            Text(
                                text = systemState,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (isSafeMode) WarningAmber else NeonSecondary
                            )
                        }

                        // Grounding Status
                        if (activeGrounding != null) {
                            Box(
                                modifier = Modifier
                                    .background(DarkBackground, RoundedCornerShape(6.dp))
                                    .border(1.dp, NeonPrimary, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = "GROUNDING ACTIVO",
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = NeonPrimary
                                )
                            }
                        }
                    }

                    // Right: Console & Config Buttons
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        IconButton(
                            onClick = { onNavigateToTab(NavigationTab.CONSOLE) },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Terminal,
                                contentDescription = "Consola de Diagnóstico",
                                tint = if (activeTab == NavigationTab.CONSOLE) NeonEmerald else TextSecondary,
                                modifier = Modifier.size(22.dp)
                            )
                        }

                        IconButton(
                            onClick = { onNavigateToTab(NavigationTab.CONFIG_MODFILE) },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Settings,
                                contentDescription = "Configuración",
                                tint = if (activeTab == NavigationTab.CONFIG_MODFILE) NeonEmerald else TextSecondary,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}


@Composable
fun ClawBottomBar(
    currentTab: NavigationTab,
    onTabSelected: (NavigationTab) -> Unit
) {
    NavigationBar(
        containerColor = DarkSurface,
        contentColor = TextPrimary,
        tonalElevation = 0.dp,
        modifier = Modifier
            .navigationBarsPadding()
            .border(1.dp, DarkBorder)
    ) {
        val bottomTabs = listOf(
            NavigationTab.DASHBOARD,
            NavigationTab.JARVIS_AGENT,
            NavigationTab.CLAW_LIVE,
            NavigationTab.TASKS_LOGS,
            NavigationTab.MEMORY
        )
        bottomTabs.forEach { tab ->
            val isSelected = currentTab == tab
            NavigationBarItem(
                selected = isSelected,
                onClick = { onTabSelected(tab) },
                icon = {
                    Icon(
                        imageVector = tab.icon,
                        contentDescription = tab.title
                    )
                },
                label = {
                    Text(
                        text = tab.title,
                        fontSize = 10.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                    )
                },
                colors = NavigationBarItemDefaults.colors(
                    selectedIconColor = DarkBackground,
                    selectedTextColor = NeonEmerald,
                    indicatorColor = NeonEmerald,
                    unselectedIconColor = TextMuted,
                    unselectedTextColor = TextMuted
                ),
                modifier = Modifier.testTag("nav_tab_${tab.route}")
            )
        }
    }
}
