package org.jellyfin.mobile.player.ui

import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.text.format.DateUtils
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.widget.AppCompatImageView
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.R
import org.jellyfin.mobile.kinolel.Bildtafeln
import org.jellyfin.mobile.kinolel.Vorschaubilder
import org.jellyfin.mobile.player.source.JellyfinMediaSource
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.sdk.model.api.ChapterInfo
import timber.log.Timber
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

/**
 * Vorschaubild über der Zeitleiste, solange sie gezogen wird.
 *
 * KinoLel (02.01.2027): Die Tafeln kommen aus [Vorschaubilder] (Dateien beim Download bzw. Zwischenspeicher). Vorher lud jede
 * Fingerbewegung die ganze Tafel neu (über 1 MB) und brach den vorigen Abruf ab, beim Ziehen erschien deshalb kaum ein Bild;
 * für Downloads gab es gar keins. Jetzt wird jede Tafel einmal geladen, die nächste am Finger zuerst, und nur der nötige
 * Ausschnitt gelesen. Alles hier läuft im Hauptthread des [scope], nur Laden und Lesen nicht.
 */
class TrickplayHelper(
    private val thumbnailContainer: View,
    private val thumbnailView: AppCompatImageView,
    private val seekBarContainer: View,
    private val chapterNameView: AppCompatTextView,
    private val timeView: AppCompatTextView,
    private val scope: CoroutineScope,
) {
    private val context = thumbnailView.context
    private val thumbnailDisplayHeight = context.resources.getDimensionPixelSize(R.dimen.trickplay_thumbnail_height)
    private var thumbnailDisplayWidth = 0

    private var source: JellyfinMediaSource? = null
    private var durationMs: Long = 0L
    private var chapters: List<ChapterInfo>? = null

    private var tafeln: Bildtafeln? = null
    private var oeffnen: Job? = null

    /** Tafeln, die als Datei da sind, gerade geladen werden oder sich nicht laden ließen */
    private val da = mutableSetOf<Int>()
    private val laeuft = mutableSetOf<Int>()
    private val fehlt = mutableSetOf<Int>()

    private var isScrubbing = false
    private var bild = -1
    private var gezeigt = -1
    private var zeichner: Job? = null
    private val neuZeichnen = Channel<Unit>(Channel.CONFLATED)

    /** Offene Tafel (nur in [lies] benutzt, immer nacheinander) */
    private var leser: Pair<File, BitmapRegionDecoder>? = null

    fun onMediaSourceChanged(source: JellyfinMediaSource?) {
        onScrubStop()
        oeffnen?.cancel()
        tafeln = null
        da.clear()
        laeuft.clear()
        this.source = source?.takeUnless { it.istLive }
        durationMs = source?.runTime?.inWholeMilliseconds ?: 0L
        chapters = source?.item?.chapters
        oeffne()
    }

    private fun oeffne() {
        val quelle = source ?: return
        oeffnen = scope.launch {
            val neu = try {
                Vorschaubilder.oeffnen(context, quelle)
            } catch (e: CancellationException) {
                throw e
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                Timber.i("KinoLel Vorschaubilder: nicht verfügbar (%s)", e.javaClass.simpleName)
                null
            } ?: return@launch
            da += withContext(Dispatchers.IO) { (0 until neu.anzahl).filter { neu.datei(it).length() > 0 } }
            thumbnailDisplayWidth = (thumbnailDisplayHeight * neu.info.width.toFloat() / neu.info.height).roundToInt()
            thumbnailView.updateLayoutParams<ViewGroup.LayoutParams> { width = thumbnailDisplayWidth }
            tafeln = neu
        }
    }

    fun onScrubMove(position: Long) {
        if (!isScrubbing) {
            isScrubbing = true
            fehlt.clear()
            zeichner = scope.launch { for (unused in neuZeichnen) zeichne() }
            // Beim Start des Films war das Netz vielleicht weg
            if (tafeln == null && oeffnen?.isActive != true) oeffne()
        }
        val bilder = tafeln ?: return
        if (durationMs <= 0) return

        // Mittig über dem Finger, aber nicht über den Rand der Leiste hinaus
        val fraction = position.toFloat() / durationMs.toFloat()
        val scrubberX = seekBarContainer.x + fraction * seekBarContainer.width
        val clampMin = seekBarContainer.x
        val clampMax = (seekBarContainer.x + seekBarContainer.width - thumbnailDisplayWidth).coerceAtLeast(clampMin)
        thumbnailContainer.x = (scrubberX - thumbnailDisplayWidth / 2f).coerceIn(clampMin, clampMax)

        // Update chapter name and timestamp on every move
        val chapterName = chapters?.lastOrNull { it.startPositionTicks <= position * Constants.TICKS_PER_MILLISECOND }?.name
        chapterNameView.isVisible = !chapterName.isNullOrEmpty()
        if (!chapterName.isNullOrEmpty()) chapterNameView.text = chapterName
        timeView.text = formatPositionAsElapsedTime(position)
        thumbnailContainer.isVisible = true

        val neuesBild = bilder.bildBei(position)
        if (neuesBild != bild) {
            bild = neuesBild
            neuZeichnen.trySend(Unit)
        }
        repeat(GLEICHZEITIG - laeuft.size) { ladeNaechste(bilder) }
    }

    /** Fehlende Tafel laden, die am nächsten am Finger liegt; danach die nächste, solange gezogen wird */
    private fun ladeNaechste(bilder: Bildtafeln) {
        val hier = bilder.tafelVon(bild)
        val tafel = (0 until bilder.anzahl)
            .filter { it !in da && it !in laeuft && it !in fehlt }
            .minByOrNull { abs(it - hier) } ?: return
        laeuft += tafel
        scope.launch {
            val geladen = Vorschaubilder.lade(bilder, tafel)
            if (tafeln !== bilder) return@launch
            laeuft -= tafel
            if (geladen) da += tafel else fehlt += tafel
            if (isScrubbing) {
                neuZeichnen.trySend(Unit)
                ladeNaechste(bilder)
            }
        }
    }

    private suspend fun zeichne() {
        val bilder = tafeln ?: return
        val nummer = bild
        if (nummer < 0 || nummer == gezeigt) return
        val tafel = bilder.tafelVon(nummer)
        if (tafel !in da) {
            // Noch nicht geladen: lieber kein Bild als eines von einer anderen Stelle
            thumbnailView.setImageDrawable(null)
            gezeigt = -1
            return
        }
        val neu = lies(bilder, tafel, nummer)
        if (!isScrubbing || tafeln !== bilder) return
        if (neu == null) {
            da -= tafel
            return
        }
        if (gezeigt < 0) Timber.i("KinoLel Vorschaubilder: Bild %d gezeigt", nummer)
        thumbnailView.setImageBitmap(neu)
        gezeigt = nummer
    }

    private suspend fun lies(bilder: Bildtafeln, tafel: Int, nummer: Int): Bitmap? = withContext(Dispatchers.IO) {
        val datei = bilder.datei(tafel)
        try {
            @Suppress("DEPRECATION") // der Nachfolger braucht Android 12
            val offen = leser?.takeIf { it.first == datei }?.second
                ?: BitmapRegionDecoder.newInstance(datei.path, false)!!.also { leser = datei to it }
            offen.decodeRegion(bilder.ausschnitt(nummer), null)
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            Timber.w(e, "KinoLel Vorschaubilder: Tafel %d nicht lesbar", tafel)
            datei.delete()
            null
        }
    }

    fun onScrubStop() {
        isScrubbing = false
        zeichner?.cancel()
        zeichner = null
        bild = -1
        gezeigt = -1
        thumbnailContainer.isVisible = false
        thumbnailView.setImageDrawable(null)
    }

    private fun formatPositionAsElapsedTime(positionMs: Long): String {
        // Add half a second before truncating to match Media3's time display round-to-nearest behavior
        val roundToNearestThresholdMs = 500L
        return DateUtils.formatElapsedTime((positionMs + roundToNearestThresholdMs).milliseconds.inWholeSeconds)
    }

    private companion object {
        const val GLEICHZEITIG = 2
    }
}
