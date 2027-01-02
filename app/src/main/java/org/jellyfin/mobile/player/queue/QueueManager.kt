package org.jellyfin.mobile.player.queue

import android.net.Uri
import androidx.annotation.CheckResult
import androidx.core.net.toUri
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.data.dao.DownloadDao
import org.jellyfin.mobile.downloads.DownloadFileType
import org.jellyfin.mobile.app.StorageManager
import org.jellyfin.mobile.data.entity.DownloadFiles
import org.jellyfin.mobile.downloads.DownloadStatus
import org.jellyfin.mobile.kinolel.DownloadQualitaet
import org.jellyfin.mobile.kinolel.LokaleQuelle
import org.jellyfin.mobile.kinolel.OfflineSpeicher
import org.jellyfin.mobile.kinolel.Spurwechsel
import okhttp3.OkHttpClient
import android.content.Context
import org.jellyfin.sdk.model.extensions.ticks
import org.jellyfin.mobile.player.PlayerException
import org.jellyfin.mobile.player.PlayerViewModel
import org.jellyfin.mobile.player.deviceprofile.DeviceProfileBuilder
import org.jellyfin.mobile.player.interaction.PlayOptions
import org.jellyfin.mobile.player.interaction.PlayerWebPreferences
import org.jellyfin.mobile.player.source.ExternalSubtitleStream
import org.jellyfin.mobile.player.source.JellyfinMediaSource
import org.jellyfin.mobile.player.source.LocalJellyfinMediaSource
import org.jellyfin.mobile.player.source.MediaSourceResolver
import org.jellyfin.mobile.player.source.PlaybackDetails
import org.jellyfin.mobile.player.source.RemoteJellyfinMediaSource
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.systemApi
import org.jellyfin.sdk.api.client.extensions.videosApi
import org.jellyfin.sdk.api.operations.VideosApi
import org.jellyfin.sdk.model.api.MediaProtocol
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamProtocol
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.component.inject
import timber.log.Timber
import java.util.UUID
import kotlin.time.Duration

