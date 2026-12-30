package org.jellyfin.mobile.kinolel

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/** KinoLel (Lel 30.12.2026): Tonspur wechseln ohne Ladebildschirm – richtige Stücke der HLS-Liste vorbereiten */
class SpurwechselTest : FunSpec({
    val haupt = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\nmain.m3u8?a=1\n"
    val medien = "#EXTM3U\n#EXT-X-MAP:URI=\"hls1/main/-1.mp4?x=1\"\n" +
        (0..5).joinToString("") { "#EXTINF:6.0, nodesc\nhls1/main/$it.mp4?x=1\n" } + "#EXT-X-ENDLIST\n"

    test("Hauptliste verweist auf die Medienliste") {
        Spurwechsel.medienliste(haupt) shouldBe "main.m3u8?a=1"
        Spurwechsel.medienliste(medien) shouldBe null
    }

    test("Kopfstück und Stücke ab der laufenden Stelle") {
        Spurwechsel.stuecke(medien, 13.0, 2) shouldBe listOf(
            Spurwechsel.Stueck("hls1/main/-1.mp4?x=1", 0.0),
            Spurwechsel.Stueck("hls1/main/2.mp4?x=1", 18.0),
            Spurwechsel.Stueck("hls1/main/3.mp4?x=1", 24.0),
        )
    }

    test("hinter dem Ende gibt es nichts vorzubereiten") {
        Spurwechsel.stuecke(medien, 99.0) shouldBe listOf(Spurwechsel.Stueck("hls1/main/-1.mp4?x=1", 0.0))
    }
})
