package com.intercom.segluky

import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

private val RidePanel = Color(0xFF12100E)
private val RidePanelLine = Color(0xFF2A2420)
private val RideInk = Color(0xFFF4F1EA)
private val RideMuted = Color(0xFF9B9389)
private val RideDim = Color(0xFF756D64)
private val RideOrange = Color(0xFFFF7A1A)
private val RideOrangeSoft = Color(0xFFFFB067)
private val RideBlue = Color(0xFF4FC3F7)

/**
 * Boton del perfil de inclinacion, a todo el ancho debajo de la fila
 * TEMP / MODO / RUMBO. Se muestra en MOTO tambien sin el WT9011 para poder
 * ver el historial; grabar sigue exigiendo el sensor conectado y calibrado.
 */
@Composable
internal fun RideEntryButton(onClick: () -> Unit) {
    val recording by RideRecorder.state.collectAsStateWithLifecycle()
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(recording.active) {
        if (recording.active) {
            while (true) {
                now = SystemClock.elapsedRealtime()
                delay(1_000L)
            }
        }
    }
    val active = recording.active
    val container = if (active) Color(0xFFB3261E) else MaterialTheme.colorScheme.primary
    val content = if (active) Color.White else Color(0xFF1A0E04)
    val started = recording.startedAtElapsedMs
    val elapsed = if (active && started != null) {
        (now - started).coerceAtLeast(0L)
    } else {
        recording.elapsedMs
    }
    val label = if (active) {
        "GRABANDO · ${formatClock(elapsed)}"
    } else {
        "PERFIL INCLINACIÓN DEL RECORRIDO"
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(container)
            .clickable(onClick = onClick)
            .semantics {
                contentDescription = if (active) {
                    "Perfil inclinómetro del recorrido en curso; abrir"
                } else {
                    "Abrir perfil inclinómetro del recorrido"
                }
                role = Role.Button
            },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = content,
            fontSize = 11.sp,
            lineHeight = 13.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = if (active) 0.4.sp else 0.2.sp,
            textAlign = TextAlign.Center,
            maxLines = 1
        )
    }
}