class QueueManager(
    private val viewModel: PlayerViewModel,
) : KoinComponent {
    private val apiClient: ApiClient = get()
    private val videosApi: VideosApi = apiClient.videosApi
    private val mediaSourceResolver: MediaSourceResolver by inject()
    private val deviceProfileBuilder: DeviceProfileBuilder by inject()
    private val downloadDao: DownloadDao by inject()
    private val deviceProfile = deviceProfileBuilder.getDeviceProfile()

    private var currentQueue: List<UUID> = emptyList()
    private var currentQueueIndex: Int = 0

    private var playbackRetries = 0
    private var lastPlaybackError = 0L

    private val _currentMediaSource: MutableLiveData<JellyfinMediaSource> = MutableLiveData()
    val currentMediaSource: LiveData<JellyfinMediaSource>
        get() = _currentMediaSource

    fun getCurrentMediaSourceOrNull(): JellyfinMediaSource? = currentMediaSource.value

    /**
     * Handle initial playback options from fragment.
     * Start of a playback session that can contain one or multiple played videos.
     *
     * @return an error of type [PlayerException] or null on success.
     */
    suspend fun initializePlaybackQueue(playOptions: PlayOptions, preferences: PlayerWebPreferences? = null): PlayerException? {
        currentQueue = playOptions.ids
        currentQueueIndex = playOptions.startIndex
        resetPlaybackFallback()

        val itemId = when {
            currentQueue.isNotEmpty() -> currentQueue[currentQueueIndex]
            else -> playOptions.mediaSourceId?.toUUIDOrNull()
        } ?: return PlayerException.InvalidPlayOptions()

        if (playOptions.playFromDownloads == true) {
            if (playOptions.mediaSourceId != null) startDownloadPlayback(itemId = itemId, playWhenReady = true)
            return null
        }

        // KinoLel (Lel 31.12.2026): „prüft erst immer seinen lokalen download storage …, damit es nicht die internetleitung belastet“
        if (lokalStarten(itemId, playOptions.mediaSourceId, playOptions.startPosition, playOptions.audioStreamIndex, playOptions.subtitleStreamIndex)) {
            return null
        }

        val maxStreamingBitrate = preferences?.let {
            withContext(Dispatchers.IO) {
                runCatching {
                    val endpoint by apiClient.systemApi.getEndpointInfo()
                    if (endpoint.isInNetwork) it.maxStreamingBitrateLocal
                    else it.maxStreamingBitrateRemote
                }
            }.getOrNull()
        }

        startRemotePlayback(
            itemId = itemId,
            mediaSourceId = playOptions.mediaSourceId,
            maxStreamingBitrate = maxStreamingBitrate,
            startTime = playOptions.startPosition,
            audioStreamIndex = playOptions.audioStreamIndex,
            subtitleStreamIndex = playOptions.subtitleStreamIndex,
            playWhenReady = true,
        )

        return null
    }

    /**
     * KinoLel: Titel aus dem Download abspielen, wenn er vollständig da ist und die gewünschte Tonspur und Untertitel enthält.
     * Die Nummern der Spuren kommen vom Server. false = nicht möglich, dann vom Server abspielen.
     */
    private suspend fun lokalStarten(
        itemId: UUID,
        mediaSourceId: String?,
        startTime: Duration?,
        audioStreamIndex: Int?,
        subtitleStreamIndex: Int?,
    ): Boolean {
        val spuren = withContext(Dispatchers.IO) {
            val download = downloadDao.getDownloadByItemId(itemId)?.takeIf { it.status == DownloadStatus.DOWNLOADED } ?: return@withContext null
            val files = downloadDao.getFiles(download.id)
            if (!get<StorageManager>().verify(DownloadFiles(download, files))) return@withContext null
            // Andere Fassung desselben Films gewählt (z. B. andere Datei auf dem Server)
            val gewuenscht = mediaSourceId?.toUUIDOrNull()
            val geladen = download.item.mediaSources?.firstOrNull()?.id?.toUUIDOrNull()
            if (gewuenscht != null && gewuenscht != geladen && gewuenscht != itemId) return@withContext null
            runCatching {
                LokaleQuelle.bauen(download.item, DownloadQualitaet.von(OfflineSpeicher(get<Context>()).lesen(itemId).qualitaet), files).spuren
            }.getOrNull()
        } ?: return false

        val ton = audioStreamIndex?.let { spuren[it] ?: return fehltImDownload(itemId) }
        val untertitel = subtitleStreamIndex?.let { if (it < 0) -1 else spuren[it] ?: return fehltImDownload(itemId) }

        (getCurrentMediaSourceOrNull() as? RemoteJellyfinMediaSource)?.let { viewModel.stopTranscoding(it) }
        Timber.i("KinoLel: %s wird aus dem Download abgespielt", itemId)
        return startDownloadPlayback(itemId, startTime ?: Duration.ZERO, ton, untertitel) == null
    }

    private fun fehltImDownload(itemId: UUID): Boolean {
        Timber.i("KinoLel: gewünschte Spur fehlt im Download von %s, vom Server abspielen", itemId)
        return false
    }

    private suspend fun startDownloadPlayback(
        itemId: UUID,
        startTime: Duration? = null,
        audioStreamIndex: Int? = null,
        subtitleStreamIndex: Int? = null,
        playWhenReady: Boolean = true,
    ): PlayerException? {
        val download = withContext(Dispatchers.IO) {
            downloadDao.getDownloadByItemId(itemId)
        } ?: return PlayerException.UnsupportedContent()

        val files = withContext(Dispatchers.IO) {
            downloadDao.getFiles(download.id)
        }

        val mainFile = files.find { it.type == DownloadFileType.ITEM } ?: return PlayerException.NetworkFailure()

        // KinoLel: Qualität (Original/verkleinert) und Untertitel-Dateien des Downloads
        val info = OfflineSpeicher(get<Context>()).lesen(download.itemId)
        val lokal = LokaleQuelle.bauen(download.item, DownloadQualitaet.von(info.qualitaet), files)

        val mediaSource = LocalJellyfinMediaSource(
            itemId = download.itemId,
            item = download.item,
            sourceInfo = lokal.quelle,
            playSessionId = download.id.toString(),
            playbackDetails = PlaybackDetails(startTime, audioStreamIndex, subtitleStreamIndex),
            remoteFileUri = mainFile.uri,
            untertitel = lokal.untertitel,
        )
        // KinoLel: weiterschauen – offline gemerkte Position, sonst Stand beim Herunterladen
        val weiter = startTime ?: when {
            info.gesehen -> null
            info.positionTicks > 0 -> info.positionTicks.ticks
            else -> download.item.userData?.playbackPositionTicks?.takeIf { it > 0 }?.ticks
        }
        weiter?.let { duration -> mediaSource.startTime = duration }

        _currentMediaSource.value = mediaSource

        // Load new media source
        viewModel.load(mediaSource, prepareStreams(mediaSource), playWhenReady)

        return null
    }

    /**
     * Play a specific media item specified by [itemId] and [mediaSourceId].
     *
     * @return an error of type [PlayerException] or null on success.
     */
    private suspend fun startRemotePlayback(
        itemId: UUID,
        mediaSourceId: String?,
        maxStreamingBitrate: Int?,
        startTime: Duration? = null,
        audioStreamIndex: Int? = null,
        subtitleStreamIndex: Int? = null,
        playWhenReady: Boolean = true,
        enableDirectPlay: Boolean? = null,
        enableDirectStream: Boolean? = null,
        nahtlos: Boolean = false,
    ): PlayerException? {
        mediaSourceResolver.resolveMediaSource(
            itemId = itemId,
            mediaSourceId = mediaSourceId,
            deviceProfile = deviceProfile,
            maxStreamingBitrate = maxStreamingBitrate,
            startTime = startTime,
            audioStreamIndex = audioStreamIndex,
            subtitleStreamIndex = subtitleStreamIndex,
            enableDirectPlay = enableDirectPlay,
            enableDirectStream = enableDirectStream,
        ).onSuccess { jellyfinMediaSource ->
            var weiterspielen = playWhenReady
            if (nahtlos) {
                // KinoLel (Lel 30.12.2026): alten Stream weiterlaufen lassen, bis der neue auf dem Server bereitliegt
                val bisher = getCurrentMediaSourceOrNull()
                val transcodingUrl = jellyfinMediaSource.sourceInfo.transcodingUrl
                if (jellyfinMediaSource.playMethod == PlayMethod.TRANSCODE && transcodingUrl != null) {
                    Spurwechsel.vorbereiten(get(), get<OkHttpClient>(), apiClient.createUrl(transcodingUrl), startTime ?: Duration.ZERO) {
                        viewModel.getState()?.position
                    }
                }
                // Inzwischen beendet oder nächste Folge: nichts mehr umschalten
                if (getCurrentMediaSourceOrNull() !== bisher) return null
                val stand = viewModel.getState() ?: return null
                jellyfinMediaSource.startTime = stand.position
                weiterspielen = stand.playWhenReady
                viewModel.spurwechsel = true
            }

            // Ensure transcoding of the current element is stopped
            getCurrentMediaSourceOrNull()?.let { oldMediaSource ->
                (oldMediaSource as? RemoteJellyfinMediaSource)?.let { viewModel.stopTranscoding(it) }
            }

            _currentMediaSource.value = jellyfinMediaSource

            // Load new media source
            viewModel.load(jellyfinMediaSource, prepareStreams(jellyfinMediaSource), weiterspielen)
        }.onFailure { error ->
            // Should always be of this type, other errors are silently dropped
            return error as? PlayerException
        }
        return null
    }

    /**
     * Reinitialize current media source without changing settings
     */
    fun tryRestartPlayback() {
        with(getCurrentMediaSourceOrNull()) {
            when (this) {
                is LocalJellyfinMediaSource -> prepareStreams(this)
                is RemoteJellyfinMediaSource -> prepareStreams(this)
                null -> return
            }.let {
                viewModel.load(this, it, playWhenReady = true)
            }
        }
    }

    private fun resetPlaybackFallback() {
        playbackRetries = 0
        lastPlaybackError = 0L
        viewModel.cancelFallbackRetry()
    }

    /**
     * Retry playback with progressively degraded settings to work around source errors.
     *
     * Retry 1: no constraints — lets the server decide freely.
     * Retry 2: disable direct play, allowing the server to fall back to direct stream.
     * Retry 3: disable direct stream too, forcing the server to transcode.
     *
     * @param startPosition The position at which to resume playback after the retry.
     * @return true if a retry was initiated, false if retries are exhausted or not applicable.
     */
    suspend fun restartPlaybackWithFallback(startPosition: Duration): Boolean {
        val currentMediaSource = getCurrentMediaSourceOrNull() as? RemoteJellyfinMediaSource ?: return false

        val now = System.currentTimeMillis()
        if (playbackRetries > 0 && now - lastPlaybackError > PLAYBACK_RETRY_RESET_MS) {
            Timber.i("Playback stabilized, resetting retry count from %d", playbackRetries)
            playbackRetries = 0
        }

        playbackRetries++
        lastPlaybackError = now

        if (playbackRetries > MAX_PLAYBACK_RETRIES) return false

        Timber.i("Retrying playback (attempt %d of %d)", playbackRetries, MAX_PLAYBACK_RETRIES)

        // If already transcoding, only retry once (for transient errors); flags are null on
        // retry 1 anyway, so no special-casing needed in the startRemotePlayback call.
        if (currentMediaSource.playMethod == PlayMethod.TRANSCODE && playbackRetries > 1) return false

        // KinoLel: Sender frisch öffnen – die alte Stelle gibt es im neuen Stream nicht
        if (currentMediaSource.istLive) return senderOeffnen(currentMediaSource.itemId, currentMediaSource.maxStreamingBitrate) == null

        return startRemotePlayback(
            itemId = currentMediaSource.itemId,
            mediaSourceId = currentMediaSource.id,
            maxStreamingBitrate = currentMediaSource.maxStreamingBitrate,
            startTime = startPosition,
            audioStreamIndex = currentMediaSource.selectedAudioStreamIndex,
            subtitleStreamIndex = currentMediaSource.selectedSubtitleStreamIndex,
            playWhenReady = true,
            enableDirectPlay = if (playbackRetries > 1) false else null,
            enableDirectStream = if (playbackRetries > 2) false else null,
        ) == null
    }

    /**
     * Change the maximum bitrate to the specified value.
     */
    suspend fun changeBitrate(bitrate: Int?): Boolean {
        val currentMediaSource = getCurrentMediaSourceOrNull() as? RemoteJellyfinMediaSource ?: return false

        // Bitrate didn't change, ignore
        if (currentMediaSource.maxStreamingBitrate == bitrate) return true

        if (currentMediaSource.istLive) {
            resetPlaybackFallback()
            return senderOeffnen(currentMediaSource.itemId, bitrate) == null
        }

        val currentPlayState = viewModel.getStateAndPause() ?: return false

        return startRemotePlayback(
            itemId = currentMediaSource.itemId,
            mediaSourceId = currentMediaSource.id,
            maxStreamingBitrate = bitrate,
            startTime = currentPlayState.position,
            audioStreamIndex = currentMediaSource.selectedAudioStreamIndex,
            subtitleStreamIndex = currentMediaSource.selectedSubtitleStreamIndex,
            playWhenReady = currentPlayState.playWhenReady,
        ) == null
    }

    private val senderSperre = Mutex()

    /** KinoLel: anderen Sender einschalten */
    suspend fun schalte(itemId: UUID): PlayerException? {
        val bisher = getCurrentMediaSourceOrNull() as? RemoteJellyfinMediaSource ?: return PlayerException.InvalidPlayOptions()
        resetPlaybackFallback()
        return senderOeffnen(itemId, bisher.maxStreamingBitrate)
    }

    /**
     * KinoLel: Sender öffnen (Senderwechsel, andere Auflösung, neuer Versuch), immer an der Live-Stelle.
     * Der bisherige Stream wird vorher beim Server beendet; nacheinander, damit keiner offen bleibt.
     */
    private suspend fun senderOeffnen(itemId: UUID, maxStreamingBitrate: Int?): PlayerException? = senderSperre.withLock {
        (getCurrentMediaSourceOrNull() as? RemoteJellyfinMediaSource)?.let { viewModel.senderSchliessen(it) }
        currentQueue = listOf(itemId)
        currentQueueIndex = 0
        startRemotePlayback(itemId = itemId, mediaSourceId = null, maxStreamingBitrate = maxStreamingBitrate)
            .also { fehler -> if (fehler != null) viewModel.senderFehlt() }
    }

    fun hasPrevious(): Boolean = currentQueue.isNotEmpty() && currentQueueIndex > 0

    fun hasNext(): Boolean = currentQueue.isNotEmpty() && currentQueueIndex < currentQueue.lastIndex

    suspend fun previous(): Boolean {
        if (!hasPrevious()) return false

        return titelWechseln(currentQueue[--currentQueueIndex])
    }

    suspend fun next(): Boolean {
        if (!hasNext()) return false

        return titelWechseln(currentQueue[++currentQueueIndex])
    }

    /** KinoLel: auch die nächste/vorige Folge zuerst aus dem Download */
    private suspend fun titelWechseln(itemId: UUID): Boolean {
        val bisher = getCurrentMediaSourceOrNull() ?: return false
        resetPlaybackFallback()

        // Weiterschauen wie beim Abspielen vom Server: ohne Angabe von vorn
        if (lokalStarten(itemId, null, null, null, null)) return true
        return startRemotePlayback(
            itemId = itemId,
            mediaSourceId = null,
            maxStreamingBitrate = (bisher as? RemoteJellyfinMediaSource)?.maxStreamingBitrate,
        ) == null
    }

    /**
     * Builds the [MediaSource] to be played by ExoPlayer.
     *
     * @param source The [JellyfinMediaSource] object containing all necessary info about the item to be played.
     * @return A [MediaSource]. This can be the media stream of the correct type for the playback method or
     * a [MergingMediaSource] containing the mentioned media stream and all external subtitle streams.
     */
    @CheckResult
    private fun prepareStreams(source: LocalJellyfinMediaSource): MediaSource {
        return createDownloadVideoMediaSource(source.id, source.remoteFileUri, source.untertitel)
    }

    private fun prepareStreams(source: RemoteJellyfinMediaSource): MediaSource {
        val subtitleConfigurations = createExternalSubtitleMediaSources(source)
        return createVideoMediaSource(source, subtitleConfigurations)
    }

    /**
     * Builds the [MediaSource] for the main media stream (video/audio/embedded subs).
     *
     * @param source The [JellyfinMediaSource] object containing all necessary info about the item to be played.
     * @return A [MediaSource]. The type of MediaSource depends on the playback method/protocol.
     */
    @CheckResult
    private fun createVideoMediaSource(
        source: JellyfinMediaSource,
        externalSubtitleConfigurations: List<MediaItem.SubtitleConfiguration>
    ): MediaSource {
        val sourceInfo = source.sourceInfo
        val (url, forcedMimeType) = when (source.playMethod) {
            PlayMethod.DIRECT_PLAY -> {
                when (sourceInfo.protocol) {
                    MediaProtocol.FILE -> {
                        val url = videosApi.getVideoStreamUrl(
                            itemId = source.itemId,
                            static = true,
                            playSessionId = source.playSessionId,
                            mediaSourceId = source.id,
                            deviceId = apiClient.deviceInfo.id,
                        )

                        url to null
                    }
                    MediaProtocol.HTTP -> {
                        val url = requireNotNull(sourceInfo.path)

                        url to MimeTypes.APPLICATION_M3U8
                    }
                    else -> throw IllegalArgumentException("Unsupported protocol ${sourceInfo.protocol}")
                }
            }
            PlayMethod.DIRECT_STREAM -> {
                val container = requireNotNull(sourceInfo.container) { "Missing direct stream container" }
                val url = videosApi.getVideoStreamByContainerUrl(
                    itemId = source.itemId,
                    container = container,
                    playSessionId = source.playSessionId,
                    mediaSourceId = source.id,
                    deviceId = apiClient.deviceInfo.id,
                )

                url to null
            }
            PlayMethod.TRANSCODE -> {
                val transcodingPath = requireNotNull(sourceInfo.transcodingUrl) { "Missing transcode URL" }
                val protocol = sourceInfo.transcodingSubProtocol
                require(protocol == MediaStreamProtocol.HLS) { "Unsupported transcode protocol '$protocol'" }
                val transcodingUrl = apiClient.createUrl(transcodingPath)

                transcodingUrl to MimeTypes.APPLICATION_M3U8
            }
        }

        // DefaultMediaSourceFactory
        val factory = get<MediaSource.Factory>()

        val mediaItem = MediaItem.Builder()
            .setMediaId(source.itemId.toString())
            .setUri(url)
            .setMimeType(forcedMimeType)
            .setSubtitleConfigurations(externalSubtitleConfigurations)
            .build()

        return factory.createMediaSource(mediaItem)
    }

    /**
     * Creates [MediaSource]s for all external subtitle streams in the [JellyfinMediaSource].
     *
     * @param source The [JellyfinMediaSource] object containing all necessary info about the item to be played.
     * @return The parsed MediaSources for the subtitles.
     */
    @CheckResult
    private fun createExternalSubtitleMediaSources(
        source: JellyfinMediaSource,
    ): List<MediaItem.SubtitleConfiguration> {
        return source.externalSubtitleStreams.map { stream ->
            val uri = apiClient.createUrl(stream.deliveryUrl).toUri()
            MediaItem.SubtitleConfiguration.Builder(uri).apply {
                setId("${ExternalSubtitleStream.ID_PREFIX}${stream.index}")
                setLabel(stream.displayTitle)
                setMimeType(stream.mimeType)
                setLanguage(stream.language)
            }.build()
        }.toList()
    }

    @CheckResult
    private fun createDownloadVideoMediaSource(
        mediaSourceId: String,
        fileUri: Uri,
        untertitel: List<MediaItem.SubtitleConfiguration> = emptyList(),
    ): MediaSource {
        val factory: MediaSource.Factory = get()

        val mediaItem = MediaItem.Builder()
            .setMediaId(mediaSourceId)
            .setUri(fileUri)
            .setCustomCacheKey(fileUri.toString())
            .setSubtitleConfigurations(untertitel)
            .build()

        return factory.createMediaSource(mediaItem)
    }

    /**
     * Switch to the specified [audio stream][stream] and restart playback, for example while transcoding.
     *
     * @return true if playback was restarted with the new selection.
     */
    suspend fun selectAudioStreamAndRestartPlayback(stream: MediaStream): Boolean {
        require(stream.type == MediaStreamType.AUDIO)
        // KinoLel: vom Server gelieferte Filme laufen beim Wechsel weiter (nahtlos), nur Downloads halten kurz an
        val vomServer = getCurrentMediaSourceOrNull() is RemoteJellyfinMediaSource
        val currentPlayState = (if (vomServer) viewModel.getState() else viewModel.getStateAndPause()) ?: return false
        resetPlaybackFallback()

        when (val currentMediaSource = getCurrentMediaSourceOrNull()) {
            is LocalJellyfinMediaSource -> startDownloadPlayback(
                itemId = currentMediaSource.itemId,
                startTime = currentPlayState.position,
                audioStreamIndex = stream.index,
                subtitleStreamIndex = currentMediaSource.selectedSubtitleStreamIndex,
                playWhenReady = currentPlayState.playWhenReady,
            )
            is RemoteJellyfinMediaSource -> startRemotePlayback(
                itemId = currentMediaSource.itemId,
                mediaSourceId = currentMediaSource.id,
                maxStreamingBitrate = currentMediaSource.maxStreamingBitrate,
                startTime = currentPlayState.position,
                audioStreamIndex = stream.index,
                subtitleStreamIndex = currentMediaSource.selectedSubtitleStreamIndex,
                playWhenReady = currentPlayState.playWhenReady,
                nahtlos = true,
            )
            null -> return false
        }
        return true
    }

    /**
     * Switch to the specified [subtitle stream][stream] and restart playback,
     * for example because the selected subtitle has to be encoded into the video.
     *
     * @param stream The subtitle stream to select, or null to disable subtitles.
     * @return true if playback was restarted with the new selection.
     */
    suspend fun selectSubtitleStreamAndRestartPlayback(stream: MediaStream?): Boolean {
        require(stream == null || stream.type == MediaStreamType.SUBTITLE)
        // KinoLel: vom Server gelieferte Filme laufen beim Wechsel weiter (nahtlos), nur Downloads halten kurz an
        val vomServer = getCurrentMediaSourceOrNull() is RemoteJellyfinMediaSource
        val currentPlayState = (if (vomServer) viewModel.getState() else viewModel.getStateAndPause()) ?: return false
        resetPlaybackFallback()

        when (val mediaSource = getCurrentMediaSourceOrNull()) {
            is LocalJellyfinMediaSource -> startDownloadPlayback(
                itemId = mediaSource.itemId,
                startTime = currentPlayState.position,
                audioStreamIndex = mediaSource.selectedAudioStreamIndex,
                subtitleStreamIndex = stream?.index ?: -1, // -1 disables subtitles, null would select the default subtitle
                playWhenReady = currentPlayState.playWhenReady,
            )
            is RemoteJellyfinMediaSource -> startRemotePlayback(
                itemId = mediaSource.itemId,
                mediaSourceId = mediaSource.id,
                maxStreamingBitrate = mediaSource.maxStreamingBitrate,
                startTime = currentPlayState.position,
                audioStreamIndex = mediaSource.selectedAudioStreamIndex,
                subtitleStreamIndex = stream?.index ?: -1, // -1 disables subtitles, null would select the default subtitle
                playWhenReady = currentPlayState.playWhenReady,
                nahtlos = true,
            )
            null -> return false
        }
        return true
    }

    companion object {
        private const val MAX_PLAYBACK_RETRIES = 3
        private const val PLAYBACK_RETRY_RESET_MS = 30_000L
    }
}
