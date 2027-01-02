package org.jellyfin.mobile.kinolel

import android.content.Context
import android.graphics.Rect
import android.net.Uri
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jellyfin.mobile.app.ApiClientController
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.data.dao.DownloadDao
import org.jellyfin.mobile.data.entity.DownloadEntity
import org.jellyfin.mobile.data.entity.DownloadFileEntity
import org.jellyfin.mobile.downloads.DownloadFileType
import org.jellyfin.mobile.downloads.DownloadMethod
import org.jellyfin.mobile.downloads.DownloadStatus
import org.jellyfin.mobile.player.source.JellyfinMediaSource
import org.jellyfin.mobile.player.source.LocalJellyfinMediaSource
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.trickplayApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.TrickplayInfoDto
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Vorschaubilder eines Titels (Jellyfin: Trickplay). Der Server liefert sie als Tafeln mit je z. B. 10 × 10 Bildern;
 * sie liegen als Dateien in [ordner].
 */
class Bildtafeln(val info: TrickplayInfoDto, val itemId: UUID, val quelle: UUID, val ordner: File) {
    private val jeTafel = info.tileWidth * info.tileHeight

    val anzahl: Int = (info.thumbnailCount + jeTafel - 1) / jeTafel

    fun datei(tafel: Int) = File(ordner, "${info.width}-$tafel.jpg")

    /** Nummer des Bildes zu einer Stelle im Film */
    fun bildBei(stelleMs: Long): Int = (stelleMs / info.interval).toInt().coerceIn(0, maxOf(0, info.thumbnailCount - 1))

    fun tafelVon(bild: Int): Int = bild / jeTafel

    /** Lage des Bildes auf seiner Tafel */
    fun ausschnitt(bild: Int): Rect {
        val x = bild % jeTafel % info.tileWidth * info.width
        val y = bild % jeTafel / info.tileWidth * info.height
        return Rect(x, y, x + info.width, y + info.height)
    }
}

/**
 * KinoLel (Lel 02.01.2027): Vorschaubilder beim Ziehen der Zeitleiste „wie wenn ich mit der Maus am PC … hovere“.
 *  - Vom Server abgespielt: Tafeln beim Ziehen laden und im Zwischenspeicher behalten (jede nur einmal)
 *  - Downloads: Tafeln liegen beim Film, damit sie auch ohne Internet da sind; für ältere Downloads werden sie nachgeladen
 */
object Vorschaubilder : KoinComponent {
    private const val ORDNER = "vorschau"
    private const val ANGABEN = "angaben.json"
    private const val FERTIG = "fertig"
    private const val ARBEIT = "kinolel-vorschaubilder"
    private const val FILME_IM_ZWISCHENSPEICHER = 12

    /** Angaben des Servers zu genau dieser Datei */
    fun angaben(item: BaseItemDto?, quelle: String?): TrickplayInfoDto? {
        val alle = item?.trickplay ?: return null
        val id = quelle?.toUUIDOrNull() ?: return null
        return alle.entries.firstOrNull { it.key.toUUIDOrNull() == id }?.value?.values?.firstOrNull()
    }

    /** Für den Player; null = der Server hat (noch) keine Bilder zu diesem Titel */
    suspend fun oeffnen(context: Context, quelle: JellyfinMediaSource): Bildtafeln? = withContext(Dispatchers.IO) {
        val quelleId = quelle.id.toUUIDOrNull() ?: return@withContext null
        val beimDownload = (quelle as? LocalJellyfinMediaSource)?.let { ordnerBeimFilm(it.remoteFileUri) }
        if (beimDownload != null) {
            val info = gemerkt(beimDownload) ?: vomServer(get(), quelle.itemId, quelle.id) ?: return@withContext null
            merke(beimDownload, info)
            return@withContext Bildtafeln(info, quelle.itemId, quelleId, beimDownload)
        }
        val info = angaben(quelle.item, quelle.id) ?: return@withContext null
        val alle = File(context.cacheDir, ORDNER)
        val ordner = File(alle, quelleId.toString())
        // Auf dem Server neu erzeugt (z. B. Datei ersetzt): alte Bilder passen nicht mehr
        if (gemerkt(ordner) != info) ordner.deleteRecursively()
        merke(ordner, info)
        ordner.setLastModified(System.currentTimeMillis())
        alle.listFiles()?.sortedByDescending { it.lastModified() }?.drop(FILME_IM_ZWISCHENSPEICHER)?.forEach { it.deleteRecursively() }
        Bildtafeln(info, quelle.itemId, quelleId, ordner)
    }

