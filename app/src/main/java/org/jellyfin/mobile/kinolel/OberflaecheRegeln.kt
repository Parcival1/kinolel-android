package org.jellyfin.mobile.kinolel

import java.net.URI

/**
 * KinoLel (Lel 30.12.2026: „… dass möglichst wenig vom Server geladen werden muss, wenn man die App startet“):
 * Regeln, welche Dateien der Oberfläche die App selbst liefern darf. Reine Funktionen ohne Android (Unit-Test).
 *
 * Nur öffentliche, für alle gleiche Dateien (Skripte, Stile, Schriften, Symbole). Nie Daten, Bilder von Titeln oder
 * Adressen mit Zugangsdaten.
 */
object OberflaecheRegeln {
    const val STARTSEITE = "/web/index.html"
    private val startpfade = setOf("", "/", "/web", "/web/", STARTSEITE)
    private val webEndung = Regex("""\.(js|css|woff2?|ttf|svg|png|ico)$""")
    private val pluginDatei = Regex(
        """^/(MediaBar|HoverTrailer|GetAvatar|PluginPages|HomeScreen|InPlayerPreview|JellyfinEnhanced)/""" +
            """([^?]*\.(js|css|woff2|svg)|ClientScript|script)$""",
    )
    private val geheim = Regex("""(api_?key|token|userid|deviceid)=""", RegexOption.IGNORE_CASE)
    private val wegwerf = Regex("""[?&](deferred|ts)=[^&?]*""")
    private val pruefsummeImNamen = Regex("""\.[0-9a-f]{16,}\.""")
    private val webpackAbfrage = Regex("""^[0-9a-f]{16,}$""")
    private val bauKennung = Regex("""runtime\.bundle\.js\?([0-9a-f]{16,})""")
    private val verweis = Regex("""(?:src|href)="([^"]+)"""")

    /** Schlüssel, unter dem eine Datei abgelegt wird – oder null, wenn sie immer vom Server kommen muss. */
    fun schluessel(adresse: String, server: String): String? {
        val ohneAnker = adresse.substringBefore('#')
        if (!ohneAnker.startsWith("https://")) return null
        val rest = ohneAnker.removePrefix("https://")
        val host = rest.substringBefore('/').substringBefore('?').lowercase()
        val pfadUndFrage = rest.removePrefix(rest.substringBefore('/'))
        val pfad = pfadUndFrage.substringBefore('?')
        val frage = pfadUndFrage.removePrefix(pfad)
        if (geheim.containsMatchIn(frage)) return null
        if (host == "fonts.gstatic.com") return if (pfad.endsWith(".woff2")) ohneAnker else null
        if (host != server.lowercase()) return null
        if (pfad in startpfade) return STARTSEITE
        val erlaubt = when {
            pfad.startsWith("/web/kinolel/pwa/") -> false
            pfad.startsWith("/web/") -> webEndung.containsMatchIn(pfad)
            else -> pluginDatei.matches(pfad)
        }
        return if (erlaubt) pfad + wegwerf.replace(frage, "") else null
    }

    /** Ändert sich der Inhalt, ändert sich auch die Adresse → nie nachfragen. */
    fun unveraenderlich(schluessel: String): Boolean {
        if (schluessel == STARTSEITE) return false
        val frage = schluessel.substringAfter('?', "")
        return schluessel.startsWith("https://") || pruefsummeImNamen.containsMatchIn(schluessel.substringBefore('?')) ||
            webpackAbfrage.matches(frage) || Regex("""(^|&)v=[^&]+""").containsMatchIn(frage)
    }

    /** Kennung des Jellyfin-Web-Standes, zu dem eine index.html gehört. */
    fun kennung(startseite: String): String? = bauKennung.find(startseite)?.groupValues?.get(1)

    /**
     * `x.bundle.js?<Kennung>`: Der Server liefert unter diesem Namen immer den NEUEN Inhalt, auch wenn eine alte Kennung
     * dransteht. Eine Datei darf nur abgelegt werden, wenn ihre Kennung zum Stand des Servers passt.
     */
    fun passtZumServer(schluessel: String, kennungServer: String?): Boolean {
        val frage = schluessel.substringAfter('?', "")
        return !webpackAbfrage.matches(frage) || !schluessel.startsWith("/web/") || frage == kennungServer
    }

    /** Ist das wirklich die KinoLel-Startseite (und nicht z. B. die Anmeldeseite eines Hotel-WLANs)? */
    fun istStartseite(text: String): Boolean =
        kennung(text) != null && "main.jellyfin.bundle.js" in text && "kinolel-lade" in text

    /** Dateien von /web/, auf die eine index.html verweist (müssen da sein, bevor sie benutzt wird). */
    fun benoetigt(startseite: String, server: String): List<String> =
        verweis.findAll(startseite).map { it.groupValues[1].replace("&amp;", "&") }
            .filterNot { it.startsWith("data:") || "/manifest" in it }
            .mapNotNull { v -> runCatching { URI("https://$server$STARTSEITE").resolve(v).toString() }.getOrNull() }
            .mapNotNull { schluessel(it, server) }
            .filter { it.startsWith("/web/") && it != STARTSEITE && !it.endsWith(".ico") }
            .distinct().toList()
}
