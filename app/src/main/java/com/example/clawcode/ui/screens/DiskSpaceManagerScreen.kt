package com.example.clawcode.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.clawcode.core.storage.DiskSpaceManager
import com.example.clawcode.core.storage.StorageOverview
import com.example.clawcode.ui.theme.*
import com.example.clawcode.viewmodel.ClawViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DiskSpaceManagerScreen(viewModel: ClawViewModel) {
    val context = LocalContext.current
    val diskSpaceManager = remember { DiskSpaceManager(context) }
    val scope = rememberCoroutineScope()
    // null = midiendo. El recorrido de carpetas iba en el hilo principal y congelaba la pantalla.
    var storageOverview by remember { mutableStateOf<StorageOverview?>(null) }
    var actionMessage by remember { mutableStateOf<String?>(null) }

    fun refreshStorage() {
        scope.launch { storageOverview = withContext(Dispatchers.IO) { diskSpaceManager.getStorageOverview() } }
    }

    LaunchedEffect(Unit) { refreshStorage() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "Gestor de Almacenamiento y Modelos",
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary
                    )
                )
                Text(
                    text = "Optimiza el espacio utilizado por modelos local GGUF en tu dispositivo",
                    style = MaterialTheme.typography.bodySmall.copy(color = TextSecondary)
                )
            }

            IconButton(onClick = { refreshStorage() }) {
                Icon(Icons.Default.Refresh, contentDescription = "Recargar", tint = NeonEmerald)
            }
        }

        actionMessage?.let { msg ->
            Surface(
                color = NeonEmerald.copy(alpha = 0.2f),
                border = androidx.compose.foundation.BorderStroke(1.dp, NeonEmerald),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = msg,
                    color = NeonEmerald,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        // Banner del dispositivo y el almacenamiento
        Surface(
            color = DarkSurface,
            shape = RoundedCornerShape(14.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, DarkBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Info, contentDescription = "Info", tint = NeonSecondary, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        // El nombre del aparato estaba escrito a mano y ademas mal: la cabecera decia
                        // un modelo que no es el de este telefono. Se lee del propio Build.
                        text = "Información de Peso y Datos (${android.os.Build.MODEL} / Android ${android.os.Build.VERSION.RELEASE})",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = NeonSecondary
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    // "~25 MB" era un literal que nadie leía del APK, y LiteRT/Llama no corren en esta
                    // build: sólo se listan archivos GGUF descargados, y eso sí se mide en disco.
                    text = "El tamaño del APK no se mide en esta pantalla: no hay lectura del paquete que lo respalde, así que se muestra sin valor. Lo que sí se mide son las carpetas de esta app (modelos, caché y datos internos), listadas abajo con su peso real; puedes eliminar modelos no utilizados para recuperar espacio.",
                    fontSize = 11.sp,
                    color = TextSecondary,
                    lineHeight = 16.sp
                )
            }
        }

        val ov = storageOverview
        if (ov == null) {
            Text("Midiendo las carpetas de la app…", fontSize = 12.sp, color = TextMuted)
            return@Column
        }

        // Main Storage Breakdown Card
        Surface(
            color = DarkSurface,
            shape = RoundedCornerShape(16.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, NeonEmerald.copy(alpha = 0.5f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Resumen de Memoria en Disco", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = NeonEmerald)
                    Text(
                        if (ov.freeDeviceStorageGb >= 0f)
                            "${String.format("%.1f", ov.freeDeviceStorageGb)} GB libres en el dispositivo"
                        else "Almacenamiento libre sin medir",
                        fontSize = 11.sp,
                        color = TextMuted
                    )
                }

                // Antes el gestor caía en 16.4/128.0 GB "típicos" si StatFs fallaba y aquí se
                // mostraban como medidos. Ahora -1 significa sin medir y se dice tal cual.
                if (ov.totalDeviceStorageGb < 0f) {
                    Text(
                        text = "StatFs no devolvió la capacidad del dispositivo: las cifras de GB no " +
                                "están disponibles. Los MB de Modelos/Caché/Datos sí son suma real de archivos.",
                        fontSize = 10.sp,
                        color = WarningAmber,
                        lineHeight = 14.sp
                    )
                }

                // Storage Progress Bar
                // Antes: (totalUsedMb / 5000f).coerceIn(0.05f, 1f). 5000 MB era una capacidad inventada
                // y el suelo 0.05 pintaba uso aunque la carpeta estuviera vacía. Ahora la fracción real
                // de uso de la app sobre la capacidad que StatFs declara (totalDeviceStorageGb).
                val totalUsedMb = ov.modelsStorageMb + ov.cacheStorageMb + ov.internalDataStorageMb
                val capacidadDeclaradaMb = ov.totalDeviceStorageGb * 1024f
                val fraccionDeUso = if (capacidadDeclaradaMb > 0f) {
                    (totalUsedMb / capacidadDeclaradaMb).coerceIn(0f, 1f)
                } else 0f
                LinearProgressIndicator(
                    progress = { fraccionDeUso },
                    modifier = Modifier.fillMaxWidth().height(8.dp),
                    color = NeonEmerald,
                    trackColor = DarkBackground
                )
                Text(
                    text = if (ov.totalDeviceStorageGb >= 0f)
                        "Uso de la app (${String.format("%.1f", totalUsedMb)} MB) sobre los " +
                            "${String.format("%.1f", ov.totalDeviceStorageGb)} GB declarados por StatFs."
                    else
                        "Uso de la app: ${String.format("%.1f", totalUsedMb)} MB. Capacidad total del " +
                            "dispositivo sin medir, así que el porcentaje no está disponible.",
                    fontSize = 10.sp,
                    color = TextMuted
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    StorageMetricBadge(
                        label = "Modelos GGUF",
                        value = "${String.format("%.1f", ov.modelsStorageMb)} MB",
                        color = NeonEmerald
                    )
                    StorageMetricBadge(
                        label = "Caché Temporal",
                        value = "${String.format("%.1f", ov.cacheStorageMb)} MB",
                        color = WarningAmber
                    )
                    StorageMetricBadge(
                        label = "Datos Internos",
                        value = "${String.format("%.1f", ov.internalDataStorageMb)} MB",
                        color = NeonSecondary
                    )
                }

                HorizontalDivider(color = DarkBorder)

                // Quick Action Buttons
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = {
                            scope.launch {
                                val success = withContext(Dispatchers.IO) { diskSpaceManager.clearCache() }
                                actionMessage = if (success) "✓ Caché temporal eliminada exitosamente." else "Error al limpiar caché."
                                refreshStorage()
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = WarningAmber),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.CleaningServices, contentDescription = "Limpiar", tint = DarkBackground, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Limpiar Caché", color = DarkBackground, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }

                    OutlinedButton(
                        onClick = { refreshStorage() },
                        shape = RoundedCornerShape(10.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, NeonEmerald),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.FolderZip, contentDescription = "Escanear", tint = NeonEmerald, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Escanear Disco", color = NeonEmerald, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Installed Model Files Section
        Text(
            text = "Archivos de Modelos Locales (${ov.modelItems.size})",
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            color = TextPrimary
        )

        if (ov.modelItems.isEmpty()) {
            Surface(
                color = DarkSurface,
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, DarkBorder),
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(Icons.Default.ModelTraining, contentDescription = "No models", tint = TextMuted, modifier = Modifier.size(36.dp))
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("No hay modelos pesados descargados localmente.", color = TextMuted, fontSize = 12.sp)
                    Text("El APK no trae pesos embebidos: los turnos salen al runtime HTTP configurado, y en esta build no hay modelo local cargado en el dispositivo.", color = TextSecondary, fontSize = 11.sp)
                }
            }
        } else {
            ov.modelItems.forEach { modelItem ->
                Surface(
                    color = DarkSurface,
                    shape = RoundedCornerShape(12.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, DarkBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp).fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(Icons.Default.SdStorage, contentDescription = "GGUF", tint = NeonEmerald, modifier = Modifier.size(24.dp))
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(modelItem.name, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                                Text("${String.format("%.1f", modelItem.sizeMb)} MB • Modificado: ${modelItem.lastModified}", fontSize = 10.sp, color = TextMuted)
                            }
                        }

                        IconButton(
                            onClick = {
                                scope.launch {
                                    val success = withContext(Dispatchers.IO) { diskSpaceManager.deleteModel(modelItem.id) }
                                    actionMessage = if (success) "✓ Modelo '${modelItem.name}' eliminado." else "Error al eliminar modelo."
                                    refreshStorage()
                                }
                            }
                        ) {
                            Icon(Icons.Default.Delete, contentDescription = "Eliminar", tint = RedError)
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(24.dp))
    }
}

@Composable
fun StorageMetricBadge(label: String, value: String, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold, color = color)
        Text(label, fontSize = 10.sp, color = TextMuted)
    }
}