@Composable
internal fun RidesScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val snapshot by SafetyStateStore.snapshot.collectAsStateWithLifecycle()
    val wt9011 by Wt9011Controller.state.collectAsStateWithLifecycle()
    val recording by RideRecorder.state.collectAsStateWithLifecycle()
    val repository = remember(context) { RideRepository(context) }
    val scope = rememberCoroutineScope()
    var rides by remember { mutableStateOf<List<RideSummary>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var showDeleteAll by remember { mutableStateOf(false) }

    LaunchedEffect(recording.active, recording.lastRideId) {
        loading = true
        rides = withContext(Dispatchers.IO) { repository.list() }
        loading = false
    }
    BackHandler(enabled = selectedId != null) { selectedId = null }

    val selected = rides.firstOrNull { it.id == selectedId }
    if (selected != null) {
        RideDetailScreen(
            summary = selected,
            modifier = modifier,
            onBack = { selectedId = null },
            onShare = {
                if (!repository.share(selected.id)) {
                    Toast.makeText(
                        context,
                        "No se pudo compartir el CSV.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            },
            onShareMaps = {
                if (!repository.openRouteInGoogleMaps(selected)) {
                    Toast.makeText(
                        context,
                        "No hay coordenadas GPS de inicio y fin.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            },
            onDelete = {
                scope.launch {
                    val deleted = withContext(Dispatchers.IO) { repository.delete(selected.id) }
                    rides = withContext(Dispatchers.IO) { repository.list() }
                    selectedId = null
                    Toast.makeText(
                        context,
                        if (deleted) "Recorrido borrado." else "No se pudo borrar el recorrido.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        )
        return
    }

    val sensorReady = snapshot.vehicleProfile == VehicleProfile.MOTO && wt9011.functional
    val canStart = sensorReady && !recording.active && !recording.saving
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            RideControlCard(
                snapshot = snapshot,
                sensor = wt9011,
                recording = recording,
                sensorReady = sensorReady,
                canStart = canStart,
                onStart = {
                    message = null
                    if (!SafetyMonitorService.startRide(context)) {
                        message = "El WT9011 tiene que estar conectado y calibrado en MOTO."
                    }
                },
                onStop = { SafetyMonitorService.stopRide(context) }
            )
        }
        if (message != null) {
            item {
                Text(
                    text = message.orEmpty(),
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 12.sp
                )
            }
        }
        if (rides.isNotEmpty()) {
            item { RideMonthSummary(rides) }
            item {
                Text(
                    text = "RECIENTES",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.2.sp,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            items(rides, key = { it.id }) { ride ->
                RideCard(summary = ride, onClick = { selectedId = ride.id })
            }
            item {
                TextButton(
                    onClick = { showDeleteAll = true },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        "BORRAR TODOS LOS RECORRIDOS",
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        } else if (!loading) {
            item { RideEmptyState() }
        }
        if (loading) {
            item {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
        }
        item { Spacer(Modifier.height(8.dp)) }
    }

    if (showDeleteAll) {
        AlertDialog(
            onDismissRequest = { showDeleteAll = false },
            title = { Text("Borrar recorridos") },
            text = {
                Text(
                    if (rides.size == 1) {
                        "Se borrará el recorrido guardado. La grabación en curso, si existe, no se toca."
                    } else {
                        "Se borrarán los ${rides.size} recorridos guardados. " +
                            "La grabación en curso, si existe, no se toca."
                    }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteAll = false
                        scope.launch {
                            val deleted = withContext(Dispatchers.IO) { repository.deleteAll() }
                            rides = withContext(Dispatchers.IO) { repository.list() }
                            Toast.makeText(
                                context,
                                if (deleted > 0) {
                                    if (deleted == 1) "1 recorrido borrado."
                                    else "$deleted recorridos borrados."
                                } else {
                                    "No se pudo borrar ningún recorrido."
                                },
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                ) {
                    Text("BORRAR", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteAll = false }) { Text("CANCELAR") }
            }
        )
    }
}

@Composable
private fun RideControlCard(
    snapshot: SafetySnapshot,
    sensor: Wt9011State,
    recording: RideRecordingState,
    sensorReady: Boolean,
    canStart: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        tonalElevation = 0.dp
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (recording.active) "GRABANDO RECORRIDO" else "PERFIL DE INCLINACIÓN",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.8.sp
                )
                Text(
                    text = if (recording.active) formatClock(recording.elapsedMs) else "MOTO",
                    color = if (recording.active) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            val status = when {
                recording.active && !sensor.calibrated ->
                    "Calibrando el WT9011; mantén la moto vertical y quieta."
                snapshot.vehicleProfile != VehicleProfile.MOTO ->
                    "Disponible solo con TIPO DE VEHÍCULO en MOTO."
                !sensor.enabled -> "El sensor WT9011 está desactivado en Configuración > Sensores."
                !sensor.connected -> "Conecta el WT9011 para poder grabar."
                !sensor.calibrated -> "Calibra el WT9011 con la moto vertical y quieta."
                sensor.status == Wt9011Status.NO_DATA ->
                    "El sensor está conectado pero no llegan datos; revisa el enlace."
                snapshot.speedKmh == null ->
                    "WT9011 listo · GPS sin velocidad; la gráfica quedará sin línea azul."
                else -> "WT9011 listo · inclinación y velocidad GPS."
            }
            Text(
                text = status,
                color = if (sensorReady) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
                lineHeight = 16.sp
            )

            if (recording.active) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    RideLiveMetric(
                        label = "INCLINACIÓN",
                        value = recording.currentLeanDeg?.let { formatLean(it) } ?: "--",
                        accent = RideOrange,
                        modifier = Modifier.weight(1f)
                    )
                    RideLiveMetric(
                        label = "VELOCIDAD",
                        value = recording.currentSpeedKmh?.let { formatSpeed(it) } ?: "--",
                        accent = RideBlue,
                        modifier = Modifier.weight(1f)
                    )
                    RideLiveMetric(
                        label = "MUESTRAS",
                        value = recording.samples.toString(),
                        accent = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            if (recording.active) {
                Button(
                    onClick = onStop,
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFB3261E),
                        contentColor = Color.White
                    )
                ) {
                    Text("DETENER RECORRIDO", fontWeight = FontWeight.ExtraBold, fontSize = 12.sp)
                }
            } else {
                Button(
                    onClick = onStart,
                    enabled = canStart,
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        if (recording.saving) "GUARDANDO..." else "GRABAR RECORRIDO",
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 12.sp
                    )
                }
            }

            if (snapshot.phase == SafetyPhase.STOPPED && !recording.active) {
                Text(
                    text = "Al grabar se activa también el monitor de seguridad.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 10.sp
                )
            }
            if (recording.error != null) {
                Text(
                    text = recording.error.orEmpty(),
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 11.sp
                )
            }
            if (recording.active && snapshot.speedKmh == null) {
                Text(
                    text = "Sin velocidad GPS: la gráfica quedará sin línea azul hasta que haya cobertura.",
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 10.sp
                )
            }
        }
    }
}

@Composable
private fun RideLiveMetric(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                label,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 7.5.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.5.sp,
                maxLines = 1
            )
            Text(
                value,
                color = accent,
                fontSize = 16.sp,
                fontWeight = FontWeight.Black,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun RideMonthSummary(rides: List<RideSummary>) {
    val distance = rides.sumOf { it.distanceM }
    val moving = rides.sumOf { it.movingTimeMs }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    "TOTAL",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.1.sp
                )
                val rideLabel = if (rides.size == 1) "1 ruta" else "${rides.size} rutas"
                Text(
                    "$rideLabel · ${formatDistance(distance)}",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                formatClock(moving),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun RideCard(summary: RideSummary, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    formatRideDate(summary.startedAtWallMs),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.9.sp
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (summary.closedBySos) {
                        Text(
                            "SOS",
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Black
                        )
                    }
                    Text(
                        formatClock(summary.durationMs),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Recorrido",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "${formatDistance(summary.distanceM)} · " +
                            "${formatSpeed(summary.avgSpeedKmh)} media",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp
                    )
                }
                val side = if (summary.maxLeanRightDeg >= summary.maxLeanLeftDeg) "der." else "izq."
                Text(
                    text = "${formatLean(summary.maxLeanDeg)} $side",
                    color = if (side == "der.") RideOrange else RideBlue,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Black
                )
            }
        }
    }
}

@Composable
private fun RideEmptyState() {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                "AÚN NO HAY RECORRIDOS",
                fontSize = 11.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.sp
            )
            Text(
                "Con el WT9011 conectado y calibrado en MOTO, pulsa GRABAR RECORRIDO. " +
                    "Al detenerlo verás aquí el perfil de velocidad e inclinación.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 12.sp,
                lineHeight = 17.sp
            )
        }
    }
}

@Composable
private fun RideDetailScreen(
    summary: RideSummary,
    modifier: Modifier,
    onBack: () -> Unit,
    onShare: () -> Unit,
    onShareMaps: () -> Unit,
    onDelete: () -> Unit
) {
    var confirmDelete by remember { mutableStateOf(false) }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            TextButton(onClick = onBack, contentPadding = PaddingValues(0.dp)) {
                Text("‹ VOLVER A RECORRIDOS", fontSize = 11.sp, fontWeight = FontWeight.Bold)
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    formatRideDate(summary.startedAtWallMs),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp
                )
                Text(
                    "Perfil de inclinación",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold
                )
                Text(
                    formatClock(summary.durationMs),
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Black,
                    letterSpacing = (-0.8).sp
                )
                Text(
                    "${formatDistance(summary.distanceM)} · " +
                        "${formatSpeed(summary.avgSpeedKmh)} media · " +
                        "${formatClock(summary.movingTimeMs)} en movimiento",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp
                )
                if (summary.closedBySos) {
                    Text(
                        "Cerrado automáticamente 30 s después del SOS",
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                RideMetricCard(
                    label = "MÁX. DER.",
                    value = formatLean(summary.maxLeanRightDeg),
                    accent = RideOrange,
                    modifier = Modifier.weight(1f)
                )
                RideMetricCard(
                    label = "MÁX. IZQ.",
                    value = formatLean(summary.maxLeanLeftDeg),
                    accent = RideBlue,
                    modifier = Modifier.weight(1f)
                )
                RideMetricCard(
                    label = "TIEMPO >20°",
                    value = formatClock(summary.timeOver20Ms),
                    accent = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                RideMetricCard(
                    label = "P90",
                    value = formatLean(summary.p90LeanDeg),
                    accent = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        item { RideTimeChartCard(summary) }
        item { RideBalanceCard(summary) }
        item { RideExtraStats(summary) }
        item {
            Button(
                onClick = onShare,
                modifier = Modifier.fillMaxWidth().height(46.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text("COMPARTIR CSV", fontWeight = FontWeight.ExtraBold, fontSize = 12.sp)
            }
        }
        item {
            OutlinedButton(
                onClick = onShareMaps,
                enabled = summary.hasRouteLocations,
                modifier = Modifier.fillMaxWidth().height(46.dp),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(
                    "VER EN GOOGLE MAPS",
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 11.sp
                )
            }
        }
        if (!summary.hasRouteLocations) {
            item {
                Text(
                    "Sin coordenadas GPS de inicio y fin en este recorrido. " +
                        "Los recorridos nuevos las guardan si el GPS esta activo al grabar.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 10.sp,
                    lineHeight = 14.sp
                )
            }
        }
        item {
            OutlinedButton(
                onClick = { confirmDelete = true },
                modifier = Modifier.fillMaxWidth().height(46.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.error
                )
            ) {
                Text("BORRAR RECORRIDO", fontWeight = FontWeight.ExtraBold, fontSize = 12.sp)
            }
        }
        item {
            Text(
                "Datos guardados solo en este teléfono. El perfil cuenta únicamente " +
                    "el tiempo en movimiento (≥3 km/h); las paradas no entran en el mapa.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 10.sp,
                lineHeight = 14.sp
            )
        }
        item { Spacer(Modifier.height(8.dp)) }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Borrar recorrido") },
            text = {
                Text("Se eliminarán el CSV y el resumen de este recorrido. No se puede deshacer.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        onDelete()
                    }
                ) {
                    Text("BORRAR", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("CANCELAR") }
            }
        )
    }
}

@Composable
private fun RideMetricCard(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(11.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp, horizontal = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                label,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 7.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.3.sp,
                maxLines = 1
            )
            Text(
                value,
                color = accent,
                fontSize = 16.sp,
                fontWeight = FontWeight.Black,
                maxLines = 1
            )
        }
    }
}

/**
 * Grafica temporal del recorrido:
 * - eje horizontal: tiempo;
 * - eje vertical: 0 en el centro; el eje X (inclinacion lateral) lleva los
 *   negativos (izquierda) arriba y positivos (derecha) abajo, y el eje Y
 *   (cabeceo/culeo) los positivos (cabeceo) arriba y negativos (culeo) abajo;
 * - linea de inclinacion lateral: bandas 0-15, 15-20, 20-25 y 25-30;
 * - linea de cabeceo (eje Y), discontinua: verde 0-10, amarillo 10-20 y rojo
 *   desde 20;
 * - linea azul fina: velocidad, con una escala derecha autoajustada a la
 *   velocidad maxima y valores intermedios;
 * - pellizco para zoom y arrastre para mover la ventana temporal.
 */
@Composable
private fun TiltLegend(label: String, color: Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Box(
            Modifier
                .width(7.dp)
                .height(7.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(color)
        )
        Text(label, color = RideMuted, fontSize = 7.5.sp)
    }
}

@Composable
private fun RideTimeChartCard(summary: RideSummary) {
    val points = summary.chart
    var viewStartMs by remember(summary.id) { mutableLongStateOf(0L) }
    var viewSpanMs by remember(summary.id) { mutableLongStateOf(0L) }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = RidePanel,
        border = androidx.compose.foundation.BorderStroke(1.dp, RidePanelLine),
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = "Grafica de inclinacion lateral, cabeceo y velocidad. Tiempo " +
                    "en horizontal; inclinacion lateral con negativo arriba y positivo abajo; " +
                    "cabeceo con positivo arriba y negativo abajo; linea azul fina de velocidad " +
                    "con escala ajustable a la derecha."
            }
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "INCLINACIÓN, CABECEO Y VELOCIDAD",
                    color = RideInk,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.9.sp
                )
                Text("tiempo", color = RideMuted, fontSize = 8.sp, fontWeight = FontWeight.Bold)
            }
            Text(
                "0° en el centro · escala ±30° · X: - arriba / + abajo · " +
                    "Y: + arriba / - abajo · línea azul = velocidad (km/h) · " +
                    "línea Y = cabeceo",
                color = RideMuted,
                fontSize = 9.sp
            )
            if (points.size < 2) {
                Text(
                    "Sin datos de evolución en este recorrido.",
                    color = RideOrangeSoft,
                    fontSize = 10.sp
                )
            } else {
                val totalMs = maxOf(summary.durationMs, points.last().elapsedMs, 1L)
                val leanLimit = 30f
                val maxSpeedValue = points.mapNotNull { it.speedKmh }.maxOrNull() ?: 0f
                val speedTicks = speedAxisTicks(maxSpeedValue)
                val speedLimit = speedTicks.first()
                val spanMs = if (viewSpanMs <= 0L) {
                    totalMs
                } else {
                    viewSpanMs.coerceIn(1L, totalMs)
                }
                val startMs = viewStartMs.coerceIn(
                    0L,
                    (totalMs - spanMs).coerceAtLeast(0L)
                )
                LaunchedEffect(summary.id, totalMs) {
                    if (viewSpanMs <= 0L || viewSpanMs > totalMs) {
                        viewStartMs = 0L
                        viewSpanMs = totalMs
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Pellizca y arrastra con los dedos",
                        color = RideDim,
                        fontSize = 8.sp
                    )
                    if (spanMs < totalMs) {
                        TextButton(
                            onClick = {
                                viewStartMs = 0L
                                viewSpanMs = totalMs
                            },
                            contentPadding = PaddingValues(horizontal = 3.dp, vertical = 0.dp)
                        ) {
                            Text(
                                "VER TODO",
                                color = RideOrangeSoft,
                                fontSize = 8.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().height(170.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier.width(58.dp).fillMaxHeight(),
                        verticalArrangement = Arrangement.SpaceBetween,
                        horizontalAlignment = Alignment.Start
                    ) {
                        Text(
                            "-${leanLimit.toInt()}° IZQ.",
                            color = TiltZoneRed,
                            fontSize = 8.sp,
                            lineHeight = 10.sp,
                            maxLines = 1
                        )
                        Text("0°", color = RideMuted, fontSize = 8.sp)
                        Text(
                            "+${leanLimit.toInt()}° DER.",
                            color = TiltZoneRed,
                            fontSize = 8.sp,
                            lineHeight = 10.sp,
                            maxLines = 1
                        )
                    }
                    Canvas(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(horizontal = 2.dp)
                            .pointerInput(summary.id, totalMs) {
                                fun currentSpan(): Long =
                                    if (viewSpanMs <= 0L) totalMs else viewSpanMs

                                fun minimumSpan(): Float =
                                    max(10_000L, totalMs / 20)
                                        .coerceAtMost(totalMs)
                                        .toFloat()

                                fun applyPan(dx: Float) {
                                    val span = currentSpan()
                                    val maxStart = (totalMs - span).coerceAtLeast(0L)
                                    val delta = (-dx / size.width.coerceAtLeast(1).toFloat()) * span
                                    viewStartMs = (viewStartMs + delta).toLong()
                                        .coerceIn(0L, maxStart)
                                }

                                fun applyZoomPan(
                                    centroidX: Float,
                                    panX: Float,
                                    zoomChange: Float
                                ) {
                                    val width = size.width.coerceAtLeast(1).toFloat()
                                    val span = currentSpan()
                                    val newSpan = (span / zoomChange)
                                        .coerceIn(minimumSpan(), totalMs.toFloat())
                                    val focal = (centroidX / width).coerceIn(0f, 1f)
                                    val focalTime = viewStartMs.toFloat() + focal * span
                                    val newStart = focalTime - focal * newSpan -
                                        (panX / width) * newSpan
                                    viewStartMs = newStart.toLong().coerceIn(
                                        0L,
                                        (totalMs - newSpan.toLong()).coerceAtLeast(0L)
                                    )
                                    viewSpanMs = newSpan.toLong()
                                }

                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    var mode = 0 // 0 sin decidir, 1 horizontal, 2 vertical, 3 zoom
                                    var accumulatedX = 0f
                                    var accumulatedY = 0f
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val pressed = event.changes.count { it.pressed }
                                        if (pressed == 0) {
                                            break
                                        }
                                        if (pressed >= 2) {
                                            mode = 3
                                            val zoomChange = event.calculateZoom()
                                            val panChange = event.calculatePan()
                                            val centroid = event.calculateCentroid(
                                                useCurrent = true
                                            )
                                            applyZoomPan(
                                                centroidX = centroid.x,
                                                panX = panChange.x,
                                                zoomChange = zoomChange
                                            )
                                            event.changes.forEach { it.consume() }
                                            continue
                                        }
                                        val change = event.changes
                                            .firstOrNull { it.pressed } ?: break
                                        if (mode == 3) {
                                            // Tras un pellizco, el dedo que queda no
                                            // debe provocar un salto de la ventana.
                                            change.consume()
                                            continue
                                        }
                                        val delta = change.positionChange()
                                        if (mode == 0) {
                                            accumulatedX += delta.x
                                            accumulatedY += delta.y
                                            if (abs(accumulatedX) > viewConfiguration.touchSlop ||
                                                abs(accumulatedY) > viewConfiguration.touchSlop
                                            ) {
                                                mode = if (abs(accumulatedX) > abs(accumulatedY)) {
                                                    1
                                                } else {
                                                    2
                                                }
                                            } else {
                                                continue
                                            }
                                        }
                                        if (mode == 1) {
                                            applyPan(delta.x)
                                            change.consume()
                                        }
                                        // mode == 2: no consumir; el LazyColumn
                                        // sigue haciendo el scroll vertical.
                                    }
                                }
                            }
                    ) {
                        val pad = 4.dp.toPx()
                        val left = pad
                        val right = size.width - pad
                        val top = pad
                        val bottom = size.height - pad
                        val center = (top + bottom) / 2f
                        val plotW = right - left
                        val plotH = bottom - top

                        fun xFor(elapsedMs: Long): Float {
                            val fraction = (elapsedMs - startMs).toDouble() /
                                spanMs.toDouble()
                            return left + fraction.toFloat() * plotW
                        }

                        fun yLean(lean: Float): Float =
                            center + (lean / leanLimit) * (plotH / 2f)

                        fun yPitch(pitch: Float): Float =
                            center - (pitch / leanLimit) * (plotH / 2f)

                        fun ySpeed(speed: Float): Float {
                            val fraction = (speed / speedLimit).coerceIn(0f, 1f)
                            return bottom - fraction * plotH
                        }

                        drawLine(
                            color = RideMuted.copy(alpha = 0.55f),
                            start = Offset(left, center),
                            end = Offset(right, center),
                            strokeWidth = 1.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))
                        )

                        val leanPath = Path()
                        points.forEachIndexed { index, point ->
                            val x = xFor(point.elapsedMs)
                            val y = yLean(point.leanDeg)
                            if (index == 0) leanPath.moveTo(x, y) else leanPath.lineTo(x, y)
                        }
                        fun drawLeanBand(
                            bandTop: Float,
                            bandBottom: Float,
                            color: Color
                        ) {
                            val topClip = bandTop.coerceIn(top, bottom)
                            val bottomClip = bandBottom.coerceIn(top, bottom)
                            if (bottomClip <= topClip) return
                            clipRect(
                                left = left,
                                top = topClip,
                                right = right,
                                bottom = bottomClip
                            ) {
                                drawPath(
                                    path = leanPath,
                                    color = color,
                                    style = Stroke(
                                        width = 2.dp.toPx(),
                                        cap = StrokeCap.Round
                                    )
                                )
                            }
                        }
                        val yMinus25 = yLean(-25f)
                        val yMinus20 = yLean(-20f)
                        val yMinus15 = yLean(-15f)
                        val yPlus15 = yLean(15f)
                        val yPlus20 = yLean(20f)
                        val yPlus25 = yLean(25f)
                        // Eje X: negativo (izquierda) arriba y positivo (derecha) abajo.
                        drawLeanBand(top, yMinus25, TiltZoneRed)
                        drawLeanBand(yMinus25, yMinus20, TiltZoneOrange)
                        drawLeanBand(yMinus20, yMinus15, TiltZoneYellow)
                        drawLeanBand(yMinus15, center, StrongGreen)
                        drawLeanBand(center, yPlus15, StrongGreen)
                        drawLeanBand(yPlus15, yPlus20, TiltZoneYellow)
                        drawLeanBand(yPlus20, yPlus25, TiltZoneOrange)
                        drawLeanBand(yPlus25, bottom, TiltZoneRed)

                        val pitchPath = Path()
                        var pitchStarted = false
                        points.forEach { point ->
                            val pitch = point.pitchDeg
                            if (pitch == null || !pitch.isFinite()) {
                                pitchStarted = false
                                return@forEach
                            }
                            val x = xFor(point.elapsedMs)
                            val y = yPitch(pitch)
                            if (!pitchStarted) {
                                pitchPath.moveTo(x, y)
                                pitchStarted = true
                            } else {
                                pitchPath.lineTo(x, y)
                            }
                        }
                        fun drawPitchBand(
                            bandTop: Float,
                            bandBottom: Float,
                            color: Color
                        ) {
                            val topClip = bandTop.coerceIn(top, bottom)
                            val bottomClip = bandBottom.coerceIn(top, bottom)
                            if (bottomClip <= topClip) return
                            clipRect(
                                left = left,
                                top = topClip,
                                right = right,
                                bottom = bottomClip
                            ) {
                                drawPath(
                                    path = pitchPath,
                                    color = color,
                                    style = Stroke(
                                        width = 1.6.dp.toPx(),
                                        cap = StrokeCap.Butt,
                                        pathEffect = PathEffect.dashPathEffect(
                                            floatArrayOf(6.dp.toPx(), 4.dp.toPx()),
                                            0f
                                        )
                                    )
                                )
                            }
                        }
                        // Eje Y: positivo (cabeceo) arriba y negativo (culeo) abajo.
                        val yPitchMinus20 = yPitch(-20f)
                        val yPitchMinus10 = yPitch(-10f)
                        val yPitchPlus10 = yPitch(10f)
                        val yPitchPlus20 = yPitch(20f)
                        drawPitchBand(top, yPitchPlus20, TiltZoneRed)
                        drawPitchBand(yPitchPlus20, yPitchPlus10, TiltZoneYellow)
                        drawPitchBand(yPitchPlus10, yPitchMinus10, StrongGreen)
                        drawPitchBand(yPitchMinus10, yPitchMinus20, TiltZoneYellow)
                        drawPitchBand(yPitchMinus20, bottom, TiltZoneRed)

                        var previousSpeed: Offset? = null
                        points.forEach { point ->
                            val speed = point.speedKmh
                            if (speed == null || !speed.isFinite()) {
                                previousSpeed = null
                                return@forEach
                            }
                            val current = Offset(
                                xFor(point.elapsedMs),
                                ySpeed(speed)
                            )
                            val previous = previousSpeed
                            if (previous != null) {
                                val minX = minOf(previous.x, current.x)
                                val maxX = maxOf(previous.x, current.x)
                                if (maxX >= left && minX <= right) {
                                    drawLine(
                                        color = RideBlue,
                                        start = previous,
                                        end = current,
                                        strokeWidth = 1.25.dp.toPx(),
                                        cap = StrokeCap.Round
                                    )
                                }
                            }
                            previousSpeed = current
                        }
                    }
                    Column(
                        modifier = Modifier
                            .width(38.dp)
                            .fillMaxHeight()
                            .padding(vertical = 2.dp),
                        horizontalAlignment = Alignment.End,
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        speedTicks.forEach { tick ->
                            Text(
                                tick.toInt().toString(),
                                color = RideMuted,
                                fontSize = 7.5.sp,
                                lineHeight = 8.sp
                            )
                        }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth()) {
                    Spacer(Modifier.width(58.dp))
                    Row(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        for (index in 0..4) {
                            Text(
                                formatChartTime(startMs + spanMs * index / 4, spanMs),
                                color = RideMuted,
                                fontSize = 8.sp
                            )
                        }
                    }
                    Spacer(Modifier.width(38.dp))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "X - arriba · Y + arriba",
                        color = RideMuted,
                        fontSize = 8.sp
                    )
                    Text(
                        "VELOCIDAD · LÍNEA AZUL",
                        color = RideBlue,
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TiltLegend("0-15", StrongGreen)
                    TiltLegend("15-20", TiltZoneYellow)
                    TiltLegend("20-25", TiltZoneOrange)
                    TiltLegend("25-30", TiltZoneRed)
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "CABECEO EJE Y",
                        color = RideMuted,
                        fontSize = 7.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    TiltLegend("0-10", StrongGreen)
                    TiltLegend("10-20", TiltZoneYellow)
                    TiltLegend("20+", TiltZoneRed)
                }
            }
        }
    }
}

@Composable
private fun RideBalanceCard(summary: RideSummary) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    "EQUILIBRIO",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 1.sp
                )
                Text(
                    "${summary.leftPercent} / ${summary.rightPercent}",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            if (summary.totalLeanTimeMs <= 0L) {
                Text(
                    "Sin tiempo inclinado suficiente.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 11.sp
                )
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .clip(RoundedCornerShape(5.dp))
                ) {
                    Box(
                        Modifier
                            .weight(summary.leftPercent.coerceAtLeast(1).toFloat())
                            .fillMaxSize()
                            .background(
                                Brush.horizontalGradient(listOf(Color(0xFF2E9CC4), RideBlue))
                            )
                    )
                    Box(
                        Modifier
                            .weight(summary.rightPercent.coerceAtLeast(1).toFloat())
                            .fillMaxSize()
                            .background(
                                Brush.horizontalGradient(listOf(RideOrange, RideOrangeSoft))
                            )
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "${summary.leftPercent}% IZQ.",
                        color = RideBlue,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "${summary.rightPercent}% DER.",
                        color = RideOrange,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

@Composable
private fun RideExtraStats(summary: RideSummary) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                "DATOS DEL RECORRIDO",
                fontSize = 10.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 1.sp
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            RideStatRow("Velocidad máxima", formatSpeed(summary.maxSpeedKmh))
            RideStatRow("Tiempo >30°", formatClock(summary.timeOver30Ms))
            RideStatRow("Muestras (2 Hz)", summary.sampleCount.toString())
            RideStatRow("Huecos del sensor", summary.gaps.toString())
            RideStatRow("Distancia", formatDistance(summary.distanceM))
        }
    }
}

@Composable
private fun RideStatRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            label,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 11.sp
        )
        Text(value, fontSize = 11.sp, fontWeight = FontWeight.Bold)
    }
}

