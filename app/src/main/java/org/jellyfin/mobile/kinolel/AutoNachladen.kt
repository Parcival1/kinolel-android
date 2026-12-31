package org.jellyfin.mobile.kinolel

import android.content.Context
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.app.ApiClientController
import org.jellyfin.mobile.data.dao.DownloadDao
import org.jellyfin.mobile.data.dao.UserDao
import org.jellyfin.mobile.downloads.DownloadManager
import org.jellyfin.sdk.api.client.extensions.tvShowsApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.LocationType
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import timber.log.Timber
import java.util.UUID

/** Welche Folgen nachgeladen werden (ohne Android, damit prüfbar) */
object NachladeRegeln {
    data class Folge(val id: UUID, val gesehen: Boolean, val vorhanden: Boolean)

    /** So viele Folgen, wie geschaut wurden: die nächsten hinter der letzten geschauten, die weder gesehen noch schon da sind */
    fun auswaehlen(folgen: List<Folge>, geschaut: Set<UUID>): List<UUID> {
        val letzte = folgen.indexOfLast { it.id in geschaut }
        if (letzte < 0) return emptyList()
        return folgen.drop(letzte + 1)
            .filter { !it.gesehen && !it.vorhanden && it.id !in geschaut }
            .take(geschaut.size)
            .map { it.id }
    }

    /** So viele von vorn, wie Platz ist; [reserve] bleibt auf dem Handy frei */
    fun passend(groessen: List<Long>, frei: Long, reserve: Long): Int {
        var summe = 0L
        return groessen.takeWhile { summe += it; summe + reserve <= frei }.size
    }
}

/**
 * KinoLel (Lel 31.12.2026): „automatisch bei einer serie ermittelt ob ich diese offline geschaut haben und wenn es wieder WLAN
 * hat die anzahl an folgen runterlädt die ich geschaut habe, Das soll man global und für jede einezelne serie einstellen können“
 */
object AutoNachladen : KoinComponent {
    enum class Wahl { STANDARD, AN, AUS }

    private const val ARBEIT = "kinolel-nachladen"
    private const val GLOBAL = "global"
    private const val SERIE = "serie-"
    private const val OFFEN = "offen-"
    private const val RESERVE = 1_000_000_000L
    private val sperre = Mutex()

    private val _stand = MutableStateFlow(0)
    /** Zählt bei jeder Änderung der Einstellungen hoch */
    val stand = _stand.asStateFlow()

    private fun prefs(context: Context) = context.getSharedPreferences("kinolel_nachladen", Context.MODE_PRIVATE)

    fun global(context: Context) = prefs(context).getBoolean(GLOBAL, false)
    fun globalSetzen(context: Context, an: Boolean) {
        prefs(context).edit { putBoolean(GLOBAL, an) }
        _stand.update { it + 1 }
    }

    fun wahl(context: Context, serie: UUID): Wahl =
        prefs(context).getString(SERIE + serie, null)?.let { runCatching { Wahl.valueOf(it) }.getOrNull() } ?: Wahl.STANDARD
    fun wahlSetzen(context: Context, serie: UUID, wahl: Wahl) {
        prefs(context).edit { if (wahl == Wahl.STANDARD) remove(SERIE + serie) else putString(SERIE + serie, wahl.name) }
        _stand.update { it + 1 }
    }

    fun aktiv(context: Context, serie: UUID) = when (wahl(context, serie)) {
        Wahl.AN -> true
        Wahl.AUS -> false
        Wahl.STANDARD -> global(context)
    }

    /** Eine heruntergeladene Folge wurde zu Ende geschaut */
    fun folgeGeschaut(context: Context, item: BaseItemDto?, server: Long, benutzer: Long) {
        val serie = item?.takeIf { it.type == BaseItemKind.EPISODE }?.seriesId ?: return
        if (!aktiv(context, serie)) return
        val schluessel = OFFEN + serie
        val bisher = prefs(context).getStringSet(schluessel, null).orEmpty()
        prefs(context).edit { putStringSet(schluessel, bisher + "${item.id}|$server|$benutzer") }
        Timber.i("KinoLel-Nachladen: Folge vorgemerkt (%d offen)", bisher.size + 1)
        einplanen(context)
    }

