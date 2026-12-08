package org.jellyfin.mobile.player.mpv

import android.app.Application
import android.media.AudioManager
import androidx.core.content.getSystemService
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import dev.jdtech.mpv.MPVLib.MpvEndFileReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.app.PLAYER_EVENT_CHANNEL
import org.jellyfin.mobile.player.PlayerException
import org.jellyfin.mobile.player.deviceprofile.DeviceProfileBuilder
import org.jellyfin.mobile.player.interaction.PlayOptions
import org.jellyfin.mobile.player.mediasegments.MediaSegmentAction
import org.jellyfin.mobile.player.mediasegments.MediaSegmentRepository
import org.jellyfin.mobile.player.interaction.PlayerEvent
import org.jellyfin.mobile.player.interaction.PlayerWebPreferences
import org.jellyfin.mobile.player.source.MediaSourceResolver
import org.jellyfin.mobile.player.source.RemoteJellyfinMediaSource
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.mobile.utils.getVolumeLevelPercent
import org.jellyfin.mobile.utils.getVolumeRange
import org.jellyfin.mobile.utils.extensions.end
import org.jellyfin.mobile.utils.extensions.scaleInRange
import org.jellyfin.mobile.utils.extensions.start
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.ApiClientException
import org.jellyfin.sdk.api.client.extensions.displayPreferencesApi
import org.jellyfin.sdk.api.client.extensions.hlsSegmentApi
import org.jellyfin.sdk.api.client.extensions.imageApi
import org.jellyfin.sdk.api.client.extensions.playStateApi
import org.jellyfin.sdk.api.client.extensions.systemApi
import org.jellyfin.sdk.api.client.extensions.tvShowsApi
import org.jellyfin.sdk.api.client.extensions.userApi
import org.jellyfin.sdk.api.client.extensions.userLibraryApi
import org.jellyfin.sdk.api.client.extensions.videosApi
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.MediaSegmentDto
import org.jellyfin.sdk.model.api.MediaProtocol
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.api.PlaybackOrder
import org.jellyfin.sdk.model.api.PlaybackProgressInfo
import org.jellyfin.sdk.model.api.PlaybackStartInfo
import org.jellyfin.sdk.model.api.PlaybackStopInfo
import org.jellyfin.sdk.model.api.RepeatMode
import org.jellyfin.sdk.model.api.SubtitleDeliveryMethod
import org.jellyfin.sdk.model.extensions.inWholeTicks
import org.jellyfin.sdk.model.extensions.ticks
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import org.koin.core.component.inject
import org.koin.core.qualifier.named
import timber.log.Timber
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Playback logic of the integrated mpv player: resolves the Jellyfin media source, builds the stream URL,
 * drives [MpvController] and reports playback start / progress / stop to the server.
 */
@Suppress("TooManyFunctions")
class MpvPlayerViewModel(application: Application) : AndroidViewModel(application), KoinComponent, MpvController.Listener {
    private val apiClient: ApiClient = get()
    private val mediaSourceResolver: MediaSourceResolver by inject()
    private val deviceProfileBuilder: DeviceProfileBuilder by inject()
    private val playerEventChannel: Channel<PlayerEvent> by inject(named(PLAYER_EVENT_CHANNEL))
    private val audioManager: AudioManager by lazy { getApplication<Application>().getSystemService()!! }
    private val deviceProfile by lazy { deviceProfileBuilder.getMpvProfile() }

    var controller: MpvController? = null
        private set

    // Queue
    private var queue: List<UUID> = emptyList()
    private var queueIndex = 0
    private var maxStreamingBitrate: Int? = null

    // Current item
    private var mediaSource: RemoteJellyfinMediaSource? = null
    private var initialTracksApplied = false
    private var startReported = false
    private var endedNaturally = false

    // State exposed to the UI
    private val _title = MutableLiveData<String>()
    val title: LiveData<String> get() = _title
    private val _position = MutableLiveData(0.0)
    val position: LiveData<Double> get() = _position
    private val _duration = MutableLiveData(0.0)
    val duration: LiveData<Double> get() = _duration
    private val _paused = MutableLiveData(false)
    val paused: LiveData<Boolean> get() = _paused
    private val _buffering = MutableLiveData(true)
    val buffering: LiveData<Boolean> get() = _buffering
    private val _tracks = MutableLiveData<List<MpvTrack>>(emptyList())
    val tracks: LiveData<List<MpvTrack>> get() = _tracks
    private val _hwdec = MutableLiveData<String>()
    val hwdec: LiveData<String> get() = _hwdec
    private val _hasNext = MutableLiveData(false)
    val hasNext: LiveData<Boolean> get() = _hasNext
    private val _hasPrevious = MutableLiveData(false)
    val hasPrevious: LiveData<Boolean> get() = _hasPrevious
    private val _error = MutableLiveData<PlayerException?>()
    val error: LiveData<PlayerException?> get() = _error
    // Media segments (intro / outro / recap / preview, e.g. from the Intro Skipper plugin).
    // Contract with the UI: non-null while the playback position is inside an "ask to skip" segment.
    private val _skippableSegment = MutableLiveData<MediaSegmentDto?>(null)
    val skippableSegment: LiveData<MediaSegmentDto?> get() = _skippableSegment
    private val _closed = MutableLiveData(false)
    val closed: LiveData<Boolean> get() = _closed

