package com.intercom.segluky

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedWriter
import java.io.FileWriter

/** Estado que pinta el boton de la portada y la pantalla de recorridos. */
data class RideRecordingState(
    val active: Boolean = false,
    val saving: Boolean = false,
    val startedAtElapsedMs: Long? = null,
    val startedAtWallMs: Long? = null,
    val elapsedMs: Long = 0L,
    val samples: Long = 0L,
    val currentLeanDeg: Float? = null,
    val currentSpeedKmh: Float? = null,
    val lastRideId: String? = null,
    val error: String? = null
)

/**
 * Graba un recorrido mientras el servicio de seguridad esta vivo.
 *
 * El WT9011 entrega a 50 Hz; el acumulador lo reduce a 2 Hz y este objeto escribe
 * una fila de CSV por bloque. El resumen JSON se cierra al pulsar DETENER o al
 * parar el monitor. No hay nube, ni cuentas, ni envio automatico de nada.
 */
object RideRecorder {

    private const val FLUSH_INTERVAL_MS = 5_000L

    private val _state = MutableStateFlow(RideRecordingState())
    val state: StateFlow<RideRecordingState> = _state.asStateFlow()

    private var session: Session? = null

    val isRecording: Boolean get() = session != null

    private data class Session(
        val files: RideSessionFiles,
        val repository: RideRepository,
        val startedAtWallMs: Long,
        val startedAtElapsedMs: Long,
        val writer: BufferedWriter,
        val accumulator: RideProfileAccumulator,
        var lastFlushElapsedMs: Long
    )

    /** Abre el CSV y deja el grabador listo. Devuelve false si no puede escribir. */
    fun start(context: Context): Boolean {
        if (session != null) return false
        val repository = RideRepository(context)
        val files = repository.newSession()
        val writer = runCatching {
            BufferedWriter(FileWriter(files.partCsv, false))
        }.getOrNull() ?: return false
        val startedAtWallMs = System.currentTimeMillis()
        val startedAtElapsedMs = SystemClock.elapsedRealtime()
        val headerWritten = runCatching {
            writer.write(RideCsv.HEADER)
            writer.newLine()
            writer.flush()
        }.isSuccess
        if (!headerWritten) {
            runCatching { writer.close() }
            runCatching { files.partCsv.delete() }
            return false
        }
        val accumulator = RideProfileAccumulator(
            id = files.id,
            startedAtWallMs = startedAtWallMs,
            startedAtElapsedMs = startedAtElapsedMs,
            onBucket = ::onBucket
        )
        session = Session(
            files = files,
            repository = repository,
            startedAtWallMs = startedAtWallMs,
            startedAtElapsedMs = startedAtElapsedMs,
            writer = writer,
            accumulator = accumulator,
            lastFlushElapsedMs = startedAtElapsedMs
        )
        _state.value = RideRecordingState(
            active = true,
            startedAtElapsedMs = startedAtElapsedMs,
            startedAtWallMs = startedAtWallMs
        )
        return true
    }

    /** Muestra del WT9011 ya relativa a la calibracion: lateral y cabeceo. */
    fun onLean(timestampMs: Long, leanDeg: Float, pitchDeg: Float? = null) {
        session?.accumulator?.onLean(timestampMs, leanDeg, pitchDeg)
    }

    /** Velocidad GPS en km/h. */
    fun onSpeed(timestampMs: Long, speedKmh: Float) {
        session?.accumulator?.onSpeed(timestampMs, speedKmh)
    }

    /** Distancia entre dos fixes GPS validos, en metros. */
    fun onDistance(deltaMeters: Double) {
        session?.accumulator?.onDistance(deltaMeters)
    }

    /** Coordenada GPS valida para guardar el inicio y el fin del recorrido. */
    fun onLocation(latitude: Double, longitude: Double) {
        session?.accumulator?.onLocation(latitude, longitude)
    }

    /** Cierra el CSV y guarda el resumen JSON. Se puede llamar dos veces. */
    fun stop(closedBySos: Boolean = false) {
        val current = session ?: return
        val endedAtWallMs = System.currentTimeMillis()
        val nowElapsedMs = SystemClock.elapsedRealtime()
        // El ultimo bloque se cierra dentro de finish() y pasa por onBucket:
        // la sesion sigue viva hasta que termine para no perder esa fila.
        val summary = runCatching {
            current.accumulator.finish(endedAtWallMs, nowElapsedMs, closedBySos)
        }.getOrNull()
        session = null
        val writeFailed = runCatching {
            current.writer.flush()
            current.writer.close()
        }.isFailure

        if (summary == null || summary.sampleCount <= 0) {
            runCatching { current.files.partCsv.delete() }
            _state.value = RideRecordingState(
                active = false,
                lastRideId = null,
                error = if (summary == null) {
                    "No se pudo cerrar el recorrido."
                } else {
                    "El recorrido se cerro sin muestras del sensor."
                }
            )
            return
        }

        val csv = runCatching {
            if (current.files.partCsv.renameTo(current.files.csv)) {
                true
            } else {
                current.files.partCsv.copyTo(current.files.csv, overwrite = true)
                current.files.partCsv.delete()
                true
            }
        }.getOrDefault(false)
        val saved = csv && !writeFailed && current.repository.saveSummary(summary)
        _state.value = RideRecordingState(
            active = false,
            lastRideId = current.files.id,
            error = if (saved) null else "El recorrido no se pudo guardar."
        )
    }

    private fun onBucket(bucket: RideBucket) {
        val current = session ?: return
        runCatching {
            current.writer.write(RideCsv.row(bucket))
            current.writer.newLine()
            val now = SystemClock.elapsedRealtime()
            if (now - current.lastFlushElapsedMs >= FLUSH_INTERVAL_MS) {
                current.writer.flush()
                current.lastFlushElapsedMs = now
            }
        }.onFailure {
            _state.value = _state.value.copy(error = "No se pudo escribir el CSV.")
        }
        _state.value = _state.value.copy(
            elapsedMs = (SystemClock.elapsedRealtime() - current.startedAtElapsedMs)
                .coerceAtLeast(0L),
            samples = _state.value.samples + 1,
            currentLeanDeg = bucket.leanDeg,
            currentSpeedKmh = bucket.speedKmh
        )
    }
}
