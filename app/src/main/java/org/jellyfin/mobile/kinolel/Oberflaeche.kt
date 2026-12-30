package org.jellyfin.mobile.kinolel

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.core.content.getSystemService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jellyfin.mobile.BuildConfig
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * KinoLel (Lel 30.12.2026): „… dass möglichst wenig vom Server geladen werden muss, wenn man die App startet, und
 * UI-Vorlagen schon in der App sind. Bei schlechter Internetverbindung lädt die App sehr langsam.“
 *
 * Die Dateien der Oberfläche kommen aus der App statt vom Server:
 *  1. aus dem Speicher der App (früher geladen, immer der neuere Stand),
 *  2. sonst aus dem APK (`assets/oberflaeche`, beim Bauen von kinolel.de geholt),
 *  3. sonst wie bisher vom Server – und danach in Ruhe für das nächste Mal abgelegt.
 *
 * Die Startseite wird sofort gezeigt und im Hintergrund mit dem Server verglichen. Gibt es einen neuen Stand, lädt die App
 * ihn vollständig vor und benutzt ihn ab dem nächsten Start. Filme, Bilder, Anmeldung und Daten gehen weiter zum Server.
 */
class Oberflaeche private constructor(private val context: Context) {
    enum class Server { ERREICHBAR, NICHT_ERREICHBAR }

    @Serializable
    private data class Eintrag(val d: String = "", val t: String, val e: String? = null, val c: Boolean = false, val z: Long = 0)

    private val host = URL(BuildConfig.SERVER_URL).host
    private val basis = "https://$host"
    private val ordner = File(context.noBackupFilesDir, "oberflaeche").apply { mkdirs() }
    private val json = Json { ignoreUnknownKeys = true }
    private val fehlend = ConcurrentHashMap.newKeySet<String>()
    private val benutzt = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var kennungServer: String? = null

    @Volatile private var umgeschaltet = false

    /** Im APK mitgelieferte Dateien; leer, wenn beim Bauen nichts geholt wurde (dann arbeitet nur der Speicher). */
    private val mitgeliefert: Map<String, Eintrag> by lazy {
        try {
            context.assets.open("$ASSETS/verzeichnis.json").bufferedReader().use { json.decodeFromString(it.readText()) }
        } catch (e: IOException) {
            Timber.i("$LOG keine mitgelieferte Oberfläche (%s)", e.message)
            emptyMap()
        }
    }

    /** Kann die Startseite sofort aus der App kommen? Ganz ohne Netz nicht – dann greift der Offline-Weg (Downloads). */
    fun startBereit(): Boolean = netz() != null && vorhanden(OberflaecheRegeln.STARTSEITE)

    fun antwort(anfrage: WebResourceRequest): WebResourceResponse? {
        if (anfrage.method != "GET" || anfrage.requestHeaders.keys.any { it.equals("Range", ignoreCase = true) }) return null
        val schluessel = OberflaecheRegeln.schluessel(anfrage.url.toString(), host) ?: return null
        if (schluessel == OberflaecheRegeln.STARTSEITE && (!anfrage.isForMainFrame || netz() == null)) return null
        val (eintrag, strom) = oeffnen(schluessel) ?: run {
            fehlend.add(schluessel)
            return null
        }
        benutzt.add(schluessel)
        val kopf = buildMap {
            put("Cache-Control", "no-cache")
            if (eintrag.c) put("Access-Control-Allow-Origin", "*")
        }
        val text = eintrag.t.startsWith("text/") || "javascript" in eintrag.t || "svg" in eintrag.t
        return WebResourceResponse(eintrag.t, if (text) "utf-8" else null, HttpURLConnection.HTTP_OK, "OK", kopf, strom)
    }

    /**
     * Server erreichbar? Startseite dort neuer? Läuft bei jedem Start neben der schon sichtbaren Oberfläche. Einen neuen Stand
     * erst übernehmen, wenn alle seine Dateien da sind – sonst müsste der nächste Start wieder auf den Server warten.
     */
    suspend fun startseitePruefen(): Server = withContext(Dispatchers.IO) {
        var antwort: Antwort? = null
        for (versuch in 1..VERSUCHE) {
            antwort = try {
                holen(OberflaecheRegeln.STARTSEITE, null)
            } catch (e: IOException) {
                Timber.w("$LOG Server nicht erreicht (Versuch %d): %s", versuch, e.message)
                null
            }
            if (antwort != null && antwort.status < HttpURLConnection.HTTP_INTERNAL_ERROR) break
        }
        if (antwort == null || antwort.status >= HttpURLConnection.HTTP_INTERNAL_ERROR) return@withContext Server.NICHT_ERREICHBAR
        try {
            neuenStandVorladen(antwort)
        } catch (e: IOException) {
            Timber.i("$LOG neuer Stand noch nicht vollständig (%s) – weiter beim nächsten Start", e.message)
        }
        Server.ERREICHBAR
    }