    // ---- Contract with the "C+" UI (implemented by the data work; signatures must stay stable) ----
    /** All media segments of the current item, for the OP / ED highlight on the seek bar. Empty if none. */
    private val _segmentMarkers = MutableLiveData<List<SegmentMarker>>(emptyList())
    val segmentMarkers: LiveData<List<SegmentMarker>> get() = _segmentMarkers

    /** Episodes of the season shown in the episodes panel (null when the item is not an episode or not loaded yet). */
    private val _episodeList = MutableLiveData<EpisodeList?>(null)
    val episodeList: LiveData<EpisodeList?> get() = _episodeList

    /** The episode after the current one (next in season, else first of next season), null if none. */
    private val _nextEpisode = MutableLiveData<EpisodeInfo?>(null)
    val nextEpisode: LiveData<EpisodeInfo?> get() = _nextEpisode

    /** Load the episodes of [seasonId], or of the current item's season when null. Result in [episodeList]. */
    fun loadEpisodes(seasonId: java.util.UUID? = null) {
        val source = mediaSource
        val item = source?.item
        val seriesId = item?.seriesId
        if (source == null || item == null || item.type != BaseItemKind.EPISODE || seriesId == null) {
            clearEpisodes()
            return
        }
        episodesJob?.cancel()
        episodesJob = viewModelScope.launch {
            try {
                val seasons = fetchSeasons(seriesId)
                val currentSeasonId = item.seasonId
                    ?: seasons.find { it.indexNumber != null && it.indexNumber == item.parentIndexNumber }?.id
                val selectedSeasonId = seasonId ?: currentSeasonId ?: seasons.firstOrNull()?.id
                val episodes = selectedSeasonId?.let { fetchEpisodes(seriesId, it) }.orEmpty()
                if (mediaSource !== source) return@launch
                _episodeList.value = EpisodeList(
                    seriesName = item.seriesName.orEmpty(),
                    seasons = seasons.map { season ->
                        SeasonInfo(id = season.id, name = season.name ?: "Season ${season.indexNumber ?: ""}".trim())
                    },
                    selectedSeasonId = selectedSeasonId,
                    episodes = episodes.map { it.toEpisodeInfo(source.itemId) },
                )

                // Next episode: resolved once per item, from the current season's list
                if (!nextEpisodeResolved && currentSeasonId != null) {
                    val currentEpisodes = if (selectedSeasonId == currentSeasonId) {
                        episodes
                    } else {
                        fetchEpisodes(seriesId, currentSeasonId)
                    }
                    val next = findNextEpisode(source.itemId, seriesId, currentSeasonId, currentEpisodes, seasons)
                    if (mediaSource !== source) return@launch
                    nextEpisodeResolved = true
                    _nextEpisode.value = next?.toEpisodeInfo(source.itemId)
                    Timber.i("mpv: %d episodes loaded, next episode %s", episodes.size, next?.id)
                }
            } catch (e: ApiClientException) {
                Timber.e(e, "Failed to load episodes of series %s", seriesId)
            }
        }
    }

    /** Stop the current item (reporting it to the server) and play the episode [episodeId] from its resume position. */
    fun playEpisode(episodeId: java.util.UUID) {
        if (_closed.value == true) return
        switchJob?.cancel()
        switchJob = viewModelScope.launch {
            val resumeTicks = try {
                withContext(Dispatchers.IO) {
                    apiClient.userLibraryApi.getItem(itemId = episodeId).content.userData?.playbackPositionTicks
                }
            } catch (e: ApiClientException) {
                Timber.e(e, "Failed to load episode %s", episodeId)
                null
            }
            queue = listOf(episodeId)
            queueIndex = 0
            Timber.i("mpv: switching to episode %s, resume at %d ticks", episodeId, resumeTicks ?: 0L)
            // playItem reports the stop of the current item (once) after resolving the new one
            val error = playItem(itemId = episodeId, startTime = resumeTicks?.takeIf { it > 0 }?.ticks)
            if (error != null) {
                _error.value = error
                close()
            }
        }
    }

