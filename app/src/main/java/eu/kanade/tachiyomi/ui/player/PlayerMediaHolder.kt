package eu.kanade.tachiyomi.ui.player

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import androidx.media.AudioAttributesCompat
import androidx.media.AudioFocusRequestCompat
import androidx.media.AudioManagerCompat
import animiru.feature.mpvfiles.MpvConfig.Companion.MPV_DIR
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.data.connections.discord.DiscordRPCService
import eu.kanade.tachiyomi.data.connections.discord.PlayerData
import eu.kanade.tachiyomi.data.torrentServer.service.TorrentServerService
import eu.kanade.tachiyomi.di.appGraph
import eu.kanade.tachiyomi.source.isNsfw
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.torrentServer.TorrentServerApi
import eu.kanade.tachiyomi.torrentServer.TorrentServerUtils
import eu.kanade.tachiyomi.ui.player.utils.ChapterUtils.Companion.getStringRes
import eu.kanade.tachiyomi.util.system.toast
import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.core.common.util.system.UrlUtils
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.i18n.aniyomi.AYMR
import java.util.Calendar
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.time.Duration.Companion.milliseconds

// ANK -->
/**
 * Owns playback for as long as it runs: the [PlayerViewModel] and with it the mpv instance, the
 * media session, audio focus, and the episode loading, autoplay and Discord status that used to
 * live in [PlayerActivity].
 *
 * One exists per process at most ([current]). The activity attaches to it as its [Host] while it
 * is shown and only draws the video and the controls. When the activity is destroyed while
 * [PlayerBackgroundService] keeps the app in the foreground, playback carries on here; a new
 * activity attaches to it again from the notification. [release] ends it and frees the native
 * player, and only then: nothing else closes the mpv instance.
 *
 * Based on the service-owned player of Animiru's unmerged PR #206 (SoAboveSoBelow).
 */
