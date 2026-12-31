package org.jellyfin.mobile.ui.screens.downloads

import android.text.format.Formatter
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Divider
import androidx.compose.material.DropdownMenu
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Switch
import androidx.compose.material.SwitchDefaults
import androidx.compose.material.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import org.jellyfin.mobile.R
import org.jellyfin.mobile.data.entity.DownloadEntity
import org.jellyfin.mobile.data.entity.DownloadFiles
import org.jellyfin.mobile.kinolel.AutoNachladen
import org.jellyfin.mobile.kinolel.SerienCover
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemKind
import org.koin.compose.koinInject
import java.io.File
import java.util.UUID

/** Gehört in die Kategorie „Serien“ (alles andere steht unter „Filme“) */
val DownloadEntity.istFolge: Boolean get() = item.type == BaseItemKind.EPISODE && item.seriesId != null

/** Downloads nach Serie und Staffel sortiert */
data class SerienGruppe(val id: UUID, val name: String, val staffeln: List<Pair<Int?, List<DownloadFiles>>>) {
    val folgen get() = staffeln.flatMap { it.second }

    companion object {
        fun bilden(downloads: List<DownloadFiles>): List<SerienGruppe> = downloads
            .filter { it.download.istFolge }
            .groupBy { it.download.item.seriesId!! }
            .map { (id, folgen) ->
                SerienGruppe(
                    id = id,
                    name = folgen.firstNotNullOfOrNull { it.download.item.seriesName }.orEmpty(),
                    staffeln = folgen
                        .groupBy { it.download.item.parentIndexNumber }
                        // Extras (Staffel 0) und Folgen ohne Staffel ans Ende
                        .toSortedMap(compareBy { nummer -> nummer?.takeIf { it > 0 } ?: Int.MAX_VALUE })
                        .map { (nummer, liste) ->
                            nummer to liste.sortedWith(compareBy({ it.download.item.indexNumber ?: Int.MAX_VALUE }, { it.download.item.name }))
                        },
                )
            }
            .sortedBy { it.name.lowercase() }
    }
}