    private fun neuenStandVorladen(antwort: Antwort) {
        val neu = antwort.daten.decodeToString()
        if (antwort.status != HttpURLConnection.HTTP_OK || !OberflaecheRegeln.istStartseite(neu)) return
        kennungServer = OberflaecheRegeln.kennung(neu)
        val alt = oeffnen(OberflaecheRegeln.STARTSEITE)?.second?.use { it.readBytes() }
        if (alt != null && alt.contentEquals(antwort.daten)) return
        val offen = OberflaecheRegeln.benoetigt(neu, host).filterNot(::vorhanden)
        Timber.i("$LOG neuer Stand auf dem Server, %d Dateien vorladen", offen.size)
        for (s in offen) {
            if (!laden(s, null)) throw IOException("$s fehlt")
        }
        ablegen(OberflaecheRegeln.STARTSEITE, antwort)
        Timber.i("$LOG neuer Stand bereit – gilt ab dem nächsten Start")
    }

    /**
     * Eine Datei mit Prüfsumme im Namen gibt es auf dem Server nicht mehr: Die App zeigt noch den Stand vor einem Update des
     * Servers. Auf den neuen Stand wechseln – höchstens einmal je App-Start. true = Seite neu laden.
     */
    suspend fun nachFehlenderDatei(adresse: String): Boolean = withContext(Dispatchers.IO) {
        val schluessel = OberflaecheRegeln.schluessel(adresse, host) ?: return@withContext false
        if (umgeschaltet || !schluessel.startsWith("/web/") || !OberflaecheRegeln.unveraenderlich(schluessel)) return@withContext false
        try {
            val antwort = holen(OberflaecheRegeln.STARTSEITE, null)
            val neu = antwort.daten.decodeToString()
            if (antwort.status != HttpURLConnection.HTTP_OK || !OberflaecheRegeln.istStartseite(neu)) return@withContext false
            val alt = oeffnen(OberflaecheRegeln.STARTSEITE)?.second?.use { it.readBytes() }?.decodeToString().orEmpty()
            // Schon der neue Stand abgelegt, aber die alte Seite ist noch offen? Auch dann einmal neu laden.
            umgeschaltet = true
            kennungServer = OberflaecheRegeln.kennung(neu)
            if (alt != neu) ablegen(OberflaecheRegeln.STARTSEITE, antwort)
            Timber.i("$LOG %s fehlt auf dem Server – Wechsel auf den neuen Stand", schluessel)
            true
        } catch (e: IOException) {
            Timber.w("$LOG Wechsel nicht möglich: %s", e.message)
            false
        }
    }

    /** Einige Zeit nach dem Start: fehlende Dateien ablegen, Dateien ohne Version auffrischen, Altes löschen. */
    suspend fun nachladen() = withContext(Dispatchers.IO) {
        val netz = netz() ?: return@withContext
        val sparsam = !netz.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        Timber.i("$LOG %d Dateien aus der App, %d vom Server", benutzt.size, fehlend.size)
        var geladen = 0
        try {
            for (s in fehlend.toList()) {
                if (!OberflaecheRegeln.passtZumServer(s, kennungServer)) continue
                if (laden(s, if (sparsam) GROSS else null)) geladen++
                fehlend.remove(s)
            }
            val frist = System.currentTimeMillis() - if (sparsam) AUFFRISCHEN_SPARSAM_MS else AUFFRISCHEN_MS
            for (s in benutzt.toList()) {
                if (OberflaecheRegeln.unveraenderlich(s) || s == OberflaecheRegeln.STARTSEITE) continue
                val eintrag = eintrag(s) ?: continue
                if (eintrag.e == null && eintrag.z > frist) continue
                val antwort = holen(s, eintrag.e)
                if (antwort.status == HttpURLConnection.HTTP_OK && brauchbar(s, antwort)) ablegen(s, antwort)
            }
        } catch (e: IOException) {
            Timber.i("$LOG Nachladen abgebrochen (%s)", e.message)
        }
        aufraeumen()
        Timber.i("$LOG %d Dateien für den nächsten Start abgelegt", geladen)
    }

    // --- Ablage ---------------------------------------------------------------------------------------------------------