    /** Play [nextEpisode]. */
    fun playNextEpisode() {
        val next = _nextEpisode.value ?: return
        playEpisode(next.id)
    }

    private var episodesJob: Job? = null
    private var switchJob: Job? = null
    private var nextEpisodeResolved = false

    private fun clearEpisodes() {
        episodesJob?.cancel()
        episodesJob = null
        nextEpisodeResolved = false
        _episodeList.value = null
        _nextEpisode.value = null
    }

    private suspend fun fetchSeasons(seriesId: UUID): List<BaseItemDto> = withContext(Dispatchers.IO) {
        apiClient.tvShowsApi.getSeasons(seriesId = seriesId, enableUserData = false).content.items
    }

    private suspend fun fetchEpisodes(seriesId: UUID, seasonId: UUID): List<BaseItemDto> = withContext(Dispatchers.IO) {
        apiClient.tvShowsApi.getEpisodes(
            seriesId = seriesId,
            seasonId = seasonId,
            enableImageTypes = listOf(ImageType.PRIMARY),
            imageTypeLimit = 1,
            enableUserData = true,
        ).content.items
    }

    /**
     * Episode following [currentId]: next one in its season, else the first episode of the next non empty season
     * (specials are skipped when coming from a regular season). Null if [currentId] is not in [currentEpisodes].
     */
    private suspend fun findNextEpisode(
        currentId: UUID,
        seriesId: UUID,
        currentSeasonId: UUID,
        currentEpisodes: List<BaseItemDto>,
        seasons: List<BaseItemDto>,
    ): BaseItemDto? {
        val index = currentEpisodes.indexOfFirst { it.id == currentId }
        if (index < 0) return null
        currentEpisodes.getOrNull(index + 1)?.let { return it }
        val seasonIndex = seasons.indexOfFirst { it.id == currentSeasonId }
        if (seasonIndex < 0) return null
        val fromSpecials = seasons[seasonIndex].indexNumber == 0
        for (season in seasons.drop(seasonIndex + 1)) {
            if (!fromSpecials && season.indexNumber == 0) continue
            fetchEpisodes(seriesId, season.id).firstOrNull()?.let { return it }
        }
        return null
    }

    private fun BaseItemDto.toEpisodeInfo(currentId: UUID): EpisodeInfo {
        val number = indexNumber?.let { start ->
            val end = indexNumberEnd?.takeIf { it > start }
            if (end != null) "E$start-$end" else "E$start"
        }
        val episodeName = name.orEmpty()
        val title = when {
            number == null -> episodeName
            episodeName.isEmpty() -> number
            else -> "$number · $episodeName"
        }
        val imageTag = imageTags?.get(ImageType.PRIMARY)
        return EpisodeInfo(
            id = id,
            title = title,
            indexNumber = indexNumber,
            runtimeSeconds = runTimeTicks?.let { it / TICKS_PER_SECOND },
            playedPercentage = userData?.playedPercentage,
            isPlayed = userData?.played == true,
            isCurrent = id == currentId,
            imageUrl = imageTag?.let { tag ->
                apiClient.imageApi.getItemImageUrl(itemId = id, imageType = ImageType.PRIMARY, maxWidth = 400, tag = tag)
            },
        )
    }

    /** Natural end of the current item: next queue item, else next episode (auto play setting), else close. */
    private fun playNextAfterEnd() {
        when {
            autoPlayNext && queueIndex < queue.lastIndex -> next()
            autoPlayNext && _nextEpisode.value != null -> playNextEpisode()
            else -> close()
        }
    }
    // ---- end of contract ----

    var speed: Double = 1.0
        private set

    // Server display preferences
    var skipBackMs: Long = Constants.DEFAULT_SEEK_TIME_MS
        private set
    var skipForwardMs: Long = Constants.DEFAULT_SEEK_TIME_MS
        private set
    private var autoPlayNext = false

    private var progressJob: Job? = null

    // Media segments of the current item, split by action (NOTHING segments are dropped)
    private val mediaSegmentRepository: MediaSegmentRepository by inject()
    private var mediaSegmentsJob: Job? = null
    private var autoSkipSegments: List<MediaSegmentDto> = emptyList()
    private var askToSkipSegments: List<MediaSegmentDto> = emptyList()

    /** Previous position received from mpv, used to detect playback crossing a segment start. */
    private var lastPositionSeconds: Double? = null