class PlayerMediaHolder private constructor(
    private val app: Application,
    restoredState: Bundle?,
) : ViewModelStoreOwner {

    /** What the attached [PlayerActivity] does for the holder. */
    interface Host {
        val isInPictureInPicture: Boolean

        /** View model events that need a window: brightness, keyboard, sharing... */
        fun onUiEvent(event: PlayerViewModel.Event)

        fun onPauseChanged(paused: Boolean)

        fun onVideoAspectChanged()

        fun onFileLoaded()

        fun onMediaButtonPause()

        /** Closes the player screen; the holder is released once it is gone. */
        fun close()
    }

    private val graph = app.appGraph
    private val playerPreferences = graph.playerPreferences
    private val gesturePreferences = graph.gesturePreferences
    private val audioPreferences = graph.audioPreferences
    private val advancedPlayerPreferences = graph.advancedPlayerPreferences
    private val subtitlePreferences = graph.subtitlePreferences
    private val connectionsPreferences = graph.connectionsPreferences
    private val mpvConfig = graph.mpvConfig

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override val viewModelStore = ViewModelStore()

    /**
     * The view model's restorable state: the episode, quality, position and tracks. The activity saves it with its
     * own state, so a player the system killed in the background comes back where it was.
     */
    @Suppress("DEPRECATION") // Bundle.get: the values are whatever the view model saved
    private val savedState = SavedStateHandle(
        restoredState?.keySet()?.associateWith { restoredState.get(it) }.orEmpty(),
    )

    val viewModel: PlayerViewModel
    val mpv: MPV get() = viewModel.mpv

    var host: Host? = null
        private set

    /** Set once playback is being torn down; mpv events arriving after it are ignored. */
    var isExiting = false
        private set

    private var released = false

    private val observer = PlayerObserver(this)

    private var mediaSession: MediaSession? = null
    private var audioFocusRequest: AudioFocusRequestCompat? = null
    private var restoreAudioFocus: () -> Unit = {}

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) viewModel.pause()
        }
    }

    fun attach(host: Host) {
        this.host = host
    }

    fun detach(host: Host) {
        if (this.host === host) this.host = null
    }

    /** The view model's state for the activity to save; given back to [getOrCreate] after the process died. */
    fun saveState(): Bundle = bundleOf(*savedState.keys().map { it to savedState.get<Any?>(it) }.toTypedArray())

    /** Whether this holder is playing [animeId] already, so a new player screen can reuse it. */
    fun isPlaying(animeId: Long): Boolean = viewModel.currentAnime.value?.id == animeId

    private fun writeMpvConfig() {
        val mpvDir = UniFile.fromFile(app.filesDir)?.createDirectory(MPV_DIR)
        if (mpvDir == null) {
            logcat(LogPriority.ERROR) { "Failed to create MPV directory: $MPV_DIR in ${app.filesDir}" }
        } else {
            mpvDir.createFile("mpv.conf")?.writeText(advancedPlayerPreferences.mpvConf().get())
            mpvDir.createFile("input.conf")?.writeText(advancedPlayerPreferences.mpvInput().get())
        }

        // mpv reads scripts/, script-opts/ and shaders/ during init, so it must not start while
        // MpvConfig is midway through deleting and rewriting them. MainActivity.startPlayerActivity waits for the copy
        // off the main thread, so this only blocks for a player opened some other way within the copy at app start.
        if (!mpvConfig.isCopying) return
        val copied = runBlocking {
            withTimeoutOrNull(MPV_COPY_AWAIT_TIMEOUT_MS.milliseconds) { mpvConfig.awaitCopy() } != null
        }
        if (!copied) {
            logcat(LogPriority.WARN) { "Timed out waiting for the mpv config copy; initializing anyway" }
        }
    }

    private fun UniFile.writeText(text: String) {
        openOutputStream().use { it.write(text.toByteArray()) }
    }

    // ---- Loading ----

    /** Opens [episodeId] of [animeId], saving the progress of whatever played before. */
    fun open(animeId: Long, episodeId: Long, hostList: String, hostIndex: Int, vidIndex: Int) {
        viewModel.saveCurrentEpisodeWatchingProgress()

        scope.launchNonCancellable {
            viewModel.updateIsLoadingEpisode(true)
            viewModel.updateIsLoadingHosters(true)

            val initResult = viewModel.init(animeId, episodeId, hostList, hostIndex, vidIndex)
            if (!initResult.second.getOrDefault(false)) {
                val exception = initResult.second.exceptionOrNull() ?: IllegalStateException("Unknown error")
                withUIContext { setInitialEpisodeError(exception) }
            }

            viewModel.updateIsLoadingHosters(false)

            scope.launch {
                viewModel.loadHosters(
                    source = viewModel.currentSource.value!!,
                    hosterList = initResult.first.hosterList ?: emptyList(),
                    hosterIndex = initResult.first.videoIndex.first,
                    videoIndex = initResult.first.videoIndex.second,
                )
            }
        }
    }

    private fun onEvent(event: PlayerViewModel.Event) {
        when (event) {
            is PlayerViewModel.Event.ChangeEpisode -> changeEpisode(event.episodeId, event.autoPlay)
            is PlayerViewModel.Event.SetVideo -> setVideo(event.video)
            is PlayerViewModel.Event.SetVideoLoadError -> setInitialEpisodeError(event.error)
            is PlayerViewModel.Event.ShowToast -> host?.onUiEvent(event) ?: app.toast(event.stringResource)
            is PlayerViewModel.Event.ShowToastString -> host?.onUiEvent(event) ?: app.toast(event.string)
            else -> host?.onUiEvent(event)
        }
    }

    /**
     * Switches to the episode based on [episodeId],
     * @param episodeId id of the episode to switch the player to
     * @param autoPlay whether the episode is switching due to auto play
     */
    internal fun changeEpisode(episodeId: Long?, autoPlay: Boolean = false) {
        viewModel.sheetShown.update { _ -> Sheets.None }
        viewModel.panelShown.update { _ -> Panels.None }
        viewModel.pause()
        viewModel.clearTracks()
        viewModel.isLoading.update { _ -> true }
        viewModel.resetHosterState()

        scope.launch {
            viewModel.updateIsLoadingEpisode(true)
            viewModel.updateIsLoadingHosters(true)
            viewModel.cancelHosterVideoLinksJob()

            val pipEpisodeToasts = playerPreferences.pipEpisodeToasts().get()
            val switchMethod = viewModel.loadEpisode(episodeId)

            viewModel.updateIsLoadingHosters(false)

            when (switchMethod) {
                null -> {
                    if (viewModel.currentAnime.value != null && !autoPlay) {
                        app.toast(AYMR.strings.no_next_episode)
                    }
                    viewModel.isLoading.update { _ -> false }
                }

                else -> {
                    if (switchMethod.hosterList != null) {
                        when {
                            switchMethod.hosterList.isEmpty() -> setInitialEpisodeError(
                                PlayerViewModel.ExceptionWithStringResource(
                                    "Hoster list is empty",
                                    AYMR.strings.no_hosters,
                                ),
                            )
                            else -> {
                                viewModel.loadHosters(
                                    source = switchMethod.source,
                                    hosterList = switchMethod.hosterList,
                                    hosterIndex = -1,
                                    videoIndex = -1,
                                )
                            }
                        }
                    } else {
                        logcat(LogPriority.ERROR) { "Error getting links" }
                    }

                    if (host?.isInPictureInPicture == true && pipEpisodeToasts) {
                        app.toast(switchMethod.episodeTitle)
                    }
                }
            }
        }

        viewModel.updateHasPreviousEpisode(viewModel.getCurrentEpisodeIndex() != 0)
        viewModel.updateHasNextEpisode(
            viewModel.getCurrentEpisodeIndex() != viewModel.currentPlaylist.value.size - 1,
        )
    }

    private fun setVideo(video: Video?, position: Long? = null) {
        if (isExiting) return
        if (video == null) return

        viewModel.setIsStopped(false)
        setHttpOptions(video)

        if (viewModel.isLoadingEpisode.value) {
            viewModel.currentEpisode.value?.let { episode ->
                val preservePos = playerPreferences.preserveWatchingPosition().get()
                // ANK: a player the system killed resumes where it was, even where the progress is not saved
                val resumePosition = position
                    ?: viewModel.takeRestoredPosition()
                    ?: if (episode.seen && !preservePos) {
                        0L
                    } else {
                        episode.last_second_seen
                    }
                mpv.command("set", "start", "${resumePosition / 1000F}")
            }
        } else {
            viewModel.pos?.let {
                mpv.command("set", "start", "$it")
            }
        }

        if (video.videoUrl.startsWith(TorrentServerUtils.hostUrl) ||
            video.videoUrl.startsWith("magnet") ||
            video.videoUrl.endsWith(".torrent")
        ) {
            scope.launchIO {
                TorrentServerService.start()
                TorrentServerService.wait(10)
                torrentLinkHandler(video.videoUrl, video.videoTitle, video.mpvArgs)
            }
        } else {
            loadFile(parseVideoUrl(video.videoUrl)!!, video.mpvArgs)
        }

        updateDiscordRPC(exitingPlayer = false)
    }

    /**
     * Issues a `loadfile` for [url], appending the per-file options that have to apply no matter
     * which branch started the load. Keeping this in one place is what stops the torrent path from
     * inheriting the previous file's `sid`/`aid`.
     */
    private fun loadFile(url: String, mpvArgs: List<Pair<String, String>> = emptyList()) {
        if (isExiting) return
        // We handle selecting these in the viewmodel
        val forcedOptions = listOf(
            Pair("sid", "no"),
            Pair("aid", "no"),
        )

        viewModel.segmentFailedAt = 0L // ANK
        mpv.command(
            "loadfile",
            url,
            "replace",
            "0",
            formatMpvOptions(mpvArgs + forcedOptions),
        )
    }

    private fun torrentLinkHandler(
        videoUrl: String,
        quality: String,
        mpvArgs: List<Pair<String, String>> = emptyList(),
    ) {
        var index = 0

        // check if link is from localSource
        if (videoUrl.startsWith("content://")) {
            val videoInputStream = app.contentResolver.openInputStream(videoUrl.toUri())
            val torrent = TorrentServerApi.uploadTorrent(videoInputStream!!, quality, "", "", false)
            val torrentUrl = TorrentServerUtils.getTorrentPlayLink(torrent, 0)
            loadFile(torrentUrl, mpvArgs)
            return
        }

        // check if link is from magnet, in that check if index is present
        if (videoUrl.startsWith("magnet")) {
            if (videoUrl.contains("index=")) {
                index = try {
                    videoUrl.substringAfter("index=").toInt()
                } catch (_: NumberFormatException) {
                    0
                }
            }
        }

        val currentTorrent = TorrentServerApi.addTorrent(videoUrl, quality, "", "", false)
        val videoTorrentUrl = TorrentServerUtils.getTorrentPlayLink(currentTorrent, index)
        loadFile(videoTorrentUrl, mpvArgs)
    }

    /**
     * Called if the initial load couldn't load the videos of the episode. In this case the player
     * is closed and a toast is shown to the user.
     */
    private fun setInitialEpisodeError(error: Throwable) {
        if (error is PlayerViewModel.ExceptionWithStringResource) {
            app.toast(error.stringResource)
        } else {
            app.toast(error.message)
        }
        logcat(LogPriority.ERROR, error)
        closePlayer()
    }

    private fun parseVideoUrl(videoUrl: String?): String? {
        return videoUrl?.toUri()?.resolveUri(app) ?: videoUrl
    }

    private fun setHttpOptions(video: Video) {
        if (viewModel.isEpisodeOnline() != true) return
        val source = viewModel.currentSource.value as? HttpSource ?: return

        val headers = (video.headers ?: source.headers)
            .toMultimap()
            .mapValues { it.value.firstOrNull() ?: "" }
            .toMutableMap()

        val httpHeaderString = headers.map {
            it.key + ": " + it.value.replace(",", "\\,")
        }.joinToString(",")

        mpv.setOptionString("http-header-fields", httpHeaderString)
    }

    // ---- mpv events ----

    internal fun onObserverEvent(property: String, value: Boolean) {
        if (isExiting) return
        when (property) {
            "pause" -> {
                host?.onPauseChanged(value)
                updateDiscordRPC(exitingPlayer = false)
            }
            // ANK -->
            "eof-reached" -> if (value) {
                if (isPrematureEnd()) {
                    app.toast("Stream failed before the end")
                    onPlaybackFailure()
                } else if (playerPreferences.autoplayEnabled().get()) {
                    viewModel.changeEpisode(previous = false, autoPlay = true)
                }
            }
            // ANK <--
        }
    }

    internal fun onObserverEvent(property: String, value: String) {
        if (isExiting) return
        when (property.substringBeforeLast("/")) {
            "user-data/aniyomi" -> viewModel.handleLuaInvocation(property, value)
        }
    }

    internal fun onObserverEvent(property: String, @Suppress("UNUSED_PARAMETER") value: Double) {
        if (isExiting) return
        when (property) {
            "video-params/aspect" -> host?.onVideoAspectChanged()
        }
    }

    internal fun onEvent(eventId: Int, node: MPVNode) {
        if (isExiting) return
        when (eventId) {
            MPV.mpvEvent.MPV_EVENT_FILE_LOADED -> {
                fileLoaded()
                updateMetadata()
            }
            // A seek moves the position the media session extrapolates from
            MPV.mpvEvent.MPV_EVENT_PLAYBACK_RESTART -> mediaSession?.setPlaybackState(
                playbackState(mpv.getPropertyBoolean("pause") ?: true),
            )
            MPV.mpvEvent.MPV_EVENT_END_FILE -> {
                val errorNode = node.asMap()?.get("file_error") ?: return
                var errorMessage = errorNode.asString() ?: "Error: File ended"

                val httpError = observer.httpError
                if (!httpError.isNullOrEmpty()) {
                    errorMessage += ": $httpError"
                    observer.httpError = null
                }

                logcat(LogPriority.ERROR) { errorMessage }
                app.toast(errorMessage)

                onPlaybackFailure()
            }
        }
    }

    // ANK -->
    internal fun onSegmentFailure() {
        viewModel.segmentFailedAt = SystemClock.elapsedRealtime()
    }

    /** Whether "end of file" really means the stream broke: it stopped short, or segments were failing. */
    private fun isPrematureEnd(): Boolean {
        val duration = mpv.getPropertyDouble("duration") ?: return true
        val position = mpv.getPropertyDouble("time-pos") ?: return true
        return duration <= 0 || position < duration - 10 || viewModel.isStreamFailing()
    }

    private fun onPlaybackFailure() {
        viewModel.setCurrentVideoError()

        if (playerPreferences.switchOnFailure().get()) {
            if (!viewModel.loadBestVideo()) closePlayer()
        } else {
            viewModel.setIsStopped(true)
        }
    }
    // ANK <--

    internal fun onTrackLoadedFailure(url: String) {
        viewModel.onTrackLoadedFailure(url)
    }

    private fun fileLoaded() {
        if (isExiting) return

        setMpvOptions()
        setMpvMediaTitle()
        host?.onFileLoaded()
        setupChapters()

        viewModel.viewModelScope.launchIO {
            viewModel.checkFileLoaded()

            // aniSkip stuff
            if (viewModel.introSkipEnabled && playerPreferences.aniSkipEnabled().get() &&
                !(playerPreferences.disableAniSkipOnChapters().get() && viewModel.getChapterCount() > 0)
            ) {
                viewModel.aniSkipResponse(viewModel.duration)?.let {
                    viewModel.addTimestamps(it)
                }
            }
        }
    }

    private fun setMpvOptions() {
        val video = viewModel.currentVideo.value ?: return

        // Only check for `MPV_ARGS_TAG` on downloaded videos
        if (listOf("file", "content", "data").none { video.videoUrl.startsWith(it) }) {
            return
        }

        try {
            val metadata = mpv.getPropertyString("metadata")?.let {
                Json.decodeFromString<Map<String, String>>(it)
            } ?: return

            val opts = metadata[Video.MPV_ARGS_TAG]
                ?.split(";")
                ?.map { it.split("=", limit = 2) }
                ?: return

            opts.forEach { parts ->
                // AY -->
                if (parts.size == 2) {
                    val (option, value) = parts
                    // <-- AY
                    mpv.setPropertyString(option, value)
                }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Failed to read video metadata" }
        }
    }

    private fun setupChapters() {
        val timestamps = viewModel.currentVideo.value?.timestamps?.takeIf { it.isNotEmpty() }
            ?.map { timestamp ->
                if (timestamp.name.isEmpty() && timestamp.type != ChapterType.Other) {
                    timestamp.copy(
                        name = timestamp.type.getStringRes()?.let { app.stringResource(it) } ?: "",
                    )
                } else {
                    timestamp
                }
            }
            ?: return

        viewModel.addTimestamps(timestamps)
    }

    private fun setMpvMediaTitle() {
        val anime = viewModel.currentAnime.value ?: return
        val episode = viewModel.currentEpisode.value ?: return

        // Write to mpv table
        mpv.setPropertyString("user-data/current-anime/episode-title", episode.name)

        val epNumber = episode.episode_number.let { number ->
            if (ceil(number) == floor(number)) number.toInt() else number
        }.toString().padStart(2, '0')

        val title = app.stringResource(
            AYMR.strings.mpv_media_title,
            anime.title,
            epNumber,
            episode.name,
        )

        mpv.setPropertyString("force-media-title", title)
    }

    // ---- Audio and media session ----

    private fun setupAudio() {
        val audioManager = app.getSystemService(AudioManager::class.java)
        audioPreferences.audioChannels().get().let { mpv.setPropertyString(it.property, it.value) }

        val request = AudioFocusRequestCompat.Builder(AudioManagerCompat.AUDIOFOCUS_GAIN).also {
            it.setAudioAttributes(
                AudioAttributesCompat.Builder().setUsage(AudioAttributesCompat.USAGE_MEDIA)
                    .setContentType(AudioAttributesCompat.CONTENT_TYPE_MUSIC).build(),
            )
            // A function, not a property: init {} runs this before later properties are initialized
            it.setOnAudioFocusChangeListener(::onAudioFocusChange)
        }.build()
        if (AudioManagerCompat.requestAudioFocus(audioManager, request) != AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
            audioFocusRequest = request
        }

        ContextCompat.registerReceiver(
            app,
            noisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun onAudioFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            -> {
                val oldRestore = restoreAudioFocus
                val wasPlayerPaused = viewModel.paused ?: false
                viewModel.pause()
                restoreAudioFocus = {
                    oldRestore()
                    if (!wasPlayerPaused) viewModel.unpause()
                }
            }

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                mpv.command("multiply", "volume", "0.5")
                restoreAudioFocus = {
                    mpv.command("multiply", "volume", "2")
                }
            }

            AudioManager.AUDIOFOCUS_GAIN -> {
                restoreAudioFocus()
                restoreAudioFocus = {}
            }

            AudioManager.AUDIOFOCUS_REQUEST_FAILED -> {
                logcat(LogPriority.DEBUG) { "didn't get audio focus" }
            }
        }
    }

    private fun setupMediaSession() {
        val previousAction = gesturePreferences.mediaPreviousGesture().get()
        val playAction = gesturePreferences.mediaPlayPauseGesture().get()
        val nextAction = gesturePreferences.mediaNextGesture().get()

        mediaSession = MediaSession(app, "PlayerActivity").apply {
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() {
                        when (playAction) {
                            SingleActionGesture.PlayPause -> viewModel.unpause()
                            SingleActionGesture.Custom -> mpv.command("keypress", CustomKeyCodes.MediaPlay.keyCode)
                            else -> {}
                        }
                    }

                    override fun onPause() {
                        host?.onMediaButtonPause()
                        when (playAction) {
                            SingleActionGesture.PlayPause -> viewModel.pause()
                            SingleActionGesture.Custom -> mpv.command("keypress", CustomKeyCodes.MediaPlay.keyCode)
                            else -> {}
                        }
                    }

                    override fun onSkipToPrevious() {
                        when (previousAction) {
                            SingleActionGesture.None -> {}
                            SingleActionGesture.Seek -> viewModel.leftSeek()
                            SingleActionGesture.PlayPause -> viewModel.pauseUnpause()
                            SingleActionGesture.Custom -> mpv.command("keypress", CustomKeyCodes.MediaPrevious.keyCode)
                            SingleActionGesture.Switch -> viewModel.changeEpisode(true)
                        }
                    }

                    override fun onSkipToNext() {
                        when (nextAction) {
                            SingleActionGesture.None -> {}
                            SingleActionGesture.Seek -> viewModel.rightSeek()
                            SingleActionGesture.PlayPause -> viewModel.pauseUnpause()
                            SingleActionGesture.Custom -> mpv.command("keypress", CustomKeyCodes.MediaNext.keyCode)
                            SingleActionGesture.Switch -> viewModel.changeEpisode(false)
                        }
                    }

                    override fun onStop() {
                        closePlayer()
                    }

                    override fun onCustomAction(action: String, extras: android.os.Bundle?) {
                        if (action == CUSTOM_ACTION_CLOSE) {
                            viewModel.pause()
                            closePlayer()
                        }
                    }
                },
            )
            setPlaybackState(playbackState(paused = true))
            isActive = true
        }
    }

    private fun playbackState(paused: Boolean) = PlaybackState.Builder()
        .setActions(
            PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_STOP or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_SKIP_TO_NEXT,
        )
        // The system media card shows no notification actions, and Android 13+ does not let it be swiped away
        // while the session is active: this is how it closes the player
        .addCustomAction(
            CUSTOM_ACTION_CLOSE,
            app.stringResource(MR.strings.action_close),
            R.drawable.ic_close_24dp,
        )
        .setState(
            if (paused) PlaybackState.STATE_PAUSED else PlaybackState.STATE_PLAYING,
            // The system extrapolates from here while playing, so this only has to be right at each change
            mpv.getPropertyDouble("time-pos")?.let { (it * 1000).toLong() } ?: PlaybackState.PLAYBACK_POSITION_UNKNOWN,
            if (paused) 0f else (mpv.getPropertyDouble("speed")?.toFloat() ?: 1f),
        )
        .build()

    // ---- Background playback ----

    private fun backgroundPlaybackState() = PlayerBackgroundService.State(
        title = viewModel.animeTitle.value,
        subtitle = viewModel.mediaTitle.value,
        paused = mpv.getPropertyBoolean("pause") ?: false,
        session = mediaSession?.sessionToken,
    )

    /**
     * Starts background playback when it is on and something plays; returns whether it did. The
     * caller must still be in the foreground.
     */
    fun startBackgroundPlayback(context: Context): Boolean {
        if (released || !playerPreferences.playInBackground().get()) return false
        if (viewModel.paused != false || viewModel.currentVideo.value == null) return false
        return PlayerBackgroundService.start(context, backgroundPlaybackState())
    }

    private fun setupBackgroundPlayback() {
        PlayerBackgroundService.actions
            .onEach { action ->
                when (action) {
                    PlayerBackgroundService.Action.PlayPause -> viewModel.pauseUnpause()
                    PlayerBackgroundService.Action.Close -> {
                        viewModel.pause()
                        closePlayer()
                    }
                }
            }
            .launchIn(scope)
        combine(
            mpv.propFlow<Boolean>("pause"),
            viewModel.animeTitle,
            viewModel.mediaTitle,
        ) { _, _, _ -> backgroundPlaybackState() }
            .onEach {
                mediaSession?.setPlaybackState(playbackState(it.paused))
                PlayerBackgroundService.update(it)
            }
            .launchIn(scope)
        combine(viewModel.animeTitle, viewModel.mediaTitle) { _, _ -> updateMetadata() }
            .launchIn(scope)
    }

    /** What the lock screen and the media controls show for the episode (Animiru PR #206). */
    private fun updateMetadata() {
        val session = mediaSession ?: return
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, viewModel.mediaTitle.value)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, viewModel.animeTitle.value)
                .putLong(
                    MediaMetadata.METADATA_KEY_DURATION,
                    ((mpv.getPropertyDouble("duration") ?: 0.0) * 1000).toLong(),
                )
                .build(),
        )
    }

    /**
     * Ends playback: through the attached activity when there is one, so its window goes too, and
     * right away otherwise.
     */
    fun closePlayer() {
        val host = host
        if (host != null) {
            host.close()
        } else {
            release()
        }
    }

    // ---- Discord ----

    fun updateDiscordRPC(exitingPlayer: Boolean) {
        if (!connectionsPreferences.enableDiscordRPC().get()) return

        DiscordRPCService.discordScope.launchIO {
            try {
                if (!exitingPlayer) {
                    val timePos = viewModel.pos ?: return@launchIO
                    val duration = viewModel.duration ?: 1440

                    val currentPosition = timePos.toLong() * 1000
                    val startTimestamp = Calendar.getInstance().apply {
                        timeInMillis = System.currentTimeMillis() - currentPosition
                    }
                    val endTimestamp = Calendar.getInstance().apply {
                        timeInMillis = startTimestamp.timeInMillis
                        add(Calendar.SECOND, duration)
                    }

                    val anime = viewModel.currentAnime.value ?: return@launchIO
                    val episode = viewModel.currentEpisode.value ?: return@launchIO

                    DiscordRPCService.setPlayerActivity(
                        context = app,
                        PlayerData(
                            incognitoMode = viewModel.currentSource.value?.isNsfw() == true || viewModel.incognitoMode,
                            animeId = anime.id,
                            animeTitle = anime.ogTitle,
                            thumbnailUrl = anime.thumbnailUrl.takeIf { UrlUtils.isOnlineUrl(it) } ?: anime.ogThumbnailUrl,
                            episodeNumber = if (connectionsPreferences.useChapterTitles().get()) {
                                episode.name
                            } else {
                                episode.episode_number.toString()
                            },
                            startTimestamp = startTimestamp.timeInMillis,
                            endTimestamp = endTimestamp.timeInMillis,
                        ),
                    )
                } else {
                    DiscordRPCService.setScreen(app)
                }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR) { "Error updating Discord RPC: ${e.message}" }
            }
        }
    }

    // ---- Teardown ----

    /** Stops the playing file before the player closes, the way leaving the player always has. */
    fun stopPlayback() {
        if (released) return
        isExiting = true
        viewModel.deletePendingEpisodes()
        mpv.command("stop")
    }

    /**
     * Frees everything this holder owns, the native mpv instance included, and forgets it. Must only
     * run once no surface is attached to mpv any more.
     */
    fun release() {
        if (released) return
        released = true
        isExiting = true
        if (current === this) current = null
        host = null

        PlayerBackgroundService.stop(app)

        audioFocusRequest?.let {
            AudioManagerCompat.abandonAudioFocusRequest(app.getSystemService(AudioManager::class.java), it)
        }
        audioFocusRequest = null
        try {
            app.unregisterReceiver(noisyReceiver)
        } catch (_: IllegalArgumentException) {
        }
        mediaSession?.let {
            it.isActive = false
            it.release()
        }
        mediaSession = null

        mpv.removeLogObserver(observer)
        mpv.removeObserver(observer)
        scope.cancel()

        // Saves the progress and closes mpv
        viewModelStore.clear()
        mpvConfig.onPlayerDestroyed()

        updateDiscordRPC(exitingPlayer = true)
    }

    // Last in the class on purpose: Kotlin runs property initializers and init blocks in declaration order, and
    // setup below reads properties (listeners, receivers) that would still be null if declared after it. Do not
    // declare properties below this block.
    init {
        // Registers before mpv starts so MpvConfig stops wiping the config directory for as long as
        // this player lives
        mpvConfig.onPlayerCreated()
        writeMpvConfig()
        viewModel = ViewModelProvider(
            this,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    graph.playerViewModelFactory.create(savedState) as T
            },
        )[VIEW_MODEL_KEY, PlayerViewModel::class.java]
        val showBlackBars = if (subtitlePreferences.subtitleBlackBars().get()) "yes" else "no"
        mpv.setOptionString("sub-ass-force-margins", showBlackBars)
        mpv.setOptionString("sub-use-margins", showBlackBars)
        mpv.addLogObserver(observer)
        mpv.addObserver(observer)

        setupAudio()
        setupMediaSession()
        setupBackgroundPlayback()

        viewModel.eventFlow
            .onEach(::onEvent)
            .launchIn(scope)

        updateDiscordRPC(exitingPlayer = false)
    }

    companion object {
        private const val VIEW_MODEL_KEY = "PlayerMediaHolder.PlayerViewModel"
        private const val CUSTOM_ACTION_CLOSE = "close"

        /** Upper bound on how long player startup blocks on a pending mpv config copy. */
        private const val MPV_COPY_AWAIT_TIMEOUT_MS = 5_000L

        /** mpv option names start alphanumeric and hold nothing but these; anything else is not one. */
        private val MPV_OPTION_NAME_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9_-]*$")

        /** A value made up of only these needs none of mpv's escaping mechanisms. */
        private val MPV_PLAIN_OPTION_VALUE_REGEX = Regex("^[a-zA-Z0-9_.:/+-]*$")

        /** The playback that is alive, if any. Main thread only. */
        var current: PlayerMediaHolder? = null
            private set

        /** The playing holder, or a new one restoring [restoredState] from [saveState] when there is none. */
        fun getOrCreate(context: Context, restoredState: Bundle? = null): PlayerMediaHolder {
            return current
                ?: PlayerMediaHolder(context.applicationContext as Application, restoredState).also { current = it }
        }

        /**
         * Formats [options] for the `options` argument of `loadfile`.
         *
         * mpv parses that argument as its own `key=value` list and never hands it to a shell, so the
         * FFmpeg sanitizers must not be reused here: they reject values mpv accepts (`$`, `(`, `\`, or
         * anything starting with `-`) and they *throw*, which would tear down the event collector that
         * calls [setVideo] -- or crash the app outright from [torrentLinkHandler]'s coroutine.
         *
         * Any value the list syntax itself would otherwise eat -- one holding a `,`, a quote, or
         * whitespace -- is emitted with mpv's `%<bytes>%<value>` escaping. Quoting cannot do the job:
         * mpv's quoted form ends at the first `"` and has no escape for a literal one, so a value
         * containing a quote used to produce an unparsable list and lose every option in it. Option
         * names are validated rather than escaped, since a name mpv could not accept is a mistake in
         * the extension either way.
         */
        internal fun formatMpvOptions(options: List<Pair<String, String>>): String {
            val (valid, invalid) = options.partition { (option, _) -> MPV_OPTION_NAME_REGEX.matches(option) }

            invalid.forEach { (option, _) ->
                logcat(LogPriority.WARN) { "Ignoring mpv option with unusable name: $option" }
            }

            return valid.joinToString(",") { (option, value) ->
                if (MPV_PLAIN_OPTION_VALUE_REGEX.matches(value)) {
                    "$option=$value"
                } else {
                    "$option=%${value.toByteArray().size}%$value"
                }
            }
        }
    }
}
// ANK <--