    /** Erst im WLAN, auch wenn die App dann nicht offen ist */
    fun einplanen(context: Context) {
        val anfrage = OneTimeWorkRequestBuilder<AutoNachladenWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build())
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(ARBEIT, ExistingWorkPolicy.REPLACE, anfrage)
    }

    /** true = erledigt, false = später erneut */
    suspend fun ausfuehren(context: Context): Boolean = sperre.withLock {
        withContext(Dispatchers.IO) {
            var fertig = true
            for ((schluessel, wert) in prefs(context).all.filterKeys { it.startsWith(OFFEN) }) {
                val serie = runCatching { UUID.fromString(schluessel.removePrefix(OFFEN)) }.getOrNull() ?: continue
                val eintraege = (wert as? Set<*>)?.mapNotNull { (it as? String)?.split('|')?.takeIf { teile -> teile.size == 3 } }.orEmpty()
                // Inzwischen ausgeschaltet: nichts mehr nachladen
                if (eintraege.isEmpty() || !aktiv(context, serie)) {
                    prefs(context).edit { remove(schluessel) }
                    continue
                }
                try {
                    // Zuerst melden, was offline geschaut wurde – sonst hält der Server diese Folgen für ungesehen
                    OfflineAbgleich.ausfuehren(context)
                    eintraege.groupBy { it[1].toLong() to it[2].toLong() }.forEach { (konto, teile) ->
                        nachladen(context, serie, konto.first, konto.second, teile.map { UUID.fromString(it[0]) }.toSet())
                    }
                    // Nur entfernen, was bearbeitet ist (währenddessen kann eine Folge dazugekommen sein)
                    val rest = prefs(context).getStringSet(schluessel, null).orEmpty() - eintraege.map { it.joinToString("|") }.toSet()
                    prefs(context).edit { if (rest.isEmpty()) remove(schluessel) else putStringSet(schluessel, rest) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.i("KinoLel-Nachladen: später (%s)", e.javaClass.simpleName)
                    fertig = false
                }
            }
            fertig
        }
    }

    private suspend fun nachladen(context: Context, serie: UUID, server: Long, benutzer: Long, geschaut: Set<UUID>) {
        val konto = get<UserDao>().getServerUser(server, benutzer)?.takeIf { !it.user.accessToken.isNullOrEmpty() } ?: return
        val api = get<ApiClientController>().getApiClient(server, benutzer)
        val folgen = api.tvShowsApi.getEpisodes(
            seriesId = serie,
            userId = konto.user.userId,
            fields = setOf(ItemFields.MEDIA_SOURCES, ItemFields.PATH),
            enableUserData = true,
        ).content.items.filter {
            (it.parentIndexNumber ?: 0) > 0 && it.locationType != LocationType.VIRTUAL && !it.mediaSources.isNullOrEmpty()
        }
        val vorhanden = folgen.map { it.id }.chunked(DB_TEIL).flatMap { get<DownloadDao>().getDownloadsByItemIds(it) }.map { it.itemId }.toSet()
        val ids = NachladeRegeln.auswaehlen(folgen.map { NachladeRegeln.Folge(it.id, it.userData?.played == true, it.id in vorhanden) }, geschaut)
        val neu = ids.mapNotNull { id -> folgen.find { it.id == id } }

        // Gleiche Qualität wie die zuletzt geschaute Folge
        val speicher = OfflineSpeicher(context)
        val letzte = folgen.last { it.id in geschaut || it.id == folgen.first().id }
        val qualitaet = DownloadQualitaet.von(speicher.lesen(letzte.id).qualitaet)
        val groessen = neu.map { qualitaet.geschaetzteGroesse(it.runTimeTicks, it.mediaSources?.firstOrNull()?.size) ?: 0L }
        val anzahl = NachladeRegeln.passend(groessen, OfflineHelfer.freierSpeicher(context), RESERVE)
        if (anzahl > 0) get<DownloadManager>().enqueueItems(konto.server, konto.user, neu.take(anzahl), qualitaet, api)
        Timber.i("KinoLel-Nachladen: %d geschaut, %d Folgen eingereiht (%d ohne Platz)", geschaut.size, anzahl, neu.size - anzahl)
    }

    private const val DB_TEIL = 500
}

class AutoNachladenWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = when {
        AutoNachladen.ausfuehren(applicationContext) -> Result.success()
        runAttemptCount < MAX_VERSUCHE -> Result.retry()
        else -> Result.success() // beim nächsten App-Start geht es weiter
    }

    private companion object {
        const val MAX_VERSUCHE = 8
    }
}