    init {
        viewModelScope.launch {
            try {
                val prefs = withContext(Dispatchers.IO) {
                    apiClient.displayPreferencesApi.getDisplayPreferences(
                        displayPreferencesId = Constants.DISPLAY_PREFERENCES_ID_USER_SETTINGS,
                        client = Constants.DISPLAY_PREFERENCES_CLIENT_EMBY,
                    ).content.customPrefs
                }
                prefs[Constants.DISPLAY_PREFERENCES_SKIP_BACK_LENGTH]?.toLongOrNull()?.let { skipBackMs = it }
                prefs[Constants.DISPLAY_PREFERENCES_SKIP_FORWARD_LENGTH]?.toLongOrNull()?.let { skipForwardMs = it }
            } catch (e: ApiClientException) {
                Timber.e(e, "Failed to load display preferences")
            }
        }
        viewModelScope.launch {
            try {
                autoPlayNext = withContext(Dispatchers.IO) {
                    apiClient.userApi.getCurrentUser().content.configuration?.enableNextEpisodeAutoPlay
                } ?: false
            } catch (e: ApiClientException) {
                Timber.e(e, "Failed to load auto play preference")
            }
        }
        // Commands from the web UI (remote control, etc.)
        viewModelScope.launch {
            for (event in playerEventChannel) {
                when (event) {
                    PlayerEvent.Pause -> controller?.setPaused(true)
                    PlayerEvent.Resume -> controller?.setPaused(false)
                    PlayerEvent.Stop, PlayerEvent.Destroy -> close()
                    is PlayerEvent.Seek -> controller?.seekTo(event.duration.inWholeMilliseconds / MS_PER_SECOND)
                    is PlayerEvent.SetVolume -> setVolume(event.volume)
                }
            }
        }
    }

    /**
     * Create the mpv instance. Returns false if libmpv could not be initialized.
     */
    fun setupController(): Boolean {
        if (controller != null) return true
        return try {
            controller = MpvController(getApplication()).also { it.listener = this }
            true
        } catch (e: Throwable) {
            Timber.e(e, "Failed to initialize mpv")
            false
        }
    }

    suspend fun start(playOptions: PlayOptions, preferences: PlayerWebPreferences?): PlayerException? {
        queue = playOptions.ids
        queueIndex = playOptions.startIndex
        val itemId = queue.getOrNull(queueIndex) ?: playOptions.mediaSourceId?.toUUIDOrNull()
            ?: return PlayerException.InvalidPlayOptions()

        maxStreamingBitrate = preferences?.let { prefs ->
            withContext(Dispatchers.IO) {
                runCatching {
                    val endpoint by apiClient.systemApi.getEndpointInfo()
                    if (endpoint.isInNetwork) prefs.maxStreamingBitrateLocal else prefs.maxStreamingBitrateRemote
                }.getOrNull()
            }
        }

        return playItem(
            itemId = itemId,
            mediaSourceId = playOptions.mediaSourceId,
            startTime = playOptions.startPosition,
            audioStreamIndex = playOptions.audioStreamIndex,
            subtitleStreamIndex = playOptions.subtitleStreamIndex,
        )
    }

    private suspend fun playItem(
        itemId: UUID,
        mediaSourceId: String? = null,
        startTime: Duration? = null,
        audioStreamIndex: Int? = null,
        subtitleStreamIndex: Int? = null,
    ): PlayerException? {
        val controller = controller ?: return PlayerException.UnsupportedContent()
        _buffering.value = true

        val source = mediaSourceResolver.resolveMediaSource(
            itemId = itemId,
            mediaSourceId = mediaSourceId,
            deviceProfile = deviceProfile,
            maxStreamingBitrate = maxStreamingBitrate,
            startTime = startTime,
            audioStreamIndex = audioStreamIndex,
            subtitleStreamIndex = subtitleStreamIndex,
        ).getOrElse { error ->
            return error as? PlayerException ?: PlayerException.UnsupportedContent(error)
        }

        // Stop the previous item (queue navigation, episode switch): reported once, here
        stopProgressUpdates()
        val previousSeriesId = mediaSource?.item?.seriesId
        mediaSource?.let { previous -> reportStop(previous, finished = endedNaturally) }

        mediaSource = source
        initialTracksApplied = false
        startReported = false
        endedNaturally = false
        _title.value = source.getName(getApplication())
        _hasNext.value = queueIndex < queue.lastIndex
        _hasPrevious.value = queueIndex > 0
        // Episodes panel / next episode of the new item (keep the old list until refreshed if same series)
        episodesJob?.cancel()
        nextEpisodeResolved = false
        _nextEpisode.value = null
        if (source.item?.seriesId == null || source.item?.seriesId != previousSeriesId) _episodeList.value = null
        loadEpisodes()
        _position.value = 0.0
        _duration.value = source.runTime.inWholeMilliseconds / MS_PER_SECOND

        val url = buildStreamUrl(source)
        // Jellyfin's HLS transcode playlists cover the whole item (StartTimeTicks only tells the encoder where
        // to begin), so mpv seeks to the resume position in every case, like the ExoPlayer player does.
        val startSeconds = source.startTime.inWholeMilliseconds / MS_PER_SECOND
        loadMediaSegments(source, startSeconds)
        val subtitles = source.externalSubtitleStreams.map { stream ->
            ExternalSubtitle(
                url = apiClient.createUrl(stream.deliveryUrl),
                title = stream.displayTitle,
                language = stream.language,
            )
        }
        Timber.i("mpv: playing %s (%s), start %.1f s, %d external subtitles", source.itemId, source.playMethod, startSeconds, subtitles.size)
        controller.load(url, startSeconds, listOf(authorizationHeader()), subtitles, playWhenReady = true)
        return null
    }

