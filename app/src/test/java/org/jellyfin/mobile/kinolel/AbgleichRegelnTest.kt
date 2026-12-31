package org.jellyfin.mobile.kinolel

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.jellyfin.mobile.kinolel.AbgleichRegeln.Senden
import org.jellyfin.mobile.kinolel.AbgleichRegeln.Stand

/** KinoLel (Lel 31.12.2026): offline Gesehenes nachmelden, ohne einen neueren Stand vom Fernseher zu überschreiben */
class AbgleichRegelnTest : FunSpec({
    val zehn = 6_000_000_000L
    val zwanzig = 12_000_000_000L

    test("Handy ist neuer: Stelle melden, Haken nie wegnehmen") {
        AbgleichRegeln.entscheiden(Stand(zehn, false, 2_000_000), Stand(zwanzig, true, 1_000_000)) shouldBe Senden(zehn, null)
    }
    test("offline zu Ende geschaut") {
        AbgleichRegeln.entscheiden(Stand(0, true, 2_000_000), Stand(zehn, false, 1_000_000)) shouldBe Senden(0, true)
    }
    test("Server ist neuer: Stelle behalten") {
        AbgleichRegeln.entscheiden(Stand(zehn, false, 1_000_000), Stand(zwanzig, false, 2_000_000)) shouldBe null
    }
    test("Server ist neuer, aber offline zu Ende geschaut: nur der Haken") {
        AbgleichRegeln.entscheiden(Stand(0, true, 1_000_000), Stand(zwanzig, false, 2_000_000)) shouldBe Senden(null, true)
        AbgleichRegeln.entscheiden(Stand(0, true, 1_000_000), Stand(0, true, 2_000_000)) shouldBe null
    }
    test("kleine Uhr-Unterschiede zählen nicht") {
        AbgleichRegeln.entscheiden(Stand(zehn, false, 1_000_000), Stand(zwanzig, false, 1_050_000)) shouldBe Senden(zehn, null)
    }
})