    private fun datei(schluessel: String): File {
        val name = MessageDigest.getInstance("SHA-1").digest(schluessel.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(ordner, name)
    }

    private fun kopfdatei(datei: File) = File(datei.path + ".json")

    private fun eintrag(schluessel: String): Eintrag? {
        val datei = datei(schluessel)
        val kopf = kopfdatei(datei)
        if (datei.isFile && kopf.isFile) {
            runCatching { json.decodeFromString<Eintrag>(kopf.readText()) }.getOrNull()?.let { return it }
        }
        return mitgeliefert[schluessel]
    }

    private fun vorhanden(schluessel: String) = eintrag(schluessel) != null

    private fun oeffnen(schluessel: String): Pair<Eintrag, InputStream>? {
        val eintrag = eintrag(schluessel) ?: return null
        return try {
            if (eintrag.d.isEmpty()) {
                val datei = datei(schluessel)
                // „zuletzt benutzt“ für aufraeumen(), höchstens einmal am Tag schreiben
                val jetzt = System.currentTimeMillis()
                if (jetzt - datei.lastModified() > TAG_MS) datei.setLastModified(jetzt)
                eintrag to datei.inputStream().buffered()
            } else {
                eintrag to context.assets.open("$ASSETS/${eintrag.d}")
            }
        } catch (e: IOException) {
            Timber.w("$LOG %s nicht lesbar: %s", schluessel, e.message)
            null
        }
    }

    private fun ablegen(schluessel: String, antwort: Antwort) {
        val datei = datei(schluessel)
        val eintrag = Eintrag(t = antwort.typ, e = antwort.etag, c = antwort.cors, z = System.currentTimeMillis())
        // Erst vollständig schreiben, dann umbenennen: ein Abbruch hinterlässt nie eine halbe Datei
        val neu = File(datei.path + ".neu").apply { writeBytes(antwort.daten) }
        val kopfNeu = File(datei.path + ".json.neu").apply { writeText(json.encodeToString(Eintrag.serializer(), eintrag)) }
        if (!neu.renameTo(datei) || !kopfNeu.renameTo(kopfdatei(datei))) throw IOException("Ablegen von $schluessel")
    }

    private fun aufraeumen() {
        val grenze = System.currentTimeMillis() - AUFHEBEN_MS
        for (f in ordner.listFiles().orEmpty()) {
            if (f.name.endsWith(".json")) continue
            if (f.lastModified() < grenze) {
                f.delete()
                kopfdatei(f).delete()
            }
        }
    }

    // --- Netz -----------------------------------------------------------------------------------------------------------

    private class Antwort(val status: Int, val typ: String, val etag: String?, val cors: Boolean, val daten: ByteArray)

    private fun netz(): NetworkCapabilities? {
        val cm = context.getSystemService<ConnectivityManager>() ?: return null
        return cm.getNetworkCapabilities(cm.activeNetwork ?: return null)
    }

    private fun laden(schluessel: String, hoechstens: Long?): Boolean {
        val antwort = holen(schluessel, null, hoechstens)
        if (!brauchbar(schluessel, antwort)) return false
        ablegen(schluessel, antwort)
        return true
    }

    /** Inhaltstyp muss zur Endung passen – sonst landete z. B. eine Fehlerseite als Skript im Speicher. */
    private fun brauchbar(schluessel: String, a: Antwort): Boolean {
        if (a.status != HttpURLConnection.HTTP_OK || a.daten.isEmpty()) return false
        val pfad = schluessel.substringBefore('?')
        return when {
            pfad.endsWith(".css") -> "css" in a.typ
            pfad.endsWith(".js") || pfad.endsWith("ClientScript") || pfad.endsWith("/script") -> "javascript" in a.typ
            else -> "html" !in a.typ
        }
    }

    private fun holen(schluessel: String, etag: String?, hoechstens: Long? = null): Antwort {
        val adresse = if (schluessel.startsWith("https://")) schluessel else basis + schluessel
        val v = URL(adresse).openConnection() as HttpURLConnection
        try {
            v.connectTimeout = VERBINDEN_MS
            v.readTimeout = LESEN_MS
            v.instanceFollowRedirects = false
            v.useCaches = false
            etag?.let { v.setRequestProperty("If-None-Match", it) }
            val status = v.responseCode
            val typ = v.contentType?.substringBefore(';')?.trim()?.lowercase() ?: "application/octet-stream"
            val cors = v.getHeaderField("Access-Control-Allow-Origin") != null
            val zuGross = hoechstens != null && v.contentLengthLong > hoechstens
            val daten = if (status == HttpURLConnection.HTTP_OK && !zuGross) v.inputStream.use { it.readBytes() } else LEER
            return Antwort(status, typ, v.getHeaderField("ETag"), cors, daten)
        } finally {
            v.disconnect()
        }
    }

    companion object {
        private const val LOG = "KinoLel-Oberfläche:"
        private const val ASSETS = "oberflaeche"
        private const val VERSUCHE = 2
        private const val VERBINDEN_MS = 12_000
        private const val LESEN_MS = 25_000
        private const val GROSS = 300_000L
        private const val TAG_MS = 24 * 3_600_000L
        private const val AUFFRISCHEN_MS = TAG_MS
        private const val AUFFRISCHEN_SPARSAM_MS = 7 * TAG_MS
        private const val AUFHEBEN_MS = 45 * TAG_MS
        private val LEER = ByteArray(0)

        @Volatile private var einzige: Oberflaeche? = null

        fun von(context: Context): Oberflaeche =
            einzige ?: synchronized(this) { einzige ?: Oberflaeche(context.applicationContext).also { einzige = it } }
    }
}
