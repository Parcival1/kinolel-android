package org.jellyfin.mobile.kinolel

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/** KinoLel (Lel 01./02.01.2027): Live-Leiste – „Live“ oder Abstand „-1:23“ */
class LiveTvTest : FunSpec({
    test("normale Wiedergabe bleibt live, auch wenn der Player beim Start erst aufholt") {
        var uhr = 100_000L
        val stand = LiveStand { uhr }
        stand.melde(0, spielt = false)
        stand.melde(2_000, spielt = true)
        uhr += 3_000 // 2 s Nachladen gleich am Anfang
        stand.melde(3_000, spielt = true)
        stand.hinter(3_000) shouldBe 0
        uhr += 60_000
        stand.melde(63_000, spielt = true)
        stand.istLive(63_000) shouldBe true
        stand.ende(63_000) shouldBe 63_000
    }

    test("Pause und Zurückspulen liegen hinter live, der Sprung zurück ist wieder live") {
        var uhr = 0L
        val stand = LiveStand { uhr }
        stand.melde(5_000, spielt = true)
        uhr = 30_000
        stand.istLive(35_000) shouldBe true
        uhr = 53_000 // 23 s Pause
        stand.melde(35_000, spielt = false)
        stand.istLive(35_000) shouldBe false
        LiveStand.abstand(stand.hinter(35_000)) shouldBe "-0:23"
        stand.ende(35_000) shouldBe 58_000
        stand.gespult()
        stand.angekommen(56_000)
        stand.istLive(56_000) shouldBe true
    }

    test("gleich nach dem Einschalten zurückgespult zählt nicht als live") {
        var uhr = 0L
        val stand = LiveStand { uhr }
        stand.melde(12_000, spielt = true)
        uhr = 2_000
        stand.gespult()
        stand.melde(4_000, spielt = true)
        stand.hinter(4_000) shouldBe 10_000
    }

    test("Abstand wie beim ZDF") {
        LiveStand.abstand(83_000) shouldBe "-1:23"
        LiveStand.abstand(9_600) shouldBe "-0:10"
        LiveStand.abstand(3_723_000) shouldBe "-1:02:03"
    }

    test("Auflösungen nur bis zur Höhe des Senders") {
        LiveStufe.bis(720).map { it.hoehe } shouldBe listOf(720, 540, 432)
        LiveStufe.bis(1080).first().datenrate shouldBe 8_000_000
    }
})
