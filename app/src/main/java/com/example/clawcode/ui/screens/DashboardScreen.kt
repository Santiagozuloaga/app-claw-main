package com.example.clawcode.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.clawcode.data.model.TaskPerformanceMetrics
import com.example.clawcode.data.model.TaskStatus
import com.example.clawcode.ui.theme.*
import com.example.clawcode.viewmodel.ClawViewModel
import java.util.Locale

@Composable
fun DashboardScreen(
    viewModel: ClawViewModel,
    onNavigateToChat: () -> Unit,
    onNavigateToLive: (() -> Unit)? = null,
    onNavigateToConfig: (() -> Unit)? = null,
    onNavigateToConsole: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val palette = LocalDynamicThemePalette.current
    
    val hardware by viewModel.hardwareTelemetry.collectAsState()
    val tasks by viewModel.tasks.collectAsState()
    val modfile by viewModel.jarvisModfile.collectAsState()
    val ollamaConfig by viewModel.ollamaConfig.collectAsState()
    val consoleLogs by viewModel.consoleLogs.collectAsState()
    val mensajes by viewModel.chatMessages.collectAsState()

    // Borrado el launcher de permiso de micro, `isVoiceListeningShowing` y `recognizedSpeechText`:
    // ningun boton de esta pantalla llamaba a `audioPermissionLauncher.launch(...)`, asi que el
    // dialog de voz era inalcanzable desde el Dashboard. El dictado vivo esta en JarvisChatScreen.

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(DarkBackground)
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Welcome Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Bienvenido, Santiago",
                    style = MaterialTheme.typography.headlineMedium.copy(
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary
                    )
                )
                Text(
                    // "en línea y listo" era un literal: la pantalla no sondeaba nada y lo decía en
                    // la primera ejecución, con el runtime apagado. Ahora sale del mismo estado que
                    // escribe el motor tras una respuesta HTTP real.
                    text = if (ollamaConfig.isConnected)
                        "Runtime HTTP confirmado por inferencia previa."
                    else
                        "Sin inferencia confirmada todavía: esta sesión no ha hablado con el runtime.",
                    style = MaterialTheme.typography.bodyMedium.copy(
                        color = TextSecondary
                    )
                )
            }
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .background(DarkSurfaceVariant, CircleShape)
                    .border(1.dp, DarkBorder, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.Person, contentDescription = "Perfil", tint = NeonPrimary)
            }
        }

        Spacer(modifier = Modifier.height(24.dp))

        // System Status Grid
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StatusCard(
                title = "CPU",
                value = if (hardware.cpuTotalJiffies > 0L) "${hardware.cpuUsagePercent}%" else "sin medir",
                subtitle = "${hardware.cpuCores} Núcleos",
                icon = Icons.Default.Memory,
                iconColor = NeonPrimary,
                modifier = Modifier.weight(1f)
            )
            StatusCard(
                title = "GPU/NPU",
                // Antes decía "ACTIVO" fijo, encima de un subtítulo que decía "Ninguno".
                value = if (hardware.npuGpuAccelerator.startsWith("Ninguno")) "NINGUNO" else "ACTIVO",
                subtitle = hardware.npuGpuAccelerator.take(34),
                icon = Icons.Default.DeveloperBoard,
                iconColor = if (hardware.npuGpuAccelerator.startsWith("Ninguno")) TextMuted else NeonSecondary,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StatusCard(
                title = "RAM",
                value = if (hardware.ramTotalGb > 0f) "${"%.1f".format(hardware.ramUsedGb)} GB" else "sin medir",
                subtitle = "de ${hardware.ramTotalGb} GB",
                icon = Icons.Default.Storage,
                iconColor = WarningAmber,
                modifier = Modifier.weight(1f)
            )
            StatusCard(
                title = "Tokens",
                value = if (hardware.totalContextTokens > 0) "${hardware.totalContextTokens}" else "sin medir",
                subtitle = if (hardware.tokensPerSecond > 0f) "${hardware.tokensPerSecond} t/s" else "sin turno medido",
                icon = Icons.Default.GraphicEq,
                iconColor = NeonTeal,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            StatusCard(
                title = "Batería",
                value = if (hardware.batteryLevelPercent in 0..100) "${hardware.batteryLevelPercent}%" else "sin sondeo",
                subtitle = "${hardware.batteryTemperatureC}°C",
                icon = Icons.Default.BatteryChargingFull,
                iconColor = if (hardware.batteryLevelPercent in 0..100 && hardware.batteryLevelPercent > 20) NeonPrimary else RedError,
                modifier = Modifier.weight(1f)
            )
            StatusCard(
                title = "Modelo",
                value = if (ollamaConfig.useOnDeviceLiteRTFallback) "SIN RUNTIME" else "HTTP",
                subtitle = modfile.baseModel,
                icon = Icons.Default.CloudSync,
                iconColor = NeonPrimary,
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        // Recent Conversation
        SectionTitle("ÚLTIMA CONVERSACIÓN")
        Spacer(modifier = Modifier.height(12.dp))
        Surface(
            modifier = Modifier.fillMaxWidth().clickable { onNavigateToChat() },
            color = DarkSurfaceVariant,
            shape = RoundedCornerShape(12.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, DarkBorder)
        ) {
            Row(
                modifier = Modifier.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .background(DarkBackground, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.AutoMirrored.Filled.Chat, contentDescription = "Chat", tint = NeonPrimary, modifier = Modifier.size(20.dp))
                }
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    // Era texto de relleno ("Análisis de código reciente / 2 advertencias menores")
                    // que no correspondía a ninguna conversación. Ahora muestra el último intercambio real.
                    val ultimoUsuario = mensajes.lastOrNull { it.sender == "USER" }?.text
                    val ultimaRespuesta = mensajes.lastOrNull { it.sender == "JARVIS" && it.id != "c-1" }?.text
                    Text(
                        ultimoUsuario?.take(42) ?: "Sin conversaciones todavía",
                        color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1
                    )
                    Text(
                        ultimaRespuesta?.take(120) ?: "Escribe algo en el chat: aquí verás lo que respondió el runtime.",
                        color = TextSecondary, fontSize = 12.sp, maxLines = 2
                    )
                }
                Icon(Icons.AutoMirrored.Filled.ArrowForwardIos, contentDescription = "Abrir", tint = TextMuted, modifier = Modifier.size(16.dp))
            }
        }

        Spacer(modifier = Modifier.height(24.dp))

        // Quick Actions
        SectionTitle("ACCIONES RÁPIDAS")
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            QuickActionButton(
                title = "Chat",
                icon = Icons.AutoMirrored.Filled.Chat,
                color = NeonPrimary,
                modifier = Modifier.weight(1f),
                onClick = { onNavigateToChat() }
            )
            QuickActionButton(
                title = "Jarvis",
                icon = Icons.Default.GraphicEq,
                color = WarningAmber,
                modifier = Modifier.weight(1f),
                onClick = { if (onNavigateToLive != null) onNavigateToLive() }
            )
            QuickActionButton(
                title = "Consola",
                icon = Icons.Default.Terminal,
                color = NeonTeal,
                modifier = Modifier.weight(1f),
                onClick = { if (onNavigateToConsole != null) onNavigateToConsole() }
            )
            QuickActionButton(
                title = "Config",
                icon = Icons.Default.Settings,
                color = TextSecondary,
                modifier = Modifier.weight(1f),
                onClick = { if (onNavigateToConfig != null) onNavigateToConfig() }
            )
        }

        Spacer(modifier = Modifier.height(24.dp))

        // Diagnostic Console Feed Component
        com.example.clawcode.ui.components.DiagnosticConsole(
            logs = consoleLogs,
            onClearLogs = { viewModel.clearConsoleLogs() },
            // Sin estos dos argumentos el chip "Simulacion" de la consola no encendia nada y el
            // avatar de la cabecera se dibujaba siempre con el id 1, aunque el usuario hubiera
            // elegido otro en AvatarSelectionScreen.
            onInjectSimulatedLog = { sender, mensaje -> viewModel.injectSimulatedLog(sender, mensaje) },
            selectedAvatarId = modfile.selectedAvatarId
        )
    }
}