    private fun buildStreamUrl(source: RemoteJellyfinMediaSource): String {
        val sourceInfo = source.sourceInfo
        return when (source.playMethod) {
            PlayMethod.DIRECT_PLAY -> when (sourceInfo.protocol) {
                MediaProtocol.HTTP -> requireNotNull(sourceInfo.path)
                else -> apiClient.videosApi.getVideoStreamUrl(
                    itemId = source.itemId,
                    static = true,
                    playSessionId = source.playSessionId,
                    mediaSourceId = source.id,
                    deviceId = apiClient.deviceInfo.id,
                )
            }
            PlayMethod.DIRECT_STREAM -> apiClient.videosApi.getVideoStreamByContainerUrl(
                itemId = source.itemId,
                container = requireNotNull(sourceInfo.container),
                playSessionId = source.playSessionId,
                mediaSourceId = source.id,
                deviceId = apiClient.deviceInfo.id,
            )
            PlayMethod.TRANSCODE -> apiClient.createUrl(requireNotNull(sourceInfo.transcodingUrl))
        }
    }

    private fun authorizationHeader(): String {
        val value = AuthorizationHeaderBuilder.buildHeader(
            clientName = apiClient.clientInfo.name,
            clientVersion = apiClient.clientInfo.version,
            deviceId = apiClient.deviceInfo.id,
            deviceName = apiClient.deviceInfo.name,
            accessToken = apiClient.accessToken,
        )
        // http-header-fields is a comma separated list: commas inside a value must be escaped
        return "Authorization: $value".replace(",", "\\,")
    }

    // Controls
    fun togglePause() = controller?.togglePause()

    fun seekTo(seconds: Double) = controller?.seekTo(seconds)

    fun rewind() = controller?.seekBy(-skipBackMs / MS_PER_SECOND)

    fun fastForward() = controller?.seekBy(skipForwardMs / MS_PER_SECOND)

    fun setSpeed(value: Double) {
        speed = value
        controller?.setSpeed(value)
    }

    fun setHwdec(mode: String) = controller?.setHwdec(mode)

    fun selectAudioTrack(track: MpvTrack) {
        controller?.selectAudio(track.id)
        findJellyfinStream(track, MediaStreamType.AUDIO)?.let { mediaSource?.selectAudioStream(it) }
        reportProgressAsync()
    }

    fun selectSubtitleTrack(track: MpvTrack?) {
        controller?.selectSubtitle(track?.id)
        val stream = track?.let { findJellyfinStream(it, MediaStreamType.SUBTITLE) }
        mediaSource?.selectSubtitleStream(stream)
        reportProgressAsync()
    }

    /** Skip the segment currently exposed by [skippableSegment]. */
    fun skipCurrentSegment() {
        val segment = _skippableSegment.value ?: return
        _skippableSegment.value = null
        seekPastSegment(segment)
    }

    // Media segments (same behaviour as PlayerViewModel.applyMediaSegments for ExoPlayer)
    private fun loadMediaSegments(source: RemoteJellyfinMediaSource, startSeconds: Double) {
        mediaSegmentsJob?.cancel()
        autoSkipSegments = emptyList()
        askToSkipSegments = emptyList()
        _skippableSegment.value = null
        _segmentMarkers.value = emptyList()
        // Position the item starts from: a segment starting there (e.g. an intro at 0) is crossed by the first updates
        lastPositionSeconds = startSeconds - SEGMENT_START_EPSILON_SECONDS

        val item = source.item ?: return
        mediaSegmentsJob = viewModelScope.launch {
            val segments = mediaSegmentRepository.getSegmentsForItem(item)
            if (mediaSource !== source) return@launch
            val autoSkip = mutableListOf<MediaSegmentDto>()
            val askToSkip = mutableListOf<MediaSegmentDto>()
            for (segment in segments) {
                if (segment.end <= segment.start) continue
                when (mediaSegmentRepository.getMediaSegmentAction(segment)) {
                    MediaSegmentAction.SKIP -> autoSkip.add(segment)
                    MediaSegmentAction.ASK_TO_SKIP -> askToSkip.add(segment)
                    MediaSegmentAction.NOTHING -> Unit
                }
            }
            autoSkipSegments = autoSkip
            _segmentMarkers.value = segments.filter { it.end > it.start }.sortedBy { it.start }.map { segment ->
                SegmentMarker(
                    type = segment.type,
                    startSeconds = segment.start.inWholeMilliseconds / MS_PER_SECOND,
                    endSeconds = segment.end.inWholeMilliseconds / MS_PER_SECOND,
                )
            }
            askToSkipSegments = askToSkip
            Timber.i("mpv: %d media segments (%d auto skip, %d ask to skip)", segments.size, autoSkip.size, askToSkip.size)
            updateSkippableSegment(_position.value ?: 0.0)
        }
    }

