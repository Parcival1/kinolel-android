package org.jellyfin.mobile.kinolel

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/** KinoLel (Lel 30.12.2026): Oberfläche aus der App – was darf aus dem Speicher kommen, was nie? */
class OberflaecheRegelnTest : FunSpec({
    val h = "kinolel.de"
    val kennung = "8ae2bfeb4afd006c3a0d"
    fun s(adresse: String) = OberflaecheRegeln.schluessel(adresse, h)

    test("Startseite in allen Schreibweisen") {
        for (a in listOf("https://kinolel.de", "https://kinolel.de/", "https://kinolel.de/web/", "https://kinolel.de/web/index.html#/home")) {
            s(a) shouldBe OberflaecheRegeln.STARTSEITE
        }
    }

    test("Hauptdatei: Zeitstempel zählt nicht zum Schlüssel") {
        val erwartet = "/web/main.jellyfin.bundle.js?$kennung"
        s("https://kinolel.de/web/main.jellyfin.bundle.js?$kennung") shouldBe erwartet
        s("https://kinolel.de/web/main.jellyfin.bundle.js?$kennung?deferred=true") shouldBe erwartet
        s("https://kinolel.de/web/main.jellyfin.bundle.js?$kennung?deferred=true&ts=1798655778490") shouldBe erwartet
    }

    test("Daten, Bilder, fremde Seiten und Zugangsdaten nie") {
        for (a in listOf(
            "https://kinolel.de/System/Info",
            "https://kinolel.de/Items/0123/Images/Primary?tag=1",
            "https://kinolel.de/web/config.json",
            "https://kinolel.de/web/kinolel/apps.json",
            "https://kinolel.de/web/kinolel/qc.html?code=123456",
            "https://kinolel.de/JellyfinEnhanced/public-config",
            "https://kinolel.de/JellyfinEnhanced/bootstrap?_=1",
            "https://kinolel.de/web/x.js?api_key=geheim",
            "https://kinolel.de/HomeScreen/Sections?UserId=1",
            "http://kinolel.de/web/x.js",
            "https://kinolel.de.example.org/web/x.js",
            "https://example.org/web/x.js",
        )) {
            s(a) shouldBe null
        }
    }

    test("Plugin-Dateien und Schrift") {
        s("https://kinolel.de/MediaBar/slideshowpure.js") shouldBe "/MediaBar/slideshowpure.js"
        s("https://kinolel.de/HoverTrailer/ClientScript") shouldBe "/HoverTrailer/ClientScript"
        s("https://kinolel.de/JellyfinEnhanced/bundle.js?g=core&v=1") shouldBe "/JellyfinEnhanced/bundle.js?g=core&v=1"
        s("https://fonts.gstatic.com/s/a/v1/b.woff2") shouldBe "https://fonts.gstatic.com/s/a/v1/b.woff2"
    }

    test("Unveränderlich nur mit Prüfsumme oder Version") {
        OberflaecheRegeln.unveraenderlich("/web/home.6f5c86d430f38b204798.chunk.js") shouldBe true
        OberflaecheRegeln.unveraenderlich("/web/runtime.bundle.js?$kennung") shouldBe true
        OberflaecheRegeln.unveraenderlich("/web/kinolel/kinolel.js?v=1795456551") shouldBe true
        OberflaecheRegeln.unveraenderlich("/web/kinolel/css/elegantfin.css") shouldBe false
        OberflaecheRegeln.unveraenderlich("/MediaBar/slideshowpure.js") shouldBe false
        OberflaecheRegeln.unveraenderlich(OberflaecheRegeln.STARTSEITE) shouldBe false
    }

    test("Alte Kennung nie mit neuem Inhalt ablegen") {
        OberflaecheRegeln.passtZumServer("/web/runtime.bundle.js?$kennung", kennung) shouldBe true
        OberflaecheRegeln.passtZumServer("/web/runtime.bundle.js?$kennung", "ffffffffffffffffffff") shouldBe false
        OberflaecheRegeln.passtZumServer("/web/runtime.bundle.js?$kennung", null) shouldBe false
        OberflaecheRegeln.passtZumServer("/web/home.6f5c86d430f38b204798.chunk.js", null) shouldBe true
        OberflaecheRegeln.passtZumServer("/MediaBar/slideshowpure.js", null) shouldBe true
    }

    test("Startseite erkennen und benötigte Dateien finden") {
        val seite = """<html><link href="favicon.bc8d51405ec040305a87.ico"><link rel="manifest" href="kinolel/pwa/manifest.json">
            <script defer="defer" src="runtime.bundle.js?$kennung"></script><script src="main.jellyfin.bundle.js?$kennung"></script>
            <script src="../MediaBar/slideshowpure.js"></script><script src="/PluginPages/inject.js?v=3.0.3.0"></script>
            <img src="data:image/png;base64,AAAA"><div id="kinolel-lade"></div>
            <script defer="defer" src="kinolel/kinolel.js?v=1795456551"></script></html>"""
        OberflaecheRegeln.istStartseite(seite) shouldBe true
        OberflaecheRegeln.istStartseite("<html>WLAN-Anmeldung</html>") shouldBe false
        OberflaecheRegeln.kennung(seite) shouldBe kennung
        OberflaecheRegeln.benoetigt(seite, h) shouldBe listOf(
            "/web/runtime.bundle.js?$kennung",
            "/web/main.jellyfin.bundle.js?$kennung",
            "/web/kinolel/kinolel.js?v=1795456551",
        )
    }
})
