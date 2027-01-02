package org.jellyfin.mobile.kinolel

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.TrickplayInfoDto
import java.io.File
import java.util.UUID

/** KinoLel (Lel 02.01.2027): Vorschaubilder – richtige Tafel und richtiges Bild zur Stelle im Film */
class BildtafelnTest : FunSpec({
    val quelle = UUID.fromString("348d0758-0000-0000-0000-000000000001")
    val info = TrickplayInfoDto(width = 320, height = 180, tileWidth = 10, tileHeight = 10, thumbnailCount = 614, interval = 10_000, bandwidth = 0)
    val tafeln = Bildtafeln(info, quelle, quelle, File("."))

    test("614 Bilder zu je 100 sind sieben Tafeln") {
        tafeln.anzahl shouldBe 7
    }

    test("Stelle im Film -> Bild und Tafel") {
        tafeln.bildBei(0) shouldBe 0
        tafeln.bildBei(19_999) shouldBe 1
        tafeln.tafelVon(tafeln.bildBei(1_005_000)) shouldBe 1
        tafeln.bildBei(99_999_999) shouldBe 613 // hinter dem letzten Bild
    }

    test("Angaben nur zu genau dieser Datei, mit und ohne Striche") {
        val item = BaseItemDto(
            id = quelle,
            type = BaseItemKind.MOVIE,
            trickplay = mapOf("348d0758000000000000000000000001" to mapOf("320" to info)),
        )
        Vorschaubilder.angaben(item, "348d0758000000000000000000000001") shouldBe info
        Vorschaubilder.angaben(item, quelle.toString()) shouldBe info
        Vorschaubilder.angaben(item, "00000000000000000000000000000002") shouldBe null
        Vorschaubilder.angaben(null, quelle.toString()) shouldBe null
    }
})
