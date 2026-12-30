package org.jellyfin.mobile.kinolel

import android.content.Context
import android.widget.Toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jellyfin.mobile.R
import timber.log.Timber
import java.io.IOException
import java.net.URI
import kotlin.time.Duration

/**
 * KinoLel (Lel 30.12.2026: „… wenn ich eine andere Sprache oder Untertitel auswähle, der Film nicht in den Ladescreen geht“):
 * Wandelt der Server den Film um, braucht eine andere Tonspur einen neuen Stream. Der alte läuft weiter, bis der Server die
 * ersten Stücke des neuen fertig hat; erst dann wird gewechselt (gleiches Vorgehen wie in kinolel.js für Browser und Windows).
 */
object Spurwechsel {
    private const val HINWEIS_NACH_MS = 900L
    private const val HOECHSTENS_MS = 10_000L
    private const val GENUG_NACH_MS = 5_000L
    private const val VORLAUF_S = 4.0

    /** Ein Stück der HLS-Liste mit seinem Ende in Sekunden */
    data class Stueck(val adresse: String, val ende: Double)

    /** Adresse der Medienliste aus der Hauptliste, oder null, wenn [liste] schon die Medienliste ist */
    fun medienliste(liste: String): String? =
        if ("#EXTINF" in liste) null else liste.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }

    /** Kopfstück (fMP4) und die Stücke ab der Stelle [sekunden] */
    fun stuecke(liste: String, sekunden: Double, anzahl: Int = 5): List<Stueck> {
        val gefunden = mutableListOf<Stueck>()
        Regex("#EXT-X-MAP:URI=\"([^\"]+)\"").find(liste)?.let { gefunden += Stueck(it.groupValues[1], 0.0) }
        var zeit = 0.0
        var dauer = 0.0
        var folge = 0
        for (zeile in liste.lineSequence().map { it.trim() }) {
            if (zeile.startsWith("#EXTINF:")) {
                dauer = zeile.removePrefix("#EXTINF:").substringBefore(',').toDoubleOrNull() ?: 0.0
            } else if (zeile.isNotEmpty() && !zeile.startsWith("#")) {
                zeit += dauer
                if (zeit > sekunden && folge < anzahl) {
                    gefunden += Stueck(zeile, zeit)
                    folge++
                }
            }
        }
        return gefunden
    }

    /**
     * Neuen Stream auf dem Server anlaufen lassen, während der alte weiterläuft. Fehler sind unkritisch: dann wird wie bisher
     * sofort gewechselt. [stelle] liefert die laufende Position des Films.
     */
    suspend fun vorbereiten(context: Context, client: OkHttpClient, adresse: String, start: Duration, stelle: () -> Duration?) = coroutineScope {
        val hinweis = launch(Dispatchers.Main) {
            delay(HINWEIS_NACH_MS)
            Toast.makeText(Sprache.kontext(context), Sprache.kontext(context).getString(R.string.kinolel_spurwechsel), Toast.LENGTH_SHORT).show()
        }
        val beginn = System.currentTimeMillis()
        try {
            withTimeoutOrNull(HOECHSTENS_MS) {
                var basis = adresse
                var liste = laden(client, basis).decodeToString()
                medienliste(liste)?.let { weiter ->
                    basis = URI(basis).resolve(weiter).toString()
                    liste = laden(client, basis).decodeToString()
                }
                var geholt = 0
                for (s in stuecke(liste, start.inWholeMilliseconds / 1000.0)) {
                    laden(client, URI(basis).resolve(s.adresse).toString())
                    if (s.ende <= 0.0) continue
                    geholt++
                    val jetzt = (stelle() ?: break).inWholeMilliseconds / 1000.0
                    if (geholt >= 2 && s.ende > jetzt + VORLAUF_S) break
                    if (System.currentTimeMillis() - beginn > GENUG_NACH_MS) break
                }
            }
            Timber.i("KinoLel-Spurwechsel: neuer Stream bereit nach %d ms", System.currentTimeMillis() - beginn)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Timber.w("KinoLel-Spurwechsel: Vorbereiten nicht möglich (%s)", e.javaClass.simpleName) // Adresse enthält den Zugang
        } catch (e: IllegalArgumentException) {
            Timber.w("KinoLel-Spurwechsel: Vorbereiten nicht möglich (%s)", e.javaClass.simpleName)
        } finally {
            hinweis.cancel()
        }
    }

    private suspend fun laden(client: OkHttpClient, adresse: String): ByteArray = runInterruptible(Dispatchers.IO) {
        client.newCall(Request.Builder().url(adresse).build()).execute().use { antwort ->
            if (!antwort.isSuccessful) throw IOException("HTTP ${antwort.code}")
            antwort.body?.bytes() ?: ByteArray(0)
        }
    }
}
