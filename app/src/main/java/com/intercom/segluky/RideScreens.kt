package com.intercom.segluky

import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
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

private val RidePanel = Color(0xFF12100E)
private val RidePanelLine = Color(0xFF2A2420)
private val RideInk = Color(0xFFF4F1EA)
private val RideMuted = Color(0xFF9B9389)
private val RideDim = Color(0xFF756D64)
private val RideOrange = Color(0xFFFF7A1A)
private val RideOrangeSoft = Color(0xFFFFB067)
private val RideBlue = Color(0xFF4FC3F7)
private val RideCellBase = Color(0xFF2A2118)
private val RideCellEmpty = Color(0xFF1A1714)

/**
 * Boton pequeno encima de TEMP. Solo se compone cuando el WT9011 esta conectado
 * y calibrado en MOTO; abre el historial y muestra si hay una grabacion activa.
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
    val label = if (active) "GRABANDO · ${formatClock(elapsed)}" else "RECORRIDO"
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(28.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(container)
            .clickable(onClick = onClick)
            .semantics {
                contentDescription = if (active) {
                    "Recorrido en curso; abrir recorridos"
                } else {
                    "Abrir recorridos"
                }
                role = Role.Button
            },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = content,
            fontSize = 9.sp,
            lineHeight = 10.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 0.55.sp,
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
                    "WT9011 listo · GPS sin velocidad; el mapa de calor quedará vacío."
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
                    text = "Sin velocidad GPS: el mapa de calor quedará vacío hasta que haya cobertura.",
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
                Text(
                    formatClock(summary.durationMs),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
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
        item { RideHeatmapCard(summary) }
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
 * Mapa de calor A: velocidad en horizontal, inclinacion en vertical y tiempo
 * como color. Panel oscuro fijo para que el instrumento se lea igual con tema
 * claro u oscuro.
 */
@Composable
private fun RideHeatmapCard(summary: RideSummary) {
    val maxSeconds = summary.heatmap.maxOrNull() ?: 0f
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = RidePanel,
        border = androidx.compose.foundation.BorderStroke(1.dp, RidePanelLine),
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription = "Mapa de calor de inclinación por velocidad. " +
                    "Máxima inclinación a la derecha ${formatLean(summary.maxLeanRightDeg)}, " +
                    "a la izquierda ${formatLean(summary.maxLeanLeftDeg)}."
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
                    "PERFIL VELOCIDAD / INCLINACIÓN",
                    color = RideInk,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.9.sp
                )
                Text(
                    "tiempo",
                    color = RideMuted,
                    fontSize = 8.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                "Tiempo en cada zona · solo movimiento",
                color = RideMuted,
                fontSize = 9.sp
            )
            if (summary.movingTimeMs <= 0L) {
                Text(
                    "Sin datos de velocidad. Comprueba el GPS y vuelve a grabar.",
                    color = RideOrangeSoft,
                    fontSize = 10.sp
                )
            }
            HeatmapGrid(summary.heatmap, maxSeconds)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("menos", color = RideDim, fontSize = 8.sp)
                Box(
                    modifier = Modifier
                        .width(70.dp)
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(Brush.horizontalGradient(listOf(RideCellBase, RideOrange)))
                )
                Text("más tiempo", color = RideDim, fontSize = 8.sp)
            }
        }
    }
}

@Composable
private fun HeatmapGrid(heatmap: List<Float>, maxSeconds: Float) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.width(30.dp)) {
            for (row in RideHeatmap.LEAN_BINS - 1 downTo 0) {
                Box(
                    modifier = Modifier.fillMaxWidth().height(22.dp),
                    contentAlignment = Alignment.CenterEnd
                ) {
                    if (row == 5 || row == 3 || row == 1 || row == 0) {
                        Text(
                            RideHeatmap.leanLabel(row),
                            color = RideMuted,
                            fontSize = 8.sp,
                            textAlign = TextAlign.End
                        )
                    }
                }
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            for (row in RideHeatmap.LEAN_BINS - 1 downTo 0) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    for (column in 0 until RideHeatmap.SPEED_BINS) {
                        val index = row * RideHeatmap.SPEED_BINS + column
                        val seconds = heatmap.getOrElse(index) { 0f }
                        val intensity = if (maxSeconds <= 0f) 0f
                        else (seconds / maxSeconds).coerceIn(0f, 1f)
                        val color = if (seconds <= 0f) RideCellEmpty else {
                            lerp(RideCellBase, RideOrange, 0.10f + 0.90f * intensity)
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(22.dp)
                                .padding(1.dp)
                        ) {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(color)
                            )
                        }
                    }
                }
            }
            Row(modifier = Modifier.fillMaxWidth()) {
                for (column in 0 until RideHeatmap.SPEED_BINS) {
                    Text(
                        RideHeatmap.speedLabel(column),
                        modifier = Modifier.weight(1f),
                        color = RideMuted,
                        fontSize = 8.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
            Text(
                "km/h",
                modifier = Modifier.fillMaxWidth(),
                color = RideDim,
                fontSize = 8.sp,
                textAlign = TextAlign.End
            )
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
