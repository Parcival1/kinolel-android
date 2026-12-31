package org.jellyfin.mobile.kinolel

import android.content.Context
import android.os.Build
import androidx.core.content.edit
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.app.ApiClientController
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.data.dao.UserDao
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.imageApi
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.model.api.ImageFormat
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.UpdateUserItemDataDto
import org.json.JSONArray
import org.json.JSONObject
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import timber.log.Timber
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID

/*
 * KinoLel (Lel 31.12.2026): „das was ich offline angeschaut habe wird wenn ich wieder internet habe synchronisiert, also der
 * gesehen status. … zusätzlich die watchtime, diese soll dann auch übermittelt werden“
 *  - Gesehen-Status und Stelle an das Konto, das geschaut hat, auch ohne die App zu öffnen (WorkManager, sobald Netz da ist)
 *  - Hat der Server inzwischen einen neueren Stand (am Fernseher weitergeschaut), gewinnt der neuere
 *  - geschaute Zeit an den Dienst kinolel-konto, der sie in die Wiedergabe-Statistik einträgt
 */

/** Eine Wiedergabe eines Downloads: wer, was, wann, wie lange wirklich gelaufen (ohne Pausen) */
data class OfflineSitzung(
    val id: String,
    val server: Long,
    val benutzer: Long,
    val itemId: UUID,
    val start: Long,
    val sekunden: Long,
    /** Wiedergabe beendet; sonst läuft sie noch (oder die App wurde mittendrin beendet) */
    val beendet: Boolean = false,
    val stand: Long = 0,
)

class OfflineZeiten(context: Context) {
    private val prefs = context.getSharedPreferences("kinolel_offline_zeiten", Context.MODE_PRIVATE)

    fun merken(s: OfflineSitzung) = prefs.edit {
        putString(
            s.id,
            JSONObject()
                .put("sv", s.server).put("b", s.benutzer).put("i", s.itemId.toString())
                .put("a", s.start).put("d", s.sekunden)
                .put("f", s.beendet).put("z", System.currentTimeMillis())
                .toString(),
        )
    }

    fun alle(): List<OfflineSitzung> = prefs.all.mapNotNull { (id, wert) ->
        runCatching {
            val j = JSONObject(wert as String)
            OfflineSitzung(id, j.getLong("sv"), j.getLong("b"), UUID.fromString(j.getString("i")), j.getLong("a"), j.getLong("d"), j.optBoolean("f"), j.optLong("z"))
        }.getOrNull()
    }

    fun entfernen(ids: Collection<String>) = prefs.edit { ids.forEach(::remove) }
}

/** Was von einem offline gemerkten Stand zum Server muss (ohne Android, damit prüfbar) */
object AbgleichRegeln {
    data class Stand(val positionTicks: Long, val gesehen: Boolean, val zeit: Long)
    data class Senden(val positionTicks: Long?, val gesehen: Boolean?)

    /** Kleine Uhr-Unterschiede zwischen Handy und Server zählen nicht als „neuer“ */
    private const val KULANZ_MS = 60_000L

    /** null = nichts zu melden */
    fun entscheiden(handy: Stand, server: Stand): Senden? = when {
        server.zeit > handy.zeit + KULANZ_MS -> if (handy.gesehen && !server.gesehen) Senden(null, true) else null
        handy.gesehen -> Senden(0, true)
        // „nicht gesehen“ nie melden: Nochmal ansehen darf den Haken nicht löschen
        else -> Senden(handy.positionTicks, null)
    }
}

object OfflineAbgleich : KoinComponent {
    private const val ARBEIT = "kinolel-offline-abgleich"
    private const val MINDESTENS_S = 10L
    private const val JE_SENDUNG = 20 // der Dienst nimmt höchstens 4 KB auf einmal
    private const val ABGEBROCHEN_NACH_MS = 10 * 60_000L
    private const val FRIST_MS = 20_000
    private const val WEG = 404
    private const val OK = 200
    private val sperre = Mutex()

    /** Sobald Netz da ist, melden – auch wenn die App dann nicht offen ist */
    fun einplanen(context: Context) {
        val anfrage = OneTimeWorkRequestBuilder<OfflineAbgleichWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(ARBEIT, ExistingWorkPolicy.REPLACE, anfrage)
    }

    /** true = alles erledigt, false = später erneut */
    suspend fun ausfuehren(context: Context): Boolean = sperre.withLock {
        withContext(Dispatchers.IO) {
            val staende = staendeMelden(context)
            val zeiten = zeitenMelden(context)
            staende && zeiten
        }
    }

    /** Zugang des Kontos, das geschaut hat; null = nicht (mehr) angemeldet */
    private fun zugang(server: Long, benutzer: Long): ApiClient? {
        val konto = get<UserDao>().getUser(benutzer)?.takeIf { it.serverId == server && !it.accessToken.isNullOrEmpty() } ?: return null
        return get<ApiClientController>().getApiClient(server, konto.id)
    }

