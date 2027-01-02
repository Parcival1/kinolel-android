package org.jellyfin.mobile.kinolel

import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import androidx.core.content.ContextCompat
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.ui.TimeBar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.jellyfin.mobile.R
import org.jellyfin.mobile.databinding.ExoPlayerControlViewBinding
import org.jellyfin.mobile.databinding.FragmentPlayerBinding
import org.jellyfin.mobile.databinding.LiveProgrammZeileBinding
import org.jellyfin.mobile.player.PlayerViewModel
import org.jellyfin.mobile.player.source.JellyfinMediaSource
import org.jellyfin.mobile.player.ui.PlayerFragment
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber
import java.util.UUID

/**
 * Live-TV im Player wie auf kinolel.de (Lel 01.01.2027, Vorbild ZDF/Joyn; in der App seit 02.01.2027), nur bei Sendern:
 *  - Zeitleiste: links „Live“ (antippen = zurück zum Live-Bild), rechts nur beim Zurückspulen der Abstand „-1:23“.
 *    Zurückspulen geht bis zum Einschalten des Senders.
 *  - „Programm“ oben links: alle Sender mit laufender und nächster Sendung, antippen wechselt den Sender.
 *  - Unter dem Sendernamen steht die laufende Sendung.
 * Filme und Serien behalten die normale Leiste.
 */