    private fun clearMediaSegments() {
        mediaSegmentsJob?.cancel()
        mediaSegmentsJob = null
        autoSkipSegments = emptyList()
        askToSkipSegments = emptyList()
        lastPositionSeconds = null
        _skippableSegment.value = null
        _segmentMarkers.value = emptyList()
    }

    /**
     * Called for every mpv position update (main thread, several times per second).
     *
     * Auto skip mirrors ExoPlayer's PlayerMessage (position = segment start, min 1 ms, not deleted after
     * delivery): it fires when *playback* crosses the segment start, i.e. the previous update was before the
     * start and the current one is at/after it, with a gap small enough to be normal playback rather than a
     * seek. Consequences, identical to ExoPlayer:
     * - the seek to the segment end happens once per crossing: right after it the position is past the end,
     *   and the next updates no longer cross the start, so there is no seek loop;
     * - seeking back *before* the start and playing through skips again;
     * - seeking directly *into* the segment does not auto skip (the user wants to watch it).
     */
    private fun handleMediaSegments(seconds: Double) {
        val previous = lastPositionSeconds
        lastPositionSeconds = seconds
        if (previous != null && seconds > previous && seconds - previous <= MAX_PLAYBACK_STEP_SECONDS) {
            val crossed = autoSkipSegments.firstOrNull { segment ->
                val start = segmentStartSeconds(segment)
                previous < start && seconds >= start && seconds < segmentEndSeconds(segment)
            }
            if (crossed != null) {
                Timber.i("mpv: auto skipping %s segment", crossed.type)
                // Avoid crossing the start again from the stale position until mpv reports the new one
                lastPositionSeconds = null
                seekPastSegment(crossed)
                return
            }
        }
        updateSkippableSegment(seconds)
    }

    private fun updateSkippableSegment(seconds: Double) {
        val segment = askToSkipSegments.firstOrNull { segment ->
            seconds >= segmentStartSeconds(segment) && seconds < segmentEndSeconds(segment)
        }
        if (_skippableSegment.value != segment) _skippableSegment.value = segment
    }

    private fun seekPastSegment(segment: MediaSegmentDto) {
        var target = segmentEndSeconds(segment) + SEGMENT_END_EPSILON_SECONDS
        // An outro lasting until the end: stay just before the end, the keep-open logic handles the rest
        val duration = _duration.value ?: 0.0
        if (duration > 0 && target > duration) target = duration
        controller?.seekTo(target)
    }

    // Segments at position 0 would never be crossed, use a minimum of 1 ms like ExoPlayer
    private fun segmentStartSeconds(segment: MediaSegmentDto): Double =
        (segment.start.inWholeMilliseconds / MS_PER_SECOND).coerceAtLeast(SEGMENT_START_EPSILON_SECONDS)

    private fun segmentEndSeconds(segment: MediaSegmentDto): Double = segment.end.inWholeMilliseconds / MS_PER_SECOND

    fun next() {
        if (queueIndex >= queue.lastIndex) return
        viewModelScope.launch { playItem(queue[++queueIndex]) }
    }

    fun previous() {
        if ((_position.value ?: 0.0) > RESTART_THRESHOLD_SECONDS || queueIndex == 0) {
            controller?.seekTo(0.0)
            return
        }
        viewModelScope.launch { playItem(queue[--queueIndex]) }
    }

    fun close() {
        if (_closed.value == true) return
        stopProgressUpdates()
        clearMediaSegments()
        switchJob?.cancel()
        clearEpisodes()
        mediaSource?.let { reportStop(it, finished = endedNaturally) }
        mediaSource = null
        controller?.stop()
        _closed.value = true
    }

    private fun setVolume(percent: Int) {
        if (audioManager.isVolumeFixed) return
        val stream = AudioManager.STREAM_MUSIC
        audioManager.setStreamVolume(stream, audioManager.getVolumeRange(stream).scaleInRange(percent), 0)
    }