/**
 * KinoLel (Lel 31.12.2026): „die Serien sollen unter dem seriencover in staffeln sortiert sein“. Antippen klappt eine Serie auf
 * und zu; langes Drücken auf Serie oder Staffel wählt alle ihre Folgen aus (zum Löschen).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SerienDownloads(
    gruppen: List<SerienGruppe>,
    onOpen: (DownloadEntity) -> Unit,
    onDownload: (DownloadEntity) -> Unit,
    onDelete: (DownloadEntity) -> Unit,
    selection: Set<Long>,
    onToggleSelection: (DownloadEntity) -> Unit,
    modifier: Modifier = Modifier,
) {
    val selectionMode = selection.isNotEmpty()
    // Eine einzige Serie ist gleich offen, mehrere zeigen zuerst nur ihre Cover
    val umgeschaltet = remember { mutableStateSetOf<UUID>() }
    val alleWaehlen = { folgen: List<DownloadFiles> ->
        val fehlt = folgen.filter { it.download.id !in selection }
        (fehlt.ifEmpty { folgen }).forEach { onToggleSelection(it.download) }
    }

    LazyColumn(modifier = modifier) {
        gruppen.forEach { gruppe ->
            val offen = (gruppen.size == 1) != (gruppe.id in umgeschaltet)
            item(key = "serie-${gruppe.id}") {
                SerienKopf(
                    gruppe = gruppe,
                    offen = offen,
                    modifier = Modifier.combinedClickable(
                        onClick = {
                            when {
                                selectionMode -> alleWaehlen(gruppe.folgen)
                                gruppe.id in umgeschaltet -> umgeschaltet.remove(gruppe.id)
                                else -> umgeschaltet.add(gruppe.id)
                            }
                        },
                        onLongClick = { alleWaehlen(gruppe.folgen) },
                    ),
                )
            }
            if (offen) gruppe.staffeln.forEach { (nummer, folgen) ->
                item(key = "staffel-${gruppe.id}-$nummer") {
                    Text(
                        text = if (nummer != null && nummer > 0) stringResource(R.string.kinolel_dl_staffel, nummer) else stringResource(R.string.kinolel_dl_extras),
                        style = MaterialTheme.typography.subtitle1,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF9AA4FF),
                        modifier = Modifier
                            .fillMaxWidth()
                            .combinedClickable(
                                onClick = { if (selectionMode) alleWaehlen(folgen) },
                                onLongClick = { alleWaehlen(folgen) },
                            )
                            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
                    )
                }
                items(folgen, key = { it.download.id }) { folge ->
                    val item = folge.download.item
                    DownloadItem(
                        downloadFiles = folge,
                        titel = listOfNotNull(item.indexNumber?.let { "$it." }, item.name).joinToString(" "),
                        onOpen = { onOpen(folge.download) },
                        onDownload = { onDownload(folge.download) },
                        onDelete = { onDelete(folge.download) },
                        onToggleSelection = { onToggleSelection(folge.download) },
                        isSelected = folge.download.id in selection,
                        selectionMode = selectionMode,
                    )
                }
            }
            item(key = "ende-${gruppe.id}") { Divider(modifier = Modifier.padding(top = 4.dp)) }
        }
    }
}

@Composable
private fun SerienKopf(gruppe: SerienGruppe, offen: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val api: ApiClient = koinInject()
    val cover by produceState<File?>(SerienCover.datei(context, gruppe.id).takeIf { it.length() > 0 }, gruppe.id) {
        if (value == null) value = SerienCover.sicherstellen(context, api, gruppe.id)
    }
    val groesse = gruppe.folgen.sumOf { folge -> folge.files.sumOf { it.size } }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize()
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        AsyncImage(
            model = cover,
            placeholder = painterResource(R.drawable.ic_local_movies_white_64),
            fallback = painterResource(R.drawable.ic_local_movies_white_64),
            error = painterResource(R.drawable.ic_local_movies_white_64),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(width = 80.dp, height = 120.dp)
                .clip(RoundedCornerShape(10.dp)),
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 16.dp),
        ) {
            Text(gruppe.name, style = MaterialTheme.typography.h6, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                text = listOf(
                    pluralStringResource(R.plurals.kinolel_dl_staffeln, gruppe.staffeln.size, gruppe.staffeln.size),
                    pluralStringResource(R.plurals.kinolel_dl_folgenzahl, gruppe.folgen.size, gruppe.folgen.size),
                    Formatter.formatShortFileSize(context, groesse),
                ).joinToString(" · "),
                style = MaterialTheme.typography.body2,
                color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
                modifier = Modifier.padding(top = 4.dp),
            )
            NachladenWahl(gruppe.id)
        }
        Icon(
            imageVector = if (offen) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
            contentDescription = stringResource(if (offen) R.string.kinolel_dl_zuklappen else R.string.kinolel_dl_aufklappen),
        )
    }
}

/** Einstellung für alle Serien (oben im Reiter „Serien“) */
@Composable
fun NachladenSchalter(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val stand by AutoNachladen.stand.collectAsState()
    val an = remember(stand) { AutoNachladen.global(context) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .clickable { AutoNachladen.globalSetzen(context, !an) }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.kinolel_nl_titel), style = MaterialTheme.typography.subtitle1)
            Text(
                text = stringResource(R.string.kinolel_nl_text),
                style = MaterialTheme.typography.body2,
                color = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
            )
        }
        Switch(
            checked = an,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(checkedThumbColor = Color(0xFF9AA4FF)),
            modifier = Modifier.padding(start = 12.dp),
        )
    }
}

/** Einstellung für eine Serie: wie eingestellt, immer oder nie */
@Composable
private fun NachladenWahl(serie: UUID) {
    val context = LocalContext.current
    val stand by AutoNachladen.stand.collectAsState()
    val wahl = remember(stand, serie) { AutoNachladen.wahl(context, serie) }
    var offen by remember { mutableStateOf(false) }
    val standard = stringResource(
        R.string.kinolel_nl_standard,
        stringResource(if (remember(stand) { AutoNachladen.global(context) }) R.string.kinolel_nl_an else R.string.kinolel_nl_aus),
    )
    val namen = mapOf(
        AutoNachladen.Wahl.STANDARD to standard,
        AutoNachladen.Wahl.AN to stringResource(R.string.kinolel_nl_an),
        AutoNachladen.Wahl.AUS to stringResource(R.string.kinolel_nl_aus),
    )
    Box {
        Text(
            text = stringResource(R.string.kinolel_nl_serie, namen.getValue(wahl)),
            style = MaterialTheme.typography.body2,
            color = Color(0xFF9AA4FF),
            modifier = Modifier
                .clickable { offen = true }
                .padding(vertical = 8.dp),
        )
        DropdownMenu(expanded = offen, onDismissRequest = { offen = false }) {
            namen.forEach { (eintrag, name) ->
                DropdownMenuItem(
                    onClick = {
                        AutoNachladen.wahlSetzen(context, serie, eintrag)
                        offen = false
                    },
                ) { Text(name, fontWeight = if (eintrag == wahl) FontWeight.Bold else FontWeight.Normal) }
            }
        }
    }
}