class LiveLeiste(
    private val fragment: PlayerFragment,
    private val viewModel: PlayerViewModel,
    private val playerBinding: FragmentPlayerBinding,
    private val controls: ExoPlayerControlViewBinding,
) : KoinComponent {
    private val api: ApiClient by inject()
    private val context = fragment.requireContext().inKinoLelSprache
    private val zeilen = Zeilen()

    private var sender: BaseItemDto? = null
    private var zieht = false
    private var warLive: Boolean? = null
    private var laden: Job? = null
    private var naechsteAbfrage = 0L

    val programmOffen: Boolean get() = playerBinding.liveProgramm.isVisible

    init {
        controls.liveKnopfText.text = context.getString(R.string.kinolel_live)
        controls.liveKnopf.contentDescription = context.getString(R.string.kinolel_live_zurueck)
        controls.liveKnopf.setOnClickListener { viewModel.zuLive() }
        controls.liveProgrammKnopf.text = context.getString(R.string.kinolel_live_programm)
        controls.liveProgrammKnopf.setOnClickListener { oeffneProgramm() }
        controls.liveBalken.addListener(object : TimeBar.OnScrubListener {
            override fun onScrubStart(timeBar: TimeBar, position: Long) {
                zieht = true
                fragment.suppressControllerAutoHide(true)
                zeigeAbstand(position)
            }

            override fun onScrubMove(timeBar: TimeBar, position: Long) = zeigeAbstand(position)

            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
                zieht = false
                fragment.suppressControllerAutoHide(false)
                if (!canceled) viewModel.springeLive(position)
                male()
            }
        })
        playerBinding.liveProgrammTitel.text = context.getString(R.string.kinolel_live_programm)
        playerBinding.liveProgrammZu.contentDescription = context.getString(R.string.kinolel_live_zu)
        playerBinding.liveProgrammZu.setOnClickListener { schliesseProgramm() }
        playerBinding.liveProgrammListe.adapter = zeilen
        playerBinding.liveProgrammListe.setOnItemClickListener { _, _, stelle, _ ->
            val neu = zeilen.sender.getOrNull(stelle) ?: return@setOnItemClickListener
            schliesseProgramm()
            if (neu.id != sender?.id) viewModel.schalte(neu.id)
        }

        val besitzer = fragment.viewLifecycleOwner
        besitzer.lifecycleScope.launch {
            besitzer.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    if (sender != null) takt()
                    delay(TAKT_MS)
                }
            }
        }
    }

    /** Neuer Titel im Player: Live-Leiste oder normale Leiste */
    fun zeige(quelle: JellyfinMediaSource) {
        val live = quelle.istLive
        sender = quelle.item.takeIf { live }
        warLive = null
        naechsteAbfrage = 0
        with(controls) {
            liveLeiste.isVisible = live
            liveProgrammKnopf.isVisible = live
            seekBarContainer.isInvisible = live
            exoPosition.isInvisible = live
            exoDuration.isInvisible = live
            // Vor/Zurück gibt es bei Sendern nicht (Zurück spränge zum Einschalten), Sender wechselt man über „Programm“
            previousButton.isVisible = !live
            nextButton.isVisible = !live
            toolbar.subtitle = null
        }
        if (live) male() else schliesseProgramm()
    }

    private fun takt() {
        viewModel.playerOrNull?.let { viewModel.live.melde(it.currentPosition, angehalten = !it.playWhenReady) }
        male()
        val jetzt = System.currentTimeMillis()
        if (jetzt >= naechsteAbfrage) {
            naechsteAbfrage = jetzt + SENDUNG_MS
            zeigeSendung()
        }
    }

    private fun male() {
        if (zieht || sender == null) return
        val stelle = viewModel.playerOrNull?.currentPosition ?: return
        val ende = viewModel.live.ende(stelle).coerceAtLeast(1)
        val live = viewModel.live.istLive(stelle)
        controls.liveBalken.setDuration(ende)
        controls.liveBalken.setPosition(if (live) ende else stelle)
        zeigeAbstand(stelle)
        if (live != warLive) {
            warLive = live
            Timber.i("KinoLel Live-TV: %s %s", sender?.name, if (live) "live" else LiveStand.abstand(ende - stelle))
        }
    }

    private fun zeigeAbstand(stelle: Long) {
        val live = viewModel.live.istLive(stelle)
        with(controls) {
            liveAbstand.isVisible = !live
            val text = if (live) "" else LiveStand.abstand(viewModel.live.hinter(stelle))
            if (!liveAbstand.text.contentEquals(text)) liveAbstand.text = text
            if (livePunkt.isActivated != live) livePunkt.isActivated = live
            liveKnopfText.alpha = if (live) 1f else LEISE
        }
    }

    /** Laufende Sendung unter den Sendernamen */
    private fun zeigeSendung() {
        val id = sender?.id ?: return
        fragment.viewLifecycleOwner.lifecycleScope.launch {
            val sendung = versuche { LiveTv.laufende(LiveTv.programm(api)[id]) }
            if (sender?.id == id) controls.toolbar.subtitle = sendung?.name
        }
    }

    private fun oeffneProgramm() {
        playerBinding.playerView.hideController()
        playerBinding.liveProgramm.isVisible = true
        playerBinding.liveProgrammInfo.isVisible = zeilen.sender.isEmpty()
        playerBinding.liveProgrammInfo.text = context.getString(R.string.kinolel_live_laedt)
        zeigeSenderAn()
        laden?.cancel()
        laden = fragment.viewLifecycleOwner.lifecycleScope.launch {
            val alle = versuche { LiveTv.sender(api) }
            val programm = versuche { LiveTv.programm(api) }.orEmpty()
            if (alle.isNullOrEmpty()) {
                if (zeilen.sender.isEmpty()) playerBinding.liveProgrammInfo.text = context.getString(R.string.kinolel_live_fehler)
                return@launch
            }
            playerBinding.liveProgrammInfo.isVisible = false
            val erstes = zeilen.sender.isEmpty()
            zeilen.setze(alle, programm)
            if (erstes) zeigeSenderAn()
        }
    }

    private fun zeigeSenderAn() {
        zeilen.an = sender?.id
        zeilen.notifyDataSetChanged()
        val stelle = zeilen.sender.indexOfFirst { it.id == sender?.id }
        if (stelle >= 0) playerBinding.liveProgrammListe.post { playerBinding.liveProgrammListe.setSelection(maxOf(0, stelle - 1)) }
    }

    fun schliesseProgramm() {
        laden?.cancel()
        playerBinding.liveProgramm.isVisible = false
    }

    private suspend fun <T> versuche(ruf: suspend () -> T): T? = try {
        ruf()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        Timber.w(e, "KinoLel Live-TV: Programm")
        null
    }

    private inner class Zeilen : BaseAdapter() {
        var sender: List<BaseItemDto> = emptyList()
            private set
        var an: UUID? = null
        private var programm: Map<UUID, List<BaseItemDto>> = emptyMap()

        fun setze(neu: List<BaseItemDto>, neuesProgramm: Map<UUID, List<BaseItemDto>>) {
            sender = neu
            programm = neuesProgramm
            notifyDataSetChanged()
        }

        override fun getCount() = sender.size
        override fun getItem(position: Int) = sender[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val zeile = convertView?.let(LiveProgrammZeileBinding::bind)
                ?: LiveProgrammZeileBinding.inflate(fragment.layoutInflater, parent, false)
            val kanal = sender[position]
            val sendungen = programm[kanal.id]
            val jetzt = LiveTv.laufende(sendungen)
            val danach = LiveTv.naechste(sendungen)
            zeile.zeileSender.text = kanal.name
            zeile.zeileSendung.text = jetzt?.name ?: context.getString(R.string.kinolel_live_ohne)
            zeile.zeileDanach.isVisible = danach != null || jetzt != null
            zeile.zeileDanach.text = when {
                danach != null -> "${LiveTv.uhrzeit(danach.startDate)}  ${danach.name}"
                else -> "– ${LiveTv.uhrzeit(jetzt?.endDate)}"
            }
            zeile.zeileFortschritt.isInvisible = jetzt == null
            zeile.zeileFortschritt.progress = (LiveTv.anteil(jetzt) * zeile.zeileFortschritt.max).toInt()
            val hier = kanal.id == an
            zeile.root.setBackgroundResource(if (hier) R.drawable.kinolel_live_zeile_an else R.drawable.kinolel_live_zeile)
            zeile.zeileSender.setTextColor(ContextCompat.getColor(context, if (hier) R.color.kinolel_lavendel else R.color.kinolel_text))
            return zeile.root
        }
    }

    private companion object {
        const val TAKT_MS = 500L
        const val SENDUNG_MS = 60_000L
        const val LEISE = 0.75f
    }
}