    // Track mapping between mpv and Jellyfin
    private fun findJellyfinStream(track: MpvTrack, type: MediaStreamType): MediaStream? {
        val source = mediaSource ?: return null
        val streams = source.mediaStreams.filter { it.type == type }
        if (track.isExternal) {
            val externals = streams.filter { it.deliveryMethod == SubtitleDeliveryMethod.EXTERNAL }
            val mpvExternals = _tracks.value.orEmpty().filter { it.type == track.type && it.isExternal }
            return externals.getOrNull(mpvExternals.indexOfFirst { it.id == track.id })
        }
        if (source.playMethod != PlayMethod.TRANSCODE) {
            track.ffIndex?.let { ffIndex -> streams.find { it.index == ffIndex && !it.isExternal }?.let { return it } }
        }
        val embedded = streams.filter { !it.isExternal && it.deliveryMethod != SubtitleDeliveryMethod.EXTERNAL }
        val mpvEmbedded = _tracks.value.orEmpty().filter { it.type == track.type && !it.isExternal }
        return embedded.getOrNull(mpvEmbedded.indexOfFirst { it.id == track.id })
    }

    private fun findMpvTrack(stream: MediaStream, tracks: List<MpvTrack>): MpvTrack? {
        val source = mediaSource ?: return null
        val mpvType = if (stream.type == MediaStreamType.AUDIO) "audio" else "sub"
        val candidates = tracks.filter { it.type == mpvType }
        val isExternal = stream.deliveryMethod == SubtitleDeliveryMethod.EXTERNAL
        if (isExternal) {
            val externals = source.mediaStreams.filter { it.deliveryMethod == SubtitleDeliveryMethod.EXTERNAL }
            return candidates.filter { it.isExternal }.getOrNull(externals.indexOf(stream))
        }
        if (source.playMethod != PlayMethod.TRANSCODE) {
            candidates.find { !it.isExternal && it.ffIndex == stream.index }?.let { return it }
        }
        val embedded = source.mediaStreams.filter {
            it.type == stream.type && !it.isExternal && it.deliveryMethod != SubtitleDeliveryMethod.EXTERNAL
        }
        return candidates.filter { !it.isExternal }.getOrNull(embedded.indexOf(stream))
    }

    /** Apply the audio / subtitle selection requested by Jellyfin, once mpv knows the tracks. */
    private fun applyInitialTracks(tracks: List<MpvTrack>) {
        val source = mediaSource ?: return
        if (initialTracksApplied || tracks.isEmpty()) return
        // Wait until the external subtitles have been added
        val externalCount = tracks.count { it.type == "sub" && it.isExternal }
        if (externalCount < source.externalSubtitleStreams.size) return
        initialTracksApplied = true

        if (source.playMethod != PlayMethod.TRANSCODE) {
            source.selectedAudioStream?.let { stream -> findMpvTrack(stream, tracks)?.let { controller?.selectAudio(it.id) } }
        }
        val subtitle = source.selectedSubtitleStream
        when {
            subtitle == null -> controller?.selectSubtitle(null)
            // Burned in by the server
            subtitle.deliveryMethod == SubtitleDeliveryMethod.ENCODE -> controller?.selectSubtitle(null)
            else -> findMpvTrack(subtitle, tracks)?.let { controller?.selectSubtitle(it.id) }
        }
    }

    // MpvController.Listener
    override fun onFileLoaded() {
        _error.value = null
    }

    override fun onPlaybackRestart() {
        _buffering.value = false
        val source = mediaSource ?: return
        if (!startReported) {
            startReported = true
            reportStart(source)
            startProgressUpdates()
        }
    }

    override fun onEndFile(reason: Int, error: Int) {
        Timber.i("mpv: end of file, reason %d, error %d", reason, error)
        when (reason) {
            MpvEndFileReason.MPV_END_FILE_REASON_EOF -> {
                endedNaturally = true
                playNextAfterEnd()
            }
            MpvEndFileReason.MPV_END_FILE_REASON_ERROR -> {
                _error.value = PlayerException.UnsupportedContent()
                close()
            }
        }
    }

    override fun onPositionChanged(seconds: Double) {
        _position.value = seconds
        handleMediaSegments(seconds)
        // With keep-open=always, mpv pauses on the last frame instead of sending END_FILE(EOF)
        val duration = _duration.value ?: 0.0
        if (duration > 0 && seconds >= duration - END_TOLERANCE_SECONDS && _paused.value == true && !endedNaturally) {
            endedNaturally = true
            playNextAfterEnd()
        }
    }

    override fun onDurationChanged(seconds: Double) {
        if (seconds > 0) _duration.value = seconds
    }

    override fun onPauseChanged(paused: Boolean) {
        _paused.value = paused
        reportProgressAsync()
        // keep-open: reaching the end pauses playback, re-check the end condition
        onPositionChanged(_position.value ?: 0.0)
    }