    /** Eine Tafel laden; true = liegt jetzt da */
    suspend fun lade(tafeln: Bildtafeln, tafel: Int, api: ApiClient = get()): Boolean = withContext(Dispatchers.IO) {
        val ziel = tafeln.datei(tafel)
        if (ziel.length() > 0) return@withContext true
        val anfrage = Request.Builder()
            .url(
                api.trickplayApi.getTrickplayTileImageUrl(
                    itemId = tafeln.itemId,
                    width = tafeln.info.width,
                    index = tafel,
                    mediaSourceId = tafeln.quelle,
                ),
            )
            .header(
                "Authorization",
                AuthorizationHeaderBuilder.buildHeader(
                    clientName = api.clientInfo.name,
                    clientVersion = api.clientInfo.version,
                    deviceId = api.deviceInfo.id,
                    deviceName = api.deviceInfo.name,
                    accessToken = api.accessToken,
                ),
            )
            .build()
        try {
            val teil = File.createTempFile("tafel", ".teil", tafeln.ordner)
            try {
                val da = get<OkHttpClient>().newCall(anfrage).execute().use { antwort ->
                    val inhalt = antwort.body?.takeIf { antwort.isSuccessful }
                    if (inhalt != null) teil.outputStream().use { inhalt.byteStream().copyTo(it) }
                    inhalt != null
                }
                da && teil.renameTo(ziel)
            } finally {
                teil.delete()
            }
        } catch (e: IOException) {
            Timber.i("KinoLel Vorschaubilder: Tafel %d später (%s)", tafel, e.javaClass.simpleName)
            false
        }
    }

    /** Alle Tafeln eines fertigen Downloads zum Film legen. Beiwerk: Ein Fehler stört den Download nicht. */
    suspend fun sichern(api: ApiClient, download: DownloadEntity, dateien: List<DownloadFileEntity>) = withContext(Dispatchers.IO) {
        try {
            val ordner = dateien.firstOrNull { it.type == DownloadFileType.ITEM }?.uri?.let(::ordnerBeimFilm) ?: return@withContext
            if (File(ordner, FERTIG).exists()) return@withContext
            val quelle = download.item.mediaSources?.firstOrNull()?.id ?: return@withContext
            val info = gemerkt(ordner) ?: vomServer(api, download.itemId, quelle) ?: return@withContext
            merke(ordner, info)
            val tafeln = Bildtafeln(info, download.itemId, quelle.toUUIDOrNull() ?: return@withContext, ordner)
            if ((0 until tafeln.anzahl).all { lade(tafeln, it, api) }) {
                File(ordner, FERTIG).createNewFile()
                Timber.i("KinoLel Vorschaubilder: %s gesichert (%d Tafeln)", download.itemId, tafeln.anzahl)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Timber.i("KinoLel Vorschaubilder: %s später (%s)", download.itemId, e.javaClass.simpleName)
        }
    }

    /** Für Downloads ohne Vorschaubilder nachholen; im selben Netz, das für Downloads erlaubt ist */
    fun einplanen(context: Context) {
        val netz = when (get<AppPreferences>().downloadMethod) {
            DownloadMethod.WIFI_ONLY -> NetworkType.UNMETERED
            DownloadMethod.MOBILE_DATA -> NetworkType.NOT_ROAMING
            DownloadMethod.MOBILE_AND_ROAMING -> NetworkType.CONNECTED
        }
        val anfrage = OneTimeWorkRequestBuilder<VorschaubilderWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(netz).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(ARBEIT, ExistingWorkPolicy.KEEP, anfrage)
    }

    suspend fun nachholen() {
        get<DownloadDao>().getAllDownloadsWithFiles().first()
            .filter { it.download.status == DownloadStatus.DOWNLOADED }
            .forEach { sichern(get<ApiClientController>().getApiClient(it.download.serverId, it.download.userId), it.download, it.files) }
    }

    /** Ordner „vorschau“ neben der Filmdatei; wird mit dem Download gelöscht. null, wenn der Download nicht (mehr) da ist */
    private fun ordnerBeimFilm(film: Uri): File? =
        film.takeIf { it.scheme == "file" }?.path?.let { File(it).parentFile }?.takeIf { it.exists() }?.let { File(it, ORDNER) }

    private suspend fun vomServer(api: ApiClient, itemId: UUID, quelle: String): TrickplayInfoDto? =
        angaben(api.userLibraryApi.getItem(itemId).content, quelle)

    private fun gemerkt(ordner: File): TrickplayInfoDto? = runCatching {
        Json.decodeFromString(TrickplayInfoDto.serializer(), File(ordner, ANGABEN).readText())
    }.getOrNull()

    private fun merke(ordner: File, info: TrickplayInfoDto) {
        val datei = File(ordner, ANGABEN)
        if (datei.exists()) return
        ordner.mkdirs()
        datei.writeText(Json.encodeToString(TrickplayInfoDto.serializer(), info))
    }
}

class VorschaubilderWorker(context: Context, parameter: WorkerParameters) : CoroutineWorker(context, parameter) {
    override suspend fun doWork(): Result {
        Vorschaubilder.nachholen()
        return Result.success()
    }
}