private fun formatChartTime(ms: Long, totalMs: Long): String {
    val clamped = ms.coerceAtLeast(0L)
    if (clamped == 0L) return "0"
    return if (totalMs < 10 * 60_000L) {
        val seconds = clamped / 1_000L
        String.format(Locale.US, "%d:%02d", seconds / 60L, seconds % 60L)
    } else {
        "${clamped / 60_000L} min"
    }
}

private fun formatClock(ms: Long): String {
    val total = (ms.coerceAtLeast(0L) / 1_000L)
    val hours = total / 3_600L
    val minutes = (total % 3_600L) / 60L
    val seconds = total % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

private fun formatDistance(meters: Double): String =
    String.format(Locale.US, "%.1f km", meters / 1_000.0)

private fun formatSpeed(kmh: Float): String =
    if (kmh.isFinite()) String.format(Locale.US, "%.0f km/h", kmh) else "--"

/**
 * Escala derecha de velocidad: cinco marcas (0, tres intermedias y el techo)
 * con un paso "redondo" que se ajusta automaticamente a la velocidad maxima.
 * Nunca baja de 20 km/h de techo para que una moto lenta no quede pegada al
 * borde superior.
 */
internal fun speedAxisTicks(maxSpeedKmh: Float): List<Float> {
    val safeMax = if (maxSpeedKmh.isFinite()) maxSpeedKmh.coerceAtLeast(0f) else 0f
    val rawStep = max(safeMax / 4f, 5f)
    var magnitude = 1f
    while (magnitude * 10f <= rawStep) magnitude *= 10f
    while (magnitude > rawStep) magnitude /= 10f
    val normalized = rawStep / magnitude
    val nice = when {
        normalized <= 1f -> 1f
        normalized <= 1.5f -> 1.5f
        normalized <= 2f -> 2f
        normalized <= 2.5f -> 2.5f
        normalized <= 4f -> 4f
        normalized <= 5f -> 5f
        else -> 10f
    }
    val step = nice * magnitude
    return (4 downTo 0).map { it * step }
}

private fun formatLean(deg: Float): String =
    if (deg.isFinite()) String.format(Locale.US, "%.0f°", deg) else "--"

private fun formatRideDate(wallMs: Long): String {
    val now = Calendar.getInstance()
    val date = Calendar.getInstance().apply { timeInMillis = wallMs }
    val sameDay = now.get(Calendar.YEAR) == date.get(Calendar.YEAR) &&
        now.get(Calendar.DAY_OF_YEAR) == date.get(Calendar.DAY_OF_YEAR)
    val yesterday = Calendar.getInstance().apply {
        add(Calendar.DAY_OF_YEAR, -1)
    }
    val isYesterday = yesterday.get(Calendar.YEAR) == date.get(Calendar.YEAR) &&
        yesterday.get(Calendar.DAY_OF_YEAR) == date.get(Calendar.DAY_OF_YEAR)
    val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(wallMs))
    return when {
        sameDay -> "HOY · $time"
        isYesterday -> "AYER · $time"
        else -> SimpleDateFormat("d MMM · HH:mm", Locale.getDefault()).format(Date(wallMs))
    }
}