@Composable
fun StatusCard(
    title: String,
    value: String,
    subtitle: String,
    icon: ImageVector,
    iconColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = DarkSurfaceVariant,
        shape = RoundedCornerShape(12.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, DarkBorder)
    ) {
        Column(
            modifier = Modifier.padding(16.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, tint = iconColor, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(title, color = TextMuted, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
            Spacer(modifier = Modifier.height(12.dp))
            Text(value, color = TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Text(subtitle, color = TextSecondary, fontSize = 12.sp)
        }
    }
}

@Composable
fun QuickActionButton(
    title: String,
    icon: ImageVector,
    color: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        modifier = modifier.clickable { onClick() },
        color = DarkSurfaceVariant,
        shape = RoundedCornerShape(12.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, DarkBorder)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(28.dp))
            Spacer(modifier = Modifier.height(8.dp))
            Text(title, color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
fun SectionTitle(title: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(title, color = TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
    }
}

@Composable
fun VoiceInputRecognitionDialog(
    currentText: String,
    isListening: Boolean,
    palette: DynamicThemePalette,
    onDismiss: () -> Unit,
    onSendVoiceCommand: (String) -> Unit
) {
    val context = LocalContext.current
    var speechInputText by remember { mutableStateOf(currentText) }
    var listeningState by remember { mutableStateOf(isListening) }
    // Estado y comando eran el mismo campo: el dictado escribia "Escuchando...", "Procesando voz..."
    // y, en caso de fallo, una frase guionizada que 'Ejecutar' mandaba al modelo como si el usuario
    // la hubiera dictado. El estado vive aparte y el comando solo lo escribe onResults o el propio
    // usuario tecleandolo.
    var estadoVoz by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        var speechRecognizer: SpeechRecognizer? = null
        if (SpeechRecognizer.isRecognitionAvailable(context)) {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        listeningState = true
                        estadoVoz = "Escuchando. Di una orden."
                    }
                    override fun onBeginningOfSpeech() {
                        estadoVoz = "Procesando voz..."
                    }
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        listeningState = false
                    }
                    override fun onError(error: Int) {
                        listeningState = false
                        // Codigo real del reconocedor: sin el, "no se oyo nada" y "fallo el micro"
                        // se ven igual.
                        estadoVoz = "El reconocedor de voz no devolvio texto (error $error)."
                    }
                    override fun onResults(results: Bundle?) {
                        listeningState = false
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull() ?: ""
                        if (text.isNotBlank()) {
                            speechInputText = text
                            estadoVoz = null
                        } else {
                            estadoVoz = "No se reconocio ninguna palabra."
                        }
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Da una orden a JARVIS")
            }
            try {
                speechRecognizer.startListening(intent)
            } catch (e: Exception) {
                estadoVoz = "No se pudo abrir el micrófono: ${e.message}"
            }
        } else {
            estadoVoz = "Este dispositivo no ofrece reconocimiento de voz; escribe la orden."
        }
        onDispose {
            speechRecognizer?.destroy()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DarkSurface,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Mic, contentDescription = null, tint = NeonPrimary)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Entrada de Voz a Texto", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(if (listeningState) NeonPrimary.copy(alpha = 0.2f) else DarkBackground)
                        .border(2.dp, NeonPrimary, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.GraphicEq,
                        contentDescription = "Waveform",
                        tint = NeonPrimary,
                        modifier = Modifier.size(32.dp)
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
                OutlinedTextField(
                    value = speechInputText,
                    onValueChange = { speechInputText = it },
                    label = { Text("Texto Reconocido por Voz", color = TextMuted) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = NeonPrimary,
                        unfocusedBorderColor = DarkBorder,
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary
                    )
                )
                estadoVoz?.let { aviso ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        aviso,
                        style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSendVoiceCommand(speechInputText) },
                enabled = speechInputText.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = NeonPrimary, contentColor = DarkBackground)
            ) {
                Text("Ejecutar", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancelar", color = TextMuted)
            }
        }
    )
}
