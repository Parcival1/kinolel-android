package org.jellyfin.mobile.kinolel

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.jellyfin.mobile.kinolel.NachladeRegeln.Folge
import java.util.UUID

/** KinoLel (Lel 31.12.2026): im WLAN so viele Folgen nachladen, wie offline geschaut wurden */
class NachladeRegelnTest : FunSpec({
    val ids = List(8) { UUID(0, it.toLong()) }
    fun folgen(gesehen: Set<Int> = emptySet(), vorhanden: Set<Int> = emptySet()) =
        ids.mapIndexed { i, id -> Folge(id, i in gesehen, i in vorhanden) }

    test("zwei geschaut: die nächsten zwei, die noch fehlen") {
        NachladeRegeln.auswaehlen(folgen(vorhanden = setOf(0, 1, 2)), setOf(ids[0], ids[1])) shouldBe listOf(ids[3], ids[4])
    }
    test("schon gesehene Folgen überspringen") {
        NachladeRegeln.auswaehlen(folgen(gesehen = setOf(2), vorhanden = setOf(1)), setOf(ids[1])) shouldBe listOf(ids[3])
    }
    test("am Ende der Serie gibt es nichts mehr") {
        NachladeRegeln.auswaehlen(folgen(), setOf(ids[7])) shouldBe emptyList()
        NachladeRegeln.auswaehlen(folgen(), setOf(UUID(9, 9))) shouldBe emptyList()
    }
    test("nur so viele, wie Platz ist") {
        NachladeRegeln.passend(listOf(400, 400, 400), 1000, 100) shouldBe 2
        NachladeRegeln.passend(listOf(400), 450, 100) shouldBe 0
        NachladeRegeln.passend(emptyList(), 450, 100) shouldBe 0
    }
})
