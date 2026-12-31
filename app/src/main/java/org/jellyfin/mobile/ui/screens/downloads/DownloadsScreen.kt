package org.jellyfin.mobile.ui.screens.downloads

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material.Card
import androidx.compose.material.DropdownMenu
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Icon
import androidx.compose.material.IconButton
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Scaffold
import androidx.compose.material.Tab
import androidx.compose.material.TabRow
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.material.TopAppBar
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.jellyfin.mobile.R
import org.jellyfin.mobile.data.entity.DownloadEntity
import org.jellyfin.mobile.kinolel.OfflineHelfer
import androidx.compose.ui.platform.LocalContext
import android.text.format.Formatter
import org.jellyfin.mobile.downloads.DownloadsViewModel

@Composable
fun DownloadsScreen(
    viewModel: DownloadsViewModel = viewModel(),
    onBackPressed: () -> Unit = {},
) {
    val downloads by viewModel.downloads.collectAsState()
    val storageLocation by viewModel.storageLocation.collectAsState()
    val storageLocationAccessible by viewModel.storageLocationAccessible.collectAsState()
    val selection = remember { mutableStateSetOf<Long>() }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    // KinoLel: einzelnen Download über den Papierkorb in der Zeile löschen
    var einzelLoeschen by remember { mutableStateOf<DownloadEntity?>(null) }
    var showMenu by remember { mutableStateOf(false) }
    // KinoLel: 0 = Filme, 1 = Serien; null = noch nicht gewählt
    var gewaehlterReiter by rememberSaveable { mutableStateOf<Int?>(null) }

    val selectionMode = selection.isNotEmpty()

    val storageLocationPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) viewModel.changeStorageLocation(uri)
    }

    BackHandler(enabled = selectionMode) {
        selection.clear()
    }

    if (showDeleteConfirm) {
        val downloadsToRemove = remember(selection, downloads) {
            downloads
                .map { it.download }
                .filter { it.id in selection }
        }
        DownloadRemoveDialog(
            downloads = downloadsToRemove,
            onConfirm = { keepLocalFiles ->
                downloadsToRemove.forEach { download ->
                    viewModel.removeDownload(download, deleteFiles = !keepLocalFiles)
                }
                selection.clear()
                showDeleteConfirm = false
            },
            onDismiss = { showDeleteConfirm = false },
        )
    }

    einzelLoeschen?.let { download ->
        DownloadRemoveDialog(
            downloads = listOf(download),
            onConfirm = {
                viewModel.removeDownload(download, deleteFiles = true)
                einzelLoeschen = null
            },
            onDismiss = { einzelLoeschen = null },
        )
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .systemBarsPadding(),
        topBar = {
            TopAppBar(
                title = {
                    AnimatedContent(
                        targetState = selectionMode,
                        transitionSpec = {
                            if (targetState) {
                                (slideInVertically { height -> height } + fadeIn()) togetherWith
                                    (slideOutVertically { height -> -height } + fadeOut())
                            } else {
                                (slideInVertically { height -> -height } + fadeIn()) togetherWith
                                    (slideOutVertically { height -> height } + fadeOut())
                            }
                        },
                        label = "TitleAnimation",
                    ) { isSelectionMode ->
                        if (isSelectionMode) {
                            Text(text = stringResource(R.string.selected_count, selection.size))
                        } else {
                            Text(text = stringResource(R.string.downloads))
                        }
                    }
                },
                navigationIcon = {
                    Crossfade(
                        targetState = selectionMode,
                        label = "NavIconAnimation",
                    ) { isSelectionMode ->
                        if (isSelectionMode) {
                            IconButton(
                                onClick = { selection.clear() },
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = null,
                                )
                            }
                        } else {
                            IconButton(
                                onClick = { onBackPressed() },
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                    contentDescription = null,
                                )
                            }
                        }
                    }
                },
                actions = {
                    Row {
                        AnimatedVisibility(
                            visible = selectionMode,
                            enter = fadeIn(),
                            exit = fadeOut(),
                        ) {
                            Row {
                                IconButton(onClick = { showDeleteConfirm = true }) {
                                    Icon(
                                        imageVector = Icons.Outlined.Delete,
                                        contentDescription = null,
                                    )
                                }

                                Box {
                                    IconButton(onClick = { showMenu = true }) {
                                        Icon(
                                            imageVector = Icons.Outlined.MoreVert,
                                            contentDescription = null,
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = showMenu,
                                        onDismissRequest = { showMenu = false },
                                    ) {
                                        // KinoLel: „Alle auswählen“ gilt für die sichtbare Kategorie
                                        val inFolgen = downloads.any { it.download.id in selection && it.download.istFolge }
                                        val sichtbar = downloads.filter { it.download.istFolge == inFolgen }
                                        if (selection.size < sichtbar.size) {
                                            DropdownMenuItem(
                                                onClick = {
                                                    selection.addAll(sichtbar.map { it.download.id })
                                                    showMenu = false
                                                },
                                            ) {
                                                Text(text = stringResource(R.string.select_all))
                                            }
                                        }

                                        if (selection.isNotEmpty()) {
                                            DropdownMenuItem(
                                                onClick = {
                                                    selection.clear()
                                                    showMenu = false
                                                },
                                            ) {
                                                Text(text = stringResource(R.string.deselect_all))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                backgroundColor = Color.Transparent,
            )
        },
        content = { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                if (storageLocation == null) {
                    StorageLocationNotSetCard(
                        onFix = { storageLocationPicker.launch(null) },
                        modifier = Modifier.padding(16.dp),
                    )
                } else if (!storageLocationAccessible) {
                    StorageLocationInaccessibleCard(
                        onFix = { storageLocationPicker.launch(null) },
                        modifier = Modifier.padding(16.dp),
                    )
                }

                // KinoLel: Speicherplatz (belegt durch Downloads / frei auf dem Gerät)
                val context = LocalContext.current
                val belegt = downloads.sumOf { d -> d.files.sumOf { it.size } }
                Text(
                    text = stringResource(
                        R.string.kinolel_dl_speicher,
                        Formatter.formatShortFileSize(context, belegt),
                        Formatter.formatShortFileSize(context, OfflineHelfer.freierSpeicher(context)),
                    ),
                    style = MaterialTheme.typography.body2,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )

                if (downloads.isEmpty()) {
                    DownloadsEmpty(modifier = Modifier.weight(1f))
                } else {
                    // KinoLel (Lel 31.12.2026): „zwei kategorien …, filme und serien“
                    val (folgen, filme) = remember(downloads) { downloads.partition { it.download.istFolge } }
                    val serien = remember(folgen) { SerienGruppe.bilden(folgen) }
                    val reiter = gewaehlterReiter ?: if (filme.isEmpty() && serien.isNotEmpty()) 1 else 0
                    TabRow(selectedTabIndex = reiter, backgroundColor = Color.Transparent, contentColor = Color(0xFF9AA4FF)) {
                        listOf(
                            stringResource(R.string.kinolel_dl_filme) to filme.size,
                            stringResource(R.string.kinolel_dl_serien) to serien.size,
                        ).forEachIndexed { nummer, (name, anzahl) ->
                            Tab(
                                selected = reiter == nummer,
                                onClick = {
                                    // Auswahl gilt nur für die sichtbare Liste
                                    selection.clear()
                                    gewaehlterReiter = nummer
                                },
                                unselectedContentColor = MaterialTheme.colors.onSurface.copy(alpha = 0.7f),
                                text = { Text(text = if (anzahl > 0) "$name ($anzahl)" else name) },
                            )
                        }
                    }
                    if (reiter == 1) NachladenSchalter()
                    val umschalten = { download: DownloadEntity ->
                        if (selection.contains(download.id)) selection.remove(download.id) else selection.add(download.id)
                        Unit
                    }
                    when {
                        reiter == 0 && filme.isEmpty() || reiter == 1 && serien.isEmpty() -> DownloadsEmpty(modifier = Modifier.weight(1f))
                        reiter == 0 -> DownloadsList(
                            downloads = filme,
                            onOpen = { viewModel.openDownload(it) },
                            onDownload = { viewModel.download(it) },
                            onDelete = { einzelLoeschen = it },
                            selection = selection,
                            onToggleSelection = umschalten,
                            modifier = Modifier.weight(1f),
                        )
                        else -> SerienDownloads(
                            gruppen = serien,
                            onOpen = { viewModel.openDownload(it) },
                            onDownload = { viewModel.download(it) },
                            onDelete = { einzelLoeschen = it },
                            selection = selection,
                            onToggleSelection = umschalten,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        },
    )
}

@Composable
fun StorageLocationNotSetCard(
    onFix: () -> Unit,
    modifier: Modifier = Modifier,
) = Card(
    modifier = modifier.fillMaxWidth(),
    elevation = 4.dp,
    backgroundColor = MaterialTheme.colors.error.copy(alpha = 0.2f),
) {
    Column(modifier = Modifier.padding(16.dp)) {
        Text(
            text = stringResource(R.string.download_location_not_set),
            style = MaterialTheme.typography.subtitle1,
            fontWeight = FontWeight.Bold,
        )
        Spacer(modifier = Modifier.height(4.dp))

        Text(
            text = stringResource(R.string.download_location_not_set_description),
            style = MaterialTheme.typography.body2,
        )
        Spacer(modifier = Modifier.height(8.dp))

        TextButton(
            onClick = onFix,
            modifier = Modifier.align(Alignment.End),
        ) {
            Text(text = stringResource(R.string.select_folder))
        }
    }
}

@Composable
fun StorageLocationInaccessibleCard(
    onFix: () -> Unit,
    modifier: Modifier = Modifier,
) = Card(
    modifier = modifier.fillMaxWidth(),
    elevation = 4.dp,
    backgroundColor = MaterialTheme.colors.error.copy(alpha = 0.2f),
) {
    Column(modifier = Modifier.padding(16.dp)) {
        Text(
            text = stringResource(R.string.download_location_inaccessible),
            style = MaterialTheme.typography.subtitle1,
            fontWeight = FontWeight.Bold,
        )
        Spacer(modifier = Modifier.height(4.dp))

        Text(
            text = stringResource(R.string.download_location_inaccessible_description),
            style = MaterialTheme.typography.body2,
        )
        Spacer(modifier = Modifier.height(8.dp))

        TextButton(
            onClick = onFix,
            modifier = Modifier.align(Alignment.End),
        ) {
            Text(text = stringResource(R.string.select_folder))
        }
    }
}

@Composable
fun DownloadsEmpty(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues.Zero,
) = Box(
    modifier = modifier
        .fillMaxSize()
        .padding(contentPadding),
    contentAlignment = Alignment.Center,
) {
    Column(
        modifier = Modifier.padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.downloads_empty),
            style = MaterialTheme.typography.h6,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.downloads_empty_description),
            style = MaterialTheme.typography.body2,
            textAlign = TextAlign.Center,
        )
    }
}