    override fun onBufferingChanged(buffering: Boolean) {
        _buffering.value = buffering
    }

    override fun onTracksChanged(tracks: List<MpvTrack>) {
        _tracks.value = tracks
        applyInitialTracks(tracks)
    }

    override fun onHwdecChanged(hwdec: String) {
        _hwdec.value = hwdec
    }

    // Server reporting
    private fun startProgressUpdates() {
        progressJob?.cancel()
        progressJob = viewModelScope.launch {
            while (true) {
                delay(Constants.PLAYER_TIME_UPDATE_RATE)
                controller?.logStats()
                reportProgress()
            }
        }
    }

    private fun stopProgressUpdates() {
        progressJob?.cancel()
        progressJob = null
    }

    private fun currentPositionTicks(): Long = (_position.value ?: 0.0).seconds.inWholeTicks

    private fun reportStart(source: RemoteJellyfinMediaSource) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    apiClient.playStateApi.reportPlaybackStart(
                        PlaybackStartInfo(
                            itemId = source.itemId,
                            playMethod = source.playMethod,
                            playSessionId = source.playSessionId,
                            liveStreamId = source.liveStreamId,
                            audioStreamIndex = source.selectedAudioStream?.index,
                            subtitleStreamIndex = source.selectedSubtitleStream?.index,
                            isPaused = _paused.value == true,
                            isMuted = false,
                            canSeek = true,
                            positionTicks = source.startTime.inWholeTicks,
                            volumeLevel = audioManager.getVolumeLevelPercent(),
                            repeatMode = RepeatMode.REPEAT_NONE,
                            playbackOrder = PlaybackOrder.DEFAULT,
                        ),
                    )
                }
            } catch (e: ApiClientException) {
                Timber.e(e, "Failed to report playback start")
            }
        }
    }

    private fun reportProgressAsync() {
        if (!startReported) return
        viewModelScope.launch { reportProgress() }
    }

    private suspend fun reportProgress() {
        val source = mediaSource ?: return
        try {
            withContext(Dispatchers.IO) {
                apiClient.playStateApi.reportPlaybackProgress(
                    PlaybackProgressInfo(
                        itemId = source.itemId,
                        playMethod = source.playMethod,
                        playSessionId = source.playSessionId,
                        liveStreamId = source.liveStreamId,
                        audioStreamIndex = source.selectedAudioStream?.index,
                        subtitleStreamIndex = source.selectedSubtitleStream?.index,
                        isPaused = _paused.value == true,
                        isMuted = false,
                        canSeek = true,
                        positionTicks = currentPositionTicks(),
                        volumeLevel = audioManager.getVolumeLevelPercent(),
                        repeatMode = RepeatMode.REPEAT_NONE,
                        playbackOrder = PlaybackOrder.DEFAULT,
                    ),
                )
            }
        } catch (e: ApiClientException) {
            Timber.e(e, "Failed to report playback progress")
        }
    }

    private fun reportStop(source: RemoteJellyfinMediaSource, finished: Boolean) {
        val positionTicks = if (finished) source.runTime.inWholeTicks else currentPositionTicks()
        // viewModelScope may already be cancelled
        CoroutineScope(Dispatchers.IO).launch {
            try {
                apiClient.playStateApi.reportPlaybackStopped(
                    PlaybackStopInfo(
                        itemId = source.itemId,
                        positionTicks = positionTicks,
                        playSessionId = source.playSessionId,
                        liveStreamId = source.liveStreamId,
                        failed = false,
                    ),
                )
                if (finished) apiClient.playStateApi.markPlayedItem(itemId = source.itemId)
                if (source.playMethod == PlayMethod.TRANSCODE) {
                    apiClient.hlsSegmentApi.stopEncodingProcess(
                        deviceId = apiClient.deviceInfo.id,
                        playSessionId = source.playSessionId,
                    )
                }
            } catch (e: ApiClientException) {
                Timber.e(e, "Failed to report playback stop")
            }
        }
    }

    override fun onCleared() {
        stopProgressUpdates()
        mediaSource?.let { reportStop(it, finished = endedNaturally) }
        mediaSource = null
        controller?.release()
        controller = null
    }

    companion object {
        private const val MS_PER_SECOND = 1000.0
        private const val TICKS_PER_SECOND = 10_000_000.0
        private const val RESTART_THRESHOLD_SECONDS = 5.0
        private const val END_TOLERANCE_SECONDS = 0.5
        private const val SEGMENT_START_EPSILON_SECONDS = 0.001
        private const val SEGMENT_END_EPSILON_SECONDS = 0.001

        /** Largest jump between two position updates still considered normal playback (not a seek). */
        private const val MAX_PLAYBACK_STEP_SECONDS = 1.5
    }
}