    private suspend fun staendeMelden(context: Context): Boolean {
        val speicher = OfflineSpeicher(context)
        val vorlieben = get<AppPreferences>()
        var fertig = true
        for ((itemId, info) in speicher.offeneMeldungen()) {
            // Einträge aus älteren Versionen kennen das Konto nicht -> das angemeldete
            val server = info.server.takeIf { it > 0 } ?: vorlieben.currentServerId ?: continue
            val benutzer = info.benutzer.takeIf { it > 0 } ?: vorlieben.currentUserId ?: continue
            val api = zugang(server, benutzer) ?: continue
            try {
                var neueStelle: Long? = null
                try {
                    val daten = api.userLibraryApi.getItem(itemId).content.userData
                    val serverStand = AbgleichRegeln.Stand(
                        positionTicks = daten?.playbackPositionTicks ?: 0,
                        gesehen = daten?.played == true,
                        zeit = daten?.lastPlayedDate?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli() ?: 0,
                    )
                    val senden = AbgleichRegeln.entscheiden(AbgleichRegeln.Stand(info.positionTicks, info.gesehen, info.zuletzt), serverStand)
                    if (senden == null || senden.positionTicks == null) neueStelle = serverStand.positionTicks
                    if (senden != null) {
                        api.itemsApi.updateItemUserData(
                            itemId = itemId,
                            data = UpdateUserItemDataDto(
                                playbackPositionTicks = senden.positionTicks,
                                played = senden.gesehen,
                                lastPlayedDate = senden.positionTicks?.let {
                                    LocalDateTime.ofInstant(Instant.ofEpochMilli(info.zuletzt), ZoneId.systemDefault())
                                },
                            ),
                        )
                    }
                    Timber.i("KinoLel-Offline: Position von %s gemeldet%s", itemId, if (senden == null) " (Server ist neuer)" else "")
                } catch (e: InvalidStatusException) {
                    if (e.status != WEG) throw e
                    Timber.i("KinoLel-Offline: %s gibt es auf dem Server nicht mehr", itemId)
                }
                // Nur zurücksetzen, wenn inzwischen nicht weitergeschaut wurde
                val aktuell = speicher.lesen(itemId)
                if (aktuell.zuletzt == info.zuletzt) {
                    speicher.schreiben(itemId, aktuell.copy(syncOffen = false, positionTicks = neueStelle ?: aktuell.positionTicks))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.i("KinoLel-Offline: Melden später (%s)", e.javaClass.simpleName)
                fertig = false
            }
        }
        return fertig
    }

    private fun zeitenMelden(context: Context): Boolean {
        val zeiten = OfflineZeiten(context)
        // Laufende Wiedergaben erst melden, wenn sie zu Ende sind (oder lange kein Lebenszeichen kam)
        val alle = zeiten.alle().filter { it.beendet || System.currentTimeMillis() - it.stand > ABGEBROCHEN_NACH_MS }
        // Kurz angetippt zählt nicht
        zeiten.entfernen(alle.filter { it.sekunden < MINDESTENS_S }.map { it.id })
        var fertig = true
        alle.filter { it.sekunden >= MINDESTENS_S }.groupBy { it.server to it.benutzer }.forEach { (konto, sitzungen) ->
            val api = zugang(konto.first, konto.second) ?: return@forEach
            sitzungen.chunked(JE_SENDUNG).forEach { teil ->
                val antwort = runCatching { senden(api, teil) }.getOrElse {
                    Timber.i("KinoLel-Offline: Schauzeit später (%s)", it.javaClass.simpleName)
                    0
                }
                if (antwort == OK) {
                    zeiten.entfernen(teil.map { it.id })
                    Timber.i("KinoLel-Offline: Schauzeit gemeldet (%d Wiedergaben, %d s)", teil.size, teil.sumOf { it.sekunden })
                } else {
                    fertig = false
                }
            }
        }
        return fertig
    }

    private fun senden(api: ApiClient, sitzungen: List<OfflineSitzung>): Int {
        val koerper = JSONObject()
            .put("geraet", Build.MODEL)
            .put(
                "sitzungen",
                JSONArray(
                    sitzungen.map {
                        JSONObject().put("id", it.id).put("item", it.itemId.toString()).put("start", it.start).put("sekunden", it.sekunden)
                    },
                ),
            )
        val verbindung = URL(api.baseUrl!!.trimEnd('/') + "/kinolel-konto/api/offline").openConnection() as HttpURLConnection
        return try {
            verbindung.requestMethod = "POST"
            verbindung.connectTimeout = FRIST_MS
            verbindung.readTimeout = FRIST_MS
            verbindung.doOutput = true
            verbindung.setRequestProperty("Content-Type", "application/json")
            verbindung.setRequestProperty("X-KinoLel-Token", api.accessToken)
            verbindung.outputStream.use { it.write(koerper.toString().toByteArray()) }
            verbindung.responseCode
        } finally {
            verbindung.disconnect()
        }
    }
}

class OfflineAbgleichWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = when {
        OfflineAbgleich.ausfuehren(applicationContext) -> Result.success()
        runAttemptCount < MAX_VERSUCHE -> Result.retry()
        else -> Result.success() // beim nächsten App-Start geht es weiter
    }

    private companion object {
        const val MAX_VERSUCHE = 8
    }
}

/** Seriencover für die Download-Liste, im App-Speicher (auch offline da) */
object SerienCover {
    private const val BREITE = 400

    fun datei(context: Context, serie: UUID) = File(File(context.filesDir, "serien-cover"), "$serie.webp")

    /** Holt das Cover, falls es fehlt. null = nicht da und gerade nicht zu bekommen */
    suspend fun sicherstellen(context: Context, api: ApiClient, serie: UUID): File? = withContext(Dispatchers.IO) {
        val ziel = datei(context, serie)
        if (ziel.length() > 0) return@withContext ziel
        runCatching {
            ziel.parentFile?.mkdirs()
            val teil = File(ziel.path + ".teil")
            val adresse = api.imageApi.getItemImageUrl(itemId = serie, imageType = ImageType.PRIMARY, maxWidth = BREITE, format = ImageFormat.WEBP)
            URL(adresse).openStream().use { von -> teil.outputStream().use { von.copyTo(it) } }
            check(teil.length() > 0 && teil.renameTo(ziel))
            ziel
        }.onFailure { Timber.i("KinoLel: Seriencover später (%s)", it.javaClass.simpleName) }.getOrNull()
    }
}
