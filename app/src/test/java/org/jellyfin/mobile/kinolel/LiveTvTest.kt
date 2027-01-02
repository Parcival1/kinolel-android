package org.jellyfin.mobile.kinolel

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/** KinoLel (Lel 01./02.01.2027): Live-Leiste – „Live“ oder Abstand „-1:23“ */
class LiveTvTest : FunSpec({
    test("normale Wiedergabe bleibt live, auch wenn das Netz hakt") {
        var uhr = 100_000L
        val stand = LiveStand { uhr }
        stand.melde(2_000, angehalten = false)
        uhr += 60_000
        stand.melde(62_000, angehalten = false)
        stand.istLive(62_000) shouldBe true
        stand.ende(62_000) shouldBe 62_000
        repeat(24) { // 12 s Nachladen
            uhr += 500
            stand.melde(62_000, angehalten = false)
        }
        stand.istLive(62_000) shouldBe true
    }

    test("Zurückspulen liegt hinter live, der Sprung zurück ist wieder live") {
        var uhr = 0L
        val stand = LiveStand { uhr }
        stand.melde(30_000, angehalten = false)
        stand.gespult()
        stand.melde(20_000, angehalten = false)
        LiveStand.abstand(stand.hinter(20_000)) shouldBe "-0:10"
        uhr = 15_000
        stand.melde(35_000, angehalten = false)
        stand.hinter(35_000) shouldBe 10_000
        stand.ende(35_000) shouldBe 45_000
        stand.gespult()
        stand.angekommen(44_000)
        stand.melde(44_000, angehalten = false)
        stand.istLive(44_000) shouldBe true
    }

    test("Pause: Abstand wächst und bleibt nach dem Weiterspielen") {
        var uhr = 0L
        val stand = LiveStand { uhr }
        stand.melde(30_000, angehalten = false)
        stand.melde(30_000, angehalten = true)
        uhr = 23_000
        stand.melde(30_000, angehalten = true)
        LiveStand.abstand(stand.hinter(30_000)) shouldBe "-0:23"
        stand.melde(30_000, angehalten = false)
        uhr = 33_000
        stand.melde(40_000, angehalten = false)
        LiveStand.abstand(stand.hinter(40_000)) shouldBe "-0:23"
    }

    test("kurze Pause zählt nicht") {
        var uhr = 0L
        val stand = LiveStand { uhr }
        stand.melde(30_000, angehalten = false)
        stand.melde(30_000, angehalten = true)
        uhr = 2_000
        stand.melde(30_000, angehalten = false)
        stand.istLive(30_000) shouldBe true
        uhr = 62_000
        stand.melde(90_000, angehalten = false)
        stand.hinter(90_000) shouldBe 0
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
