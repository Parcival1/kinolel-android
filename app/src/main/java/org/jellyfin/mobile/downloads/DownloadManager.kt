package org.jellyfin.mobile.downloads

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.app.StorageManager
import org.jellyfin.mobile.data.dao.DownloadDao
import org.jellyfin.mobile.data.entity.DownloadEntity
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.data.entity.UserEntity
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.itemsApi
import org.jellyfin.mobile.kinolel.DownloadFortschritt
import org.jellyfin.mobile.kinolel.DownloadQualitaet
import org.jellyfin.mobile.kinolel.OfflineSpeicher
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.LocationType
import java.util.UUID

class DownloadManager(
    private val context: Context,
    private val api: ApiClient,
    private val downloadDao: DownloadDao,
    private val appPreferences: AppPreferences,
    private val storageManager: StorageManager,
) {
    companion object {
        /**
         * How many items can be processed at once in [enqueueItems]. If more items are enqueued at once they will be
         * split into separate download chunks.
         */
        private const val ITEMS_BATCH = 25
    }

    private val offlineSpeicher by lazy { OfflineSpeicher(context) }

    /**
     * KinoLel: Titel für den Download auflösen – Staffel/Serie/Sammlung werden zu ihren Folgen bzw. Filmen (ohne fehlende
     * Folgen), mit Medienquellen für Größe und Laufzeit (Qualitätsdialog).
     */
    suspend fun aufloesen(ids: Collection<UUID>): List<BaseItemDto> = withContext(Dispatchers.IO) {
        val felder = setOf(ItemFields.MEDIA_SOURCES, ItemFields.PATH)
        val response by api.itemsApi.getItems(ids = ids.toList(), fields = felder)
        buildList {
            for (item in response.items) {
                when (item.type) {
                    BaseItemKind.SERIES, BaseItemKind.SEASON, BaseItemKind.BOX_SET, BaseItemKind.FOLDER -> {
                        val kinder by api.itemsApi.getItems(
                            parentId = item.id,
                            recursive = true,
                            includeItemTypes = setOf(BaseItemKind.EPISODE, BaseItemKind.MOVIE, BaseItemKind.VIDEO, BaseItemKind.MUSIC_VIDEO),
                            fields = felder,
                            sortBy = setOf(ItemSortBy.PARENT_INDEX_NUMBER, ItemSortBy.INDEX_NUMBER, ItemSortBy.SORT_NAME),
                        )
                        addAll(kinder.items.filter { it.locationType != LocationType.VIRTUAL && !it.mediaSources.isNullOrEmpty() })
                    }
                    else -> if (!item.mediaSources.isNullOrEmpty()) add(item)
                }
            }
        }.distinctBy { it.id }
    }

    /** KinoLel: Qualität und erwartete Größe merken, dann wie gewohnt einreihen */
    suspend fun enqueueItems(
        server: ServerEntity,
        user: UserEntity,
        items: Collection<BaseItemDto>,
        qualitaet: DownloadQualitaet,
        zugang: ApiClient = api,
    ) {
        for (item in items) {
            val groesse = item.mediaSources?.firstOrNull()?.size
            offlineSpeicher.schreiben(
                item.id,
                offlineSpeicher.lesen(item.id).copy(
                    qualitaet = qualitaet.wert,
                    erwartet = qualitaet.geschaetzteGroesse(item.runTimeTicks, groesse) ?: 0L,
                ),
            )
        }
        enqueueItems(server, user, items.map { it.id }, zugang)
    }

    suspend fun enqueueItems(
        server: ServerEntity,
        user: UserEntity,
        items: Collection<UUID>,
        zugang: ApiClient = api,
    ) = withContext(Dispatchers.IO) {
        for (itemsChunk in items.chunked(ITEMS_BATCH)) {
            val existingItems = downloadDao.getDownloadsByItemIds(itemsChunk)
                .filter { it.serverId == server.id }
                .associateBy { it.itemId }

            val response by zugang.itemsApi.getItems(
                ids = itemsChunk,
                fields = setOf(ItemFields.MEDIA_SOURCES, ItemFields.PATH),
            )

            // Sanity check, this shouldn't happen really
            if (response.items.size != itemsChunk.size) {
                error(
                    "Requested ${itemsChunk.size} items but only got ${response.items.size}. Indicating one or multiple items do not exist.",
                )
            }

            for (item in response.items) {
                var downloadEntity = existingItems[item.id]
                if (downloadEntity != null) {
                    // If the item already exists we just update the local information for it and requeue it
                    // this will force the download worker to recheck the local file in case it is missing or changed
                    downloadEntity = downloadEntity.copy(
                        item = item,
                        status = DownloadStatus.QUEUED,
                        modifiedAt = System.currentTimeMillis(),
                    )
                    downloadDao.update(downloadEntity)
                } else {
                    // Otherwise we create a new one
                    downloadEntity = DownloadEntity(
                        serverId = server.id,
                        userId = user.id,
                        itemId = item.id,
                        item = item,
                        // KinoLel: Ordner nach ID statt Name (Folgen wie „Pilot“ gibt es in vielen Serien)
                        path = item.id.toString(),
                    )
                    downloadDao.insert(downloadEntity)
                }
            }
        }

        if (!DownloadWorker.isActive(context)) {
            DownloadWorker.start(context, appPreferences)
        }
    }

    suspend fun resume(downloadEntity: DownloadEntity) = withContext(Dispatchers.IO) {
        downloadDao.update(
            downloadEntity.copy(
                status = DownloadStatus.QUEUED,
                modifiedAt = System.currentTimeMillis(),
            ),
        )

        if (!DownloadWorker.isActive(context)) {
            DownloadWorker.start(context, appPreferences)
        }
    }

    suspend fun cancel(id: Long) = withContext(Dispatchers.IO) {
        val download = downloadDao.getDownload(id) ?: return@withContext
        downloadDao.update(download.copy(status = DownloadStatus.CANCELLED))

        if (download.status == DownloadStatus.DOWNLOADING) {
            DownloadWorker.restart(context, appPreferences)
        }
    }

    suspend fun delete(id: Long, deleteFiles: Boolean) = withContext(Dispatchers.IO) {
        val download = downloadDao.getDownload(id) ?: return@withContext

        downloadDao.delete(id)
        DownloadFortschritt.entfernen(id)

        if (download.status == DownloadStatus.DOWNLOADING) {
            DownloadWorker.restart(context, appPreferences)
        }

        if (deleteFiles) {
            val storageLocation = storageManager.getStorageLocation()
            storageLocation?.findFile(download.path)?.delete()
            // KinoLel: Zusatzangaben weg, aber offene Position (offline gesehen) noch melden lassen
            if (!offlineSpeicher.lesen(download.itemId).syncOffen) offlineSpeicher.entfernen(download.itemId)
        }
    }
}
