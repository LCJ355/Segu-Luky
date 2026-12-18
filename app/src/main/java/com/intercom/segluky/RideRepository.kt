package com.intercom.segluky

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Archivos de una grabacion. El CSV se escribe como .part hasta cerrar la sesion. */
data class RideSessionFiles(
    val id: String,
    val partCsv: File,
    val csv: File,
    val json: File
)

/**
 * Guarda los recorridos en la carpeta privada de la app. El resumen JSON alimenta
 * el historial y el CSV se puede compartir sin exponer ningun servidor.
 */
class RideRepository(context: Context) {

    private val appContext = context.applicationContext

    fun directory(): File {
        val base = appContext.getExternalFilesDir(null) ?: appContext.filesDir
        val dir = File(base, DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun newSession(): RideSessionFiles {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
        val id = "${PREFIX}$stamp"
        return RideSessionFiles(
            id = id,
            partCsv = File(directory(), "$id.csv.part"),
            csv = File(directory(), "$id.csv"),
            json = File(directory(), "$id.json")
        )
    }

    fun csvFile(id: String): File = File(directory(), "$id.csv")
    fun jsonFile(id: String): File = File(directory(), "$id.json")
    fun partFile(id: String): File = File(directory(), "$id.csv.part")

    fun saveSummary(summary: RideSummary): Boolean {
        val target = jsonFile(summary.id)
        val temp = File(target.parentFile, "${target.name}.tmp")
        return runCatching {
            temp.writeText(RideSummaryJson.encode(summary), Charsets.UTF_8)
            if (target.exists()) target.delete()
            temp.renameTo(target)
        }.getOrDefault(false)
    }

    fun list(): List<RideSummary> {
        cleanupOrphans()
        val dir = directory()
        return dir.listFiles()
            ?.asSequence()
            ?.filter { it.isFile && it.name.endsWith(".json") && !it.name.endsWith(".tmp") }
            ?.mapNotNull { file ->
                runCatching { RideSummaryJson.decode(file.readText(Charsets.UTF_8)) }.getOrNull()
            }
            ?.sortedByDescending { it.startedAtWallMs }
            ?.toList()
            .orEmpty()
    }

    fun load(id: String): RideSummary? =
        runCatching { RideSummaryJson.decode(jsonFile(id).readText(Charsets.UTF_8)) }.getOrNull()

    fun delete(id: String): Boolean {
        val csv = csvFile(id).delete()
        val json = jsonFile(id).delete()
        val part = partFile(id).delete()
        return csv || json || part
    }

    /**
     * Borra todos los recorridos cerrados. No toca un .part: si hay una
     * grabacion en curso, debe seguir escribiendo hasta que el usuario la pare.
     */
    fun deleteAll(): Int {
        val dir = directory()
        var deleted = 0
        dir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val name = file.name
            val completed = name.endsWith(".csv") ||
                (name.endsWith(".json") && !name.endsWith(".json.tmp"))
            if (completed && file.delete()) deleted++
        }
        return deleted
    }

    /**
     * Borra restos de una grabacion que no llego a cerrarse. No toca archivos
     * recientes: una grabacion en curso mantiene su .part con fecha de ahora.
     */
    private fun cleanupOrphans() {
        val dir = directory()
        val cutoff = System.currentTimeMillis() - ORPHAN_MAX_AGE_MS
        dir.listFiles()?.forEach { file ->
            if (!file.isFile || file.lastModified() >= cutoff) return@forEach
            val name = file.name
            if (name.endsWith(".csv.part")) {
                file.delete()
            } else if (name.endsWith(".csv") && !jsonFile(name.removeSuffix(".csv")).exists()) {
                file.delete()
            } else if (name.endsWith(".json.tmp")) {
                file.delete()
            }
        }
    }

    fun share(id: String): Boolean {
        val file = csvFile(id).takeIf { it.isFile } ?: return false
        val uri: Uri = runCatching {
            FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", file)
        }.getOrNull() ?: return false
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            putExtra(Intent.EXTRA_TEXT, "Recorrido Segu-Luky: ${file.name}")
            clipData = ClipData.newUri(appContext.contentResolver, file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooser = Intent.createChooser(intent, "Compartir recorrido").apply {
            // El Intent.createChooser no hereda los flags del intent interno:
            // desde el contexto de la app hay que poner NEW_TASK en el propio
            // selector o Android rechaza abrir el dialogo de compartir.
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return runCatching {
            appContext.startActivity(chooser)
            true
        }.getOrDefault(false)
    }

    /**
     * Abre en Google Maps la ruta entre el inicio y el fin guardados. Solo
     * funciona si el recorrido tiene esas dos coordenadas GPS.
     */
    fun openRouteInGoogleMaps(summary: RideSummary): Boolean {
        val start = summary.startLocation?.takeIf { it.isValid } ?: return false
        val end = summary.endLocation?.takeIf { it.isValid } ?: return false
        val intent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse(RideMaps.routeUrl(start, end))
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            appContext.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    companion object {
        private const val DIR_NAME = "recorridos"
        private const val PREFIX = "segu_recorrido_"
        private const val ORPHAN_MAX_AGE_MS = 12 * 60 * 60 * 1000L
    }
}
