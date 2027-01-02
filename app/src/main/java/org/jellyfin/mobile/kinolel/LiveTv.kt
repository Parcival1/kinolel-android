package org.jellyfin.mobile.kinolel

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.liveTvApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.ItemSortBy
import java.time.Duration
import java.time.LocalDateTime
import java.util.Locale
import java.util.UUID

/** KinoLel: freie Fernsehsender und ihr Programm vom Server (Live-TV im Player, siehe [LiveLeiste]) */
object LiveTv {
    private const val VORSCHAU_STUNDEN = 6L
    private const val PROGRAMM_GILT_S = 60L
    private const val PROGRAMM_LIMIT = 400

    private var programm: Map<UUID, List<BaseItemDto>> = emptyMap()
    private var programmStand: LocalDateTime? = null

    suspend fun sender(api: ApiClient): List<BaseItemDto> = withContext(Dispatchers.IO) {
        api.liveTvApi.getLiveTvChannels(
            sortBy = setOf(ItemSortBy.SORT_NAME),
            enableImages = false,
            enableUserData = false,
            addCurrentProgram = false,
        ).content.items.sortedBy { (it.channelNumber ?: it.number)?.toIntOrNull() ?: Int.MAX_VALUE }
    }

    /** Je Sender die laufende und die nächsten Sendungen; höchstens einmal je Minute vom Server. */
    suspend fun programm(api: ApiClient): Map<UUID, List<BaseItemDto>> {
        val jetzt = LocalDateTime.now()
        if (programmStand?.isAfter(jetzt.minusSeconds(PROGRAMM_GILT_S)) == true) return programm
        val neu = withContext(Dispatchers.IO) {
            api.liveTvApi.getLiveTvPrograms(
                minEndDate = jetzt,
                maxStartDate = jetzt.plusHours(VORSCHAU_STUNDEN),
                sortBy = setOf(ItemSortBy.START_DATE),
                enableImages = false,
                enableUserData = false,
                limit = PROGRAMM_LIMIT,
            ).content.items
        }.filter { it.channelId != null }.groupBy { it.channelId!! }
        programm = neu
        programmStand = jetzt
        return neu
    }

    fun laufende(sendungen: List<BaseItemDto>?): BaseItemDto? {
        val jetzt = LocalDateTime.now()
        return sendungen?.firstOrNull { it.startDate?.isAfter(jetzt) == false && it.endDate?.isAfter(jetzt) == true }
    }

    fun naechste(sendungen: List<BaseItemDto>?): BaseItemDto? {
        val jetzt = LocalDateTime.now()
        return sendungen?.firstOrNull { it.startDate?.isAfter(jetzt) == true }
    }

    /** Wie weit die Sendung ist, 0..1 */
    fun anteil(sendung: BaseItemDto?): Float {
        val von = sendung?.startDate ?: return 0f
        val bis = sendung.endDate ?: return 0f
        val ganz = Duration.between(von, bis).seconds
        return if (ganz <= 0) 0f else (Duration.between(von, LocalDateTime.now()).seconds.toFloat() / ganz).coerceIn(0f, 1f)
    }

    fun uhrzeit(zeit: LocalDateTime?): String =
        zeit?.let { String.format(Locale.ROOT, "%02d:%02d", it.hour, it.minute) }.orEmpty()
}

/** Bildhöhe, die der Server bei dieser Datenrate ausgibt (gemessen, gleiche Stufen wie KL_STUFEN in kinolel.js). */
@Suppress("MagicNumber")
enum class LiveStufe(val hoehe: Int, val datenrate: Int) {
    P1080(1080, 8_000_000),
    P720(720, 3_000_000),
    P540(540, 1_500_000),
    P432(432, 420_000),
    ;

    companion object {
        /** Nur Stufen, die nicht größer sind als das Senderbild */
        fun bis(hoehe: Int): List<LiveStufe> = entries.filter { it.hoehe <= hoehe }
    }
}

/**
 * Wo ist gerade „live“? Der Stream wächst ab dem Einschalten des Senders, Abspielstellen zählen ab dort. Solange niemand
 * zurückspult oder anhält, ist die Abspielstelle live – auch wenn das Netz zwischendurch hakt („ansonsten keine Zahl“,
 * Lel 01.01.2027). Ab dem Zurückspulen oder Anhalten läuft die Live-Stelle mit der Uhr weiter.
 */
class LiveStand(private val uhr: () -> Long = SystemClock::elapsedRealtime) {
    /** Uhrzeit, zu der die Stelle 0 live war */
    private var nullpunkt: Long? = null
    private var zurueckgespult = false

    /** Die Abspielstelle gilt als Live-Stelle */
    private var folgt = true

    /** Neuer Sender oder neu geöffneter Stream */
    fun neu() {
        nullpunkt = null
        zurueckgespult = false
    }

    /** Laufend aufrufen; [angehalten]: Pause gedrückt (Nachladen zählt nicht) */
    fun melde(stelle: Long, angehalten: Boolean) {
        // Nach einer längeren Pause bleibt der Rückstand, bis jemand auf „Live“ tippt
        if (!folgt && !istLive(stelle)) zurueckgespult = true
        folgt = !angehalten && !zurueckgespult
        if (nullpunkt == null || folgt) nullpunkt = uhr() - stelle
    }

    /** Es wurde gespult. */
    fun gespult() {
        zurueckgespult = true
        folgt = false
    }

    /** Der Player steht jetzt an der Live-Stelle. */
    fun angekommen(stelle: Long) {
        nullpunkt = uhr() - stelle
        zurueckgespult = false
        folgt = true
    }

    /** Live-Stelle in ms seit dem Einschalten */
    fun ende(stelle: Long): Long = nullpunkt?.let { maxOf(stelle, uhr() - it) } ?: stelle

    fun hinter(stelle: Long): Long = ende(stelle) - stelle

    fun istLive(stelle: Long): Boolean = hinter(stelle) < ABSTAND_MS

    companion object {
        /** Ab so viel Rückstand gilt es als zurückgespult (wie ABSTAND in kinolel.js) */
        const val ABSTAND_MS = 5_000L
        private const val MS_JE_SEKUNDE = 1_000L
        private const val SEKUNDEN = 60L

        /** „-1:23“ bzw. „-1:02:03“ */
        fun abstand(ms: Long): String {
            val s = (ms + MS_JE_SEKUNDE / 2) / MS_JE_SEKUNDE
            val stunden = s / SEKUNDEN / SEKUNDEN
            val minuten = s / SEKUNDEN % SEKUNDEN
            return when {
                stunden > 0 -> String.format(Locale.ROOT, "-%d:%02d:%02d", stunden, minuten, s % SEKUNDEN)
                else -> String.format(Locale.ROOT, "-%d:%02d", minuten, s % SEKUNDEN)
            }
        }
    }
}
