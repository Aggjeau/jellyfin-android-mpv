package org.jellyfin.mobile.player.mpv

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.GestureDetector
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import coil3.ImageLoader
import coil3.load
import kotlinx.coroutines.launch
import org.jellyfin.mobile.R
import org.jellyfin.mobile.databinding.FragmentMpvPlayerBinding
import org.jellyfin.mobile.player.PlayerException
import org.jellyfin.mobile.player.interaction.PlayOptions
import org.jellyfin.mobile.player.interaction.PlayerWebPreferences
import org.jellyfin.mobile.player.ui.PlayerFullscreenHelper
import org.jellyfin.mobile.utils.BackPressInterceptor
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.mobile.utils.extensions.getParcelableCompat
import org.jellyfin.mobile.utils.extensions.keepScreenOn
import org.jellyfin.mobile.utils.toast
import org.jellyfin.sdk.model.api.MediaSegmentDto
import org.jellyfin.sdk.model.api.MediaSegmentType
import org.koin.android.ext.android.inject
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Integrated video player based on libmpv ("C+" design: thumbs-first controls for tablets).
 */
@Suppress("TooManyFunctions", "LargeClass")
class MpvPlayerFragment : Fragment(), BackPressInterceptor {
    private val viewModel: MpvPlayerViewModel by viewModels()
    private val imageLoader: ImageLoader by inject()
    private var _binding: FragmentMpvPlayerBinding? = null
    private val binding get() = _binding!!
    private lateinit var fullscreenHelper: PlayerFullscreenHelper
    private val handler = Handler(Looper.getMainLooper())
    private val hideControls = Runnable { setControlsVisible(false) }
    private val hideOsd = Runnable { _binding?.mpvOsd?.let { fadeOut(it) } }
    private val hideUnlock = Runnable { _binding?.mpvUnlock?.let { fadeOut(it) } }
    private val hideEdgeIndicators = Runnable {
        val binding = _binding ?: return@Runnable
        fadeOut(binding.mpvBrightnessIndicator)
        fadeOut(binding.mpvVolumeIndicator)
    }
    private val hideSeekFeedback = Runnable {
        val binding = _binding ?: return@Runnable
        fadeOut(binding.mpvSeekFeedbackLeft, View.INVISIBLE)
        fadeOut(binding.mpvSeekFeedbackRight, View.INVISIBLE)
        seekFeedbackSide = 0
        seekFeedbackAccumMs = 0
    }

    private enum class SkipState { NONE, FILLING, DISMISSED }

    private var skipState = SkipState.NONE
    private var skipSegmentId: UUID? = null
    private var skipFillAnimator: ObjectAnimator? = null

    private var controlsVisible = true
    private var locked = false
    private var panelOpen = false
    private var episodesOpen = false
    private var resumeAfterEpisodes = false
    private var userSeeking = false
    private var showRemaining = true
    private var seekFeedbackSide = 0
    private var seekFeedbackAccumMs = 0L
    private var videoScale = MpvController.VideoScale.FIT
    private var previousOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

    // Vertical swipe gestures (brightness on the left half, volume on the right half)
    private var swipeMode = SWIPE_NONE
    private var swipeDownX = 0f
    private var swipeDownY = 0f
    private var swipeStartValue = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        fullscreenHelper = PlayerFullscreenHelper(requireActivity().window)

        if (!viewModel.setupController()) {
            requireContext().toast(R.string.mpv_init_failed)
            parentFragmentManager.popBackStack()
            return
        }

        if (savedInstanceState == null) {
            lifecycleScope.launch {
                val context = requireContext()
                val playOptions = requireArguments().getParcelableCompat<PlayOptions>(Constants.EXTRA_MEDIA_PLAY_OPTIONS)
                val preferences = requireArguments().getParcelableCompat<PlayerWebPreferences>(Constants.EXTRA_WEB_PREFERENCES)
                if (playOptions == null) {
                    context.toast(R.string.player_error_invalid_play_options)
                    parentFragmentManager.popBackStack()
                    return@launch
                }
                val error = viewModel.start(playOptions, preferences)
                if (error != null) {
                    context.toast(error.messageRes())
                    parentFragmentManager.popBackStack()
                }
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentMpvPlayerBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val controller = viewModel.controller ?: return

        binding.mpvSurface.holder.addCallback(controller)

        // Landscape + fullscreen while playing
        previousOrientation = requireActivity().requestedOrientation
        requireActivity().requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        fullscreenHelper.enableFullscreen()

        // Bands stay full-bleed, interactive content is kept out of system bars and cutouts
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
            val cutout = insets.displayCutout
            val left = max(bars.left, cutout?.safeInsetLeft ?: 0)
            val top = max(bars.top, cutout?.safeInsetTop ?: 0)
            val right = max(bars.right, cutout?.safeInsetRight ?: 0)
            val bottom = max(bars.bottom, cutout?.safeInsetBottom ?: 0)
            for (v in listOf(binding.mpvControlsContent, binding.mpvFloating)) {
                v.updatePadding(left = left, top = top, right = right, bottom = bottom)
            }
            binding.mpvEpisodesSheet.updatePadding(top = top, right = right, bottom = bottom)
            insets
        }

        setupControls()
        setupGestures()
        observeViewModel()
        updateSeekLabels()
        scheduleHideControls()
    }

    private fun setupControls() = with(binding) {
        mpvBack.setOnClickListener { viewModel.close() }
        mpvPlayPause.setOnClickListener {
            viewModel.togglePause()
            scheduleHideControls()
        }
        mpvRewind.setOnClickListener {
            viewModel.rewind()
            scheduleHideControls()
        }
        mpvForward.setOnClickListener {
            viewModel.fastForward()
            scheduleHideControls()
        }
        mpvNextEpisode.setOnClickListener { viewModel.playNextEpisode() }
        mpvEpisodes.setOnClickListener { openEpisodesPanel() }
        mpvTracks.setOnClickListener { showAudioSubtitlesPanel() }
        mpvSettings.setOnClickListener { showSettingsPanel() }
        mpvLock.setOnClickListener { setLocked(true) }
        mpvUnlock.setOnClickListener { setLocked(false) }
        mpvSkipFill.pivotX = 0f
        mpvSkipSegment.setOnClickListener { viewModel.skipCurrentSegment() }
        mpvDuration.setOnClickListener {
            showRemaining = !showRemaining
            updateTimes(viewModel.position.value ?: 0.0)
            scheduleHideControls()
        }
        mpvPanelScrim.setOnClickListener { closePanel() }
        mpvPanelClose.setOnClickListener { closePanel() }
        mpvEpisodesScrim.setOnClickListener { closeEpisodesPanel() }
        mpvEpisodesClose.setOnClickListener { closeEpisodesPanel() }
        mpvSeasonChip.setOnClickListener { showSeasonMenu() }

        mpvSeekbar.listener = object : MpvSeekBar.Listener {
            override fun onStartTracking() {
                userSeeking = true
                handler.removeCallbacks(hideControls)
            }

            override fun onProgressChanged(seconds: Double) = updateTimes(seconds)

            override fun onStopTracking(seconds: Double) {
                userSeeking = false
                viewModel.seekTo(seconds)
                scheduleHideControls()
            }
        }
    }

    private fun setupGestures() {
        val context = requireContext()
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        val detector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (locked) {
                        flashUnlockButton()
                    } else {
                        setControlsVisible(!controlsVisible)
                    }
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (locked) {
                        flashUnlockButton()
                        return true
                    }
                    val width = binding.root.width
                    when {
                        e.x < width / 3f -> {
                            viewModel.rewind()
                            showSeekFeedback(-1, viewModel.skipBackMs)
                        }
                        e.x > width * 2f / 3f -> {
                            viewModel.fastForward()
                            showSeekFeedback(1, viewModel.skipForwardMs)
                        }
                        else -> viewModel.togglePause()
                    }
                    return true
                }
            },
        )
        val listener = View.OnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    swipeMode = SWIPE_NONE
                    swipeDownX = event.x
                    swipeDownY = event.y
                }
                MotionEvent.ACTION_MOVE -> if (swipeMode == SWIPE_NONE && !locked && event.pointerCount == 1) {
                    val dx = event.x - swipeDownX
                    val dy = event.y - swipeDownY
                    val edge = dp(SWIPE_EDGE_EXCLUSION_DP)
                    val startsInSystemZone = swipeDownY < edge || swipeDownY > v.height - edge
                    if (!startsInSystemZone && abs(dy) > touchSlop * 2 && abs(dy) > abs(dx) * 1.5f) {
                        // Abort tap / double tap detection for this gesture
                        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                        detector.onTouchEvent(cancel)
                        cancel.recycle()
                        beginSwipe(if (swipeDownX < v.width / 2f) SWIPE_BRIGHTNESS else SWIPE_VOLUME, event.y)
                    }
                }
            }
            if (swipeMode != SWIPE_NONE) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_MOVE -> updateSwipe(event.y, v.height)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        swipeMode = SWIPE_NONE
                        handler.removeCallbacks(hideEdgeIndicators)
                        handler.postDelayed(hideEdgeIndicators, EDGE_INDICATOR_TIMEOUT_MS)
                    }
                }
            } else {
                detector.onTouchEvent(event)
            }
            if (event.actionMasked == MotionEvent.ACTION_UP) v.performClick()
            true
        }
        binding.mpvSurface.setOnTouchListener(listener)
        // Touches on the overlay (outside of buttons) are handled the same way
        binding.mpvControls.setOnTouchListener(listener)
    }

    // Brightness / volume gestures
    private fun beginSwipe(mode: Int, y: Float) {
        swipeMode = mode
        swipeDownY = y
        handler.removeCallbacks(hideEdgeIndicators)
        if (mode == SWIPE_BRIGHTNESS) {
            swipeStartValue = currentBrightness()
            updateEdgeIndicator(binding.mpvBrightnessIndicator, binding.mpvBrightnessFill, swipeStartValue)
        } else {
            val audio = audioManager() ?: return
            val maxVolume = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            swipeStartValue = audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVolume
            updateEdgeIndicator(binding.mpvVolumeIndicator, binding.mpvVolumeFill, swipeStartValue)
        }
    }

    private fun updateSwipe(y: Float, height: Int) {
        val delta = (swipeDownY - y) / (height * SWIPE_FULL_RANGE_RATIO)
        val value = (swipeStartValue + delta).coerceIn(0f, 1f)
        if (swipeMode == SWIPE_BRIGHTNESS) {
            val window = requireActivity().window
            val attributes = window.attributes
            attributes.screenBrightness = value.coerceAtLeast(MIN_BRIGHTNESS)
            window.attributes = attributes
            updateEdgeIndicator(binding.mpvBrightnessIndicator, binding.mpvBrightnessFill, value)
        } else {
            val audio = audioManager() ?: return
            val maxVolume = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val index = (value * maxVolume).roundToInt()
            if (index != audio.getStreamVolume(AudioManager.STREAM_MUSIC)) {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0)
            }
            updateEdgeIndicator(binding.mpvVolumeIndicator, binding.mpvVolumeFill, index.toFloat() / maxVolume)
        }
    }

    private fun updateEdgeIndicator(indicator: View, fill: View, value: Float) {
        val trackHeight = (fill.parent as View).layoutParams.height
        fill.updateLayoutParams { height = (trackHeight * value.coerceIn(0f, 1f)).toInt() }
        if (indicator.visibility != View.VISIBLE || indicator.alpha < 1f) fadeIn(indicator, FAST_ANIM_MS)
    }

    private fun currentBrightness(): Float {
        val windowBrightness = requireActivity().window.attributes.screenBrightness
        if (windowBrightness >= 0f) return windowBrightness
        val system = Settings.System.getInt(requireContext().contentResolver, Settings.System.SCREEN_BRIGHTNESS, DEFAULT_SYSTEM_BRIGHTNESS)
        return (system / MAX_SYSTEM_BRIGHTNESS).coerceIn(0f, 1f)
    }

    private fun audioManager(): AudioManager? = requireContext().getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private fun observeViewModel() {
        viewModel.title.observe(viewLifecycleOwner) { setTitle(it.orEmpty()) }
        viewModel.position.observe(viewLifecycleOwner) { position ->
            if (userSeeking) return@observe
            updateTimes(position)
            binding.mpvSeekbar.positionSeconds = position
        }
        viewModel.duration.observe(viewLifecycleOwner) { duration ->
            binding.mpvSeekbar.durationSeconds = duration
            updateTimes(viewModel.position.value ?: 0.0)
            updateSeekLabels()
        }
        viewModel.paused.observe(viewLifecycleOwner) { paused ->
            binding.mpvPlayPause.setImageResource(if (paused) R.drawable.ic_mpv_play else R.drawable.ic_mpv_pause)
            binding.root.keepScreenOn = !paused
            if (paused && !locked) setControlsVisible(true) else scheduleHideControls()
        }
        viewModel.buffering.observe(viewLifecycleOwner) { binding.mpvLoading.isVisible = it }
        viewModel.tracks.observe(viewLifecycleOwner) { updateTracksLabel(it.orEmpty()) }
        viewModel.segmentMarkers.observe(viewLifecycleOwner) { binding.mpvSeekbar.markers = it.orEmpty() }
        viewModel.episodeList.observe(viewLifecycleOwner) { list ->
            binding.mpvEpisodes.isVisible = list != null && (list.episodes.isNotEmpty() || list.seasons.isNotEmpty())
            if (episodesOpen) renderEpisodes(list)
        }
        viewModel.nextEpisode.observe(viewLifecycleOwner) { next ->
            binding.mpvNextEpisode.isVisible = next != null
            if (next != null) {
                // Icon only: the episode number goes to the accessibility label
                binding.mpvNextEpisode.contentDescription = getString(R.string.mpv_next_episode) + " · " + next.title
            }
        }
        viewModel.skippableSegment.observe(viewLifecycleOwner) { segment -> updateSkipButton(segment) }
        viewModel.error.observe(viewLifecycleOwner) { error ->
            if (error != null) requireContext().toast(R.string.mpv_playback_error)
        }
        viewModel.closed.observe(viewLifecycleOwner) { closed ->
            if (closed && isAdded) parentFragmentManager.popBackStack()
        }
    }

    // Title: "Series - S1:E5 - Episode (2024)" → "Series" / "S1:E5 · Episode"
    private fun setTitle(fullTitle: String) {
        val parts = fullTitle.split(" - ")
        val episodeIndex = parts.indexOfFirst { EPISODE_REGEX.matches(it) }
        if (episodeIndex > 0) {
            val series = parts.subList(0, episodeIndex).joinToString(" - ")
            val episode = parts.subList(episodeIndex + 1, parts.size).joinToString(" - ").replace(YEAR_SUFFIX_REGEX, "")
            binding.mpvTitle.text = series
            binding.mpvSubtitle.text = if (episode.isEmpty()) parts[episodeIndex] else "${parts[episodeIndex]} · $episode"
            binding.mpvSubtitle.isVisible = true
        } else {
            binding.mpvTitle.text = fullTitle
            binding.mpvSubtitle.isVisible = false
        }
    }

    private fun updateTimes(position: Double) {
        val binding = _binding ?: return
        val duration = viewModel.duration.value ?: 0.0
        binding.mpvPosition.text = formatTime(position)
        binding.mpvDuration.text = when {
            duration <= 0 -> "--:--"
            showRemaining -> "-" + formatTime(max(0.0, duration - position))
            else -> formatTime(duration)
        }
    }

    private fun updateSeekLabels() {
        binding.mpvRewindLabel.text = (viewModel.skipBackMs / MS_PER_SECOND).toString()
        binding.mpvForwardLabel.text = (viewModel.skipForwardMs / MS_PER_SECOND).toString()
    }

    // Tracks pill: fixed label, the panel shows the current selection
    @Suppress("UNUSED_PARAMETER")
    private fun updateTracksLabel(tracks: List<MpvTrack>) {
        binding.mpvTracksLabel.text = getString(R.string.mpv_tracks_label)
    }

    /**
     * Skip button state machine (per segment):
     * NONE (no segment, hidden) -> FILLING (visible, 7 s fill running, independent of the controls)
     * -> DISMISSED (fill done or locked: hidden, reappears fully filled together with the controls).
     * A null segment resets to NONE; a different segment id restarts the cycle.
     */
    private fun updateSkipButton(segment: MediaSegmentDto?) {
        val binding = _binding ?: return
        if (segment == null) {
            resetSkipButton()
            return
        }
        if (segment.id == skipSegmentId) return
        cancelSkipAnimations()
        skipSegmentId = segment.id
        binding.mpvSkipLabel.setText(
            when (segment.type) {
                MediaSegmentType.INTRO -> R.string.mpv_skip_intro
                MediaSegmentType.OUTRO -> R.string.mpv_skip_credits
                MediaSegmentType.RECAP -> R.string.mpv_skip_recap
                MediaSegmentType.PREVIEW -> R.string.mpv_skip_preview
                MediaSegmentType.COMMERCIAL -> R.string.mpv_skip_commercial
                else -> R.string.mpv_skip_generic
            },
        )
        if (locked) {
            skipState = SkipState.DISMISSED
            binding.mpvSkipFill.scaleX = 1f
            return
        }
        startSkipFill()
    }

    private fun startSkipFill() {
        val binding = _binding ?: return
        val button = binding.mpvSkipSegment
        skipState = SkipState.FILLING
        binding.mpvSkipFill.scaleX = 0f
        button.animate().cancel()
        button.alpha = 0f
        button.translationY = 0f
        button.visibility = View.VISIBLE
        button.animate().alpha(1f).translationY(0f).setDuration(SKIP_APPEAR_MS)
            .setInterpolator(DecelerateInterpolator()).start()
        skipFillAnimator = ObjectAnimator.ofFloat(binding.mpvSkipFill, View.SCALE_X, 0f, 1f).apply {
            duration = SKIP_FILL_MS
            startDelay = SKIP_APPEAR_MS
            interpolator = LinearInterpolator()
            addListener(
                object : AnimatorListenerAdapter() {
                    private var cancelled = false

                    override fun onAnimationCancel(animation: Animator) {
                        cancelled = true
                    }

                    override fun onAnimationEnd(animation: Animator) {
                        if (!cancelled) dismissSkipButton()
                    }
                },
            )
            start()
        }
    }

    // End of the fill: slide down + fade out, the button stays available through the controls
    private fun dismissSkipButton() {
        val binding = _binding ?: return
        skipFillAnimator = null
        skipState = SkipState.DISMISSED
        binding.mpvSkipFill.scaleX = 1f
        val button = binding.mpvSkipSegment
        button.animate().cancel()
        button.animate().alpha(0f).translationY(0f).setDuration(SKIP_DISMISS_MS)
            .setInterpolator(AccelerateInterpolator())
            .withEndAction { button.visibility = View.GONE }
            .start()
    }

    private fun resetSkipButton() {
        val binding = _binding ?: return
        cancelSkipAnimations()
        skipSegmentId = null
        skipState = SkipState.NONE
        fadeOut(binding.mpvSkipSegment)
    }

    private fun cancelSkipAnimations() {
        skipFillAnimator?.cancel()
        skipFillAnimator = null
        _binding?.mpvSkipSegment?.animate()?.cancel()
    }

    // After dismissal the button follows the controls (fully filled, no new fill)
    private fun syncSkipWithControls() {
        val binding = _binding ?: return
        if (skipState != SkipState.DISMISSED) return
        val button = binding.mpvSkipSegment
        if (controlsVisible && !locked) {
            binding.mpvSkipFill.scaleX = 1f
            button.animate().cancel()
            if (button.visibility != View.VISIBLE) {
                button.alpha = 0f
                button.visibility = View.VISIBLE
            }
            button.animate().alpha(1f).translationY(0f).setDuration(ANIM_MS).start()
        } else {
            fadeOut(button)
        }
    }

    // Episodes side sheet
    private fun openEpisodesPanel() {
        val binding = _binding ?: return
        if (episodesOpen) return
        closePanel()
        episodesOpen = true
        resumeAfterEpisodes = viewModel.paused.value == false
        if (resumeAfterEpisodes) viewModel.controller?.setPaused(true)
        handler.removeCallbacks(hideControls)

        val sheet = binding.mpvEpisodesSheet
        val width = max((binding.root.width * EPISODES_WIDTH_RATIO).toInt(), dp(EPISODES_MIN_WIDTH_DP)) + sheet.paddingRight
        sheet.updateLayoutParams { this.width = width }
        renderEpisodes(viewModel.episodeList.value)

        fadeIn(binding.mpvEpisodesScrim)
        sheet.animate().cancel()
        sheet.translationX = width.toFloat()
        sheet.animate().translationX(0f).setDuration(SHEET_ANIM_MS).setInterpolator(DecelerateInterpolator()).start()
    }

    private fun closeEpisodesPanel(resume: Boolean = true) {
        val binding = _binding ?: return
        if (!episodesOpen) return
        episodesOpen = false
        val sheet = binding.mpvEpisodesSheet
        sheet.animate().cancel()
        sheet.animate().translationX(sheet.width.toFloat()).setDuration(FADE_OUT_MS).setInterpolator(AccelerateInterpolator()).start()
        fadeOut(binding.mpvEpisodesScrim)
        if (resume && resumeAfterEpisodes) viewModel.controller?.setPaused(false)
        resumeAfterEpisodes = false
        scheduleHideControls()
    }

    private fun renderEpisodes(list: EpisodeList?) {
        val binding = _binding ?: return
        val seasons = list?.seasons.orEmpty()
        binding.mpvSeasonChip.visibility = if (seasons.isNotEmpty()) View.VISIBLE else View.INVISIBLE
        binding.mpvSeasonChip.text = seasons.firstOrNull { it.id == list?.selectedSeasonId }?.name
            ?: getString(R.string.mpv_season)

        val container = binding.mpvEpisodesList
        container.removeAllViews()
        val episodes = list?.episodes.orEmpty()
        binding.mpvEpisodesEmpty.isVisible = episodes.isEmpty()
        var currentRow: View? = null
        for (episode in episodes) {
            val row = createEpisodeRow(episode)
            if (episode.isCurrent) currentRow = row
            container.addView(
                row,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(EPISODE_ROW_GAP_DP)
                },
            )
        }
        val scroll = binding.mpvEpisodesScroll
        scroll.post {
            val row = currentRow
            if (row != null) {
                scroll.scrollTo(0, max(0, row.top - (scroll.height - row.height) / 2))
            } else {
                scroll.scrollTo(0, 0)
            }
        }
    }

    private fun createEpisodeRow(episode: EpisodeInfo): View {
        val context = requireContext()
        val accent = ContextCompat.getColor(context, R.color.jellyfin_accent)
        val thumbWidth = dp(EPISODE_THUMB_WIDTH_DP)
        val thumbHeight = dp(EPISODE_THUMB_HEIGHT_DP)

        val thumb = FrameLayout(context).apply {
            setBackgroundResource(R.drawable.mpv_episode_thumb_bg)
            clipToOutline = true
            addView(
                ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    if (episode.imageUrl != null) load(episode.imageUrl, imageLoader)
                },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            val played = episode.playedPercentage ?: if (episode.isPlayed) FULL_PERCENT else null
            if (played != null && played > 0) {
                addView(
                    View(context).apply { setBackgroundColor(EPISODE_PROGRESS_TRACK_COLOR) },
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(EPISODE_PROGRESS_DP), Gravity.BOTTOM),
                )
                addView(
                    View(context).apply { setBackgroundColor(accent) },
                    FrameLayout.LayoutParams(
                        (thumbWidth * (played / FULL_PERCENT).coerceIn(0.0, 1.0)).toInt(),
                        dp(EPISODE_PROGRESS_DP),
                        Gravity.BOTTOM or Gravity.START,
                    ),
                )
            }
        }

        val subLine = when {
            episode.isCurrent -> getString(R.string.mpv_episode_current, formatTime(viewModel.position.value ?: 0.0))
            else -> listOfNotNull(
                episode.runtimeSeconds?.takeIf { it > 0 }?.let {
                    getString(R.string.mpv_episode_runtime, max(1, (it / SECONDS_PER_MINUTE).roundToInt()))
                },
                if (episode.isPlayed) getString(R.string.mpv_episode_watched) else null,
            ).joinToString(" · ")
        }

        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                TextView(context).apply {
                    text = episode.title
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, EPISODE_TITLE_SP)
                    setTextColor(if (episode.isCurrent || !episode.isPlayed) 0xFFFFFFFF.toInt() else 0xB3FFFFFF.toInt())
                    typeface = if (episode.isCurrent) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
            )
            if (subLine.isNotEmpty()) {
                addView(
                    TextView(context).apply {
                        text = subLine
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, EPISODE_DETAIL_SP)
                        setTextColor(if (episode.isCurrent) accent else 0x8CFFFFFF.toInt())
                        maxLines = 1
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = dp(2)
                    },
                )
            }
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(12), dp(8))
            setBackgroundResource(if (episode.isCurrent) R.drawable.mpv_episode_current_bg else R.drawable.mpv_bar_button_bg)
            isClickable = true
            isFocusable = true
            contentDescription = episode.title
            setOnClickListener { onEpisodeSelected(episode) }
            addView(thumb, LinearLayout.LayoutParams(thumbWidth, thumbHeight))
            addView(
                texts,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(14) },
            )
        }
    }

    private fun onEpisodeSelected(episode: EpisodeInfo) {
        if (episode.isCurrent) {
            closeEpisodesPanel()
            return
        }
        // Loading the new episode unpauses mpv by itself
        closeEpisodesPanel(resume = false)
        viewModel.playEpisode(episode.id)
    }

    private fun showSeasonMenu() {
        val list = viewModel.episodeList.value ?: return
        if (list.seasons.isEmpty()) return
        val themed = ContextThemeWrapper(requireContext(), androidx.appcompat.R.style.ThemeOverlay_AppCompat_Dark)
        val popup = PopupMenu(themed, binding.mpvSeasonChip)
        list.seasons.forEachIndexed { index, season ->
            popup.menu.add(0, index, index, season.name).apply {
                isCheckable = true
                isChecked = season.id == list.selectedSeasonId
            }
        }
        popup.menu.setGroupCheckable(0, true, true)
        popup.setOnMenuItemClickListener { item ->
            val season = list.seasons.getOrNull(item.itemId)
            if (season != null && season.id != list.selectedSeasonId) viewModel.loadEpisodes(season.id)
            true
        }
        popup.show()
    }

    // Panels (audio & subtitles, settings, speed, decoder, zoom)
    private class PanelOption(val label: String, val detail: String?, val selected: Boolean, val onClick: () -> Unit)

    private class PanelColumn(val header: String?, val options: List<PanelOption>)

    private fun showAudioSubtitlesPanel() {
        val tracks = viewModel.tracks.value.orEmpty()
        val audio = tracks.filter { it.type == "audio" }
        val subs = tracks.filter { it.type == "sub" }
        val columns = buildList {
            if (audio.isNotEmpty()) {
                add(
                    PanelColumn(
                        getString(R.string.mpv_audio),
                        audio.map { track ->
                            PanelOption(track.primaryLabel(), track.detailLabel(), track.isSelected) {
                                viewModel.selectAudioTrack(track)
                            }
                        },
                    ),
                )
            }
            val subOptions = listOf(
                PanelOption(getString(R.string.mpv_track_none), null, subs.none { it.isSelected }) {
                    viewModel.selectSubtitleTrack(null)
                },
            ) + subs.map { track ->
                PanelOption(track.primaryLabel(), track.detailLabel(), track.isSelected) {
                    viewModel.selectSubtitleTrack(track)
                }
            }
            add(PanelColumn(getString(R.string.mpv_subtitles), subOptions))
        }
        openPanel(getString(R.string.mpv_audio_subtitles), columns)
    }

    private fun showSettingsPanel() {
        val hwdec = viewModel.hwdec.value.orEmpty()
        val hardware = hwdec.isNotEmpty() && hwdec != "no"
        val options = listOf(
            PanelOption(getString(R.string.mpv_speed), formatSpeed(viewModel.speed), false) { showSpeedPanel() },
            PanelOption(getString(R.string.mpv_decoder), if (hardware) "HW · $hwdec" else "SW", false) { showDecoderPanel() },
            PanelOption(getString(R.string.mpv_aspect), getString(videoScale.labelRes()), false) { showScalePanel() },
        )
        openPanel(getString(R.string.mpv_settings), listOf(PanelColumn(null, options)))
    }

    private fun showSpeedPanel() {
        val options = SPEEDS.map { speed ->
            PanelOption(formatSpeed(speed), null, abs(speed - viewModel.speed) < SPEED_EPSILON) {
                viewModel.setSpeed(speed)
            }
        }
        openPanel(getString(R.string.mpv_speed), listOf(PanelColumn(null, options)))
    }

    private fun showDecoderPanel() {
        val modes = listOf(
            MpvController.HWDEC_DEFAULT to R.string.mpv_decoder_hw,
            MpvController.HWDEC_COPY to R.string.mpv_decoder_hw_copy,
            MpvController.HWDEC_SOFTWARE to R.string.mpv_decoder_sw,
        )
        val current = viewModel.controller?.hwdecMode
        val active = viewModel.hwdec.value.orEmpty().ifEmpty { "no" }
        val options = modes.map { (mode, label) ->
            PanelOption(getString(label), null, mode == current) { viewModel.setHwdec(mode) }
        }
        openPanel(
            getString(R.string.mpv_decoder),
            listOf(PanelColumn(getString(R.string.mpv_decoder_active, active), options)),
        )
    }

    private fun showScalePanel() {
        val options = MpvController.VideoScale.entries.map { scale ->
            PanelOption(getString(scale.labelRes()), null, scale == videoScale) {
                videoScale = scale
                viewModel.controller?.setVideoScale(scale)
                showOsd(getString(scale.labelRes()))
            }
        }
        openPanel(getString(R.string.mpv_aspect), listOf(PanelColumn(null, options)))
    }

    private fun openPanel(title: String, columns: List<PanelColumn>) {
        val binding = _binding ?: return
        val context = requireContext()
        binding.mpvPanelTitle.text = title
        val container = binding.mpvPanelColumns
        container.removeAllViews()
        val multiColumn = columns.size > 1
        val maxListHeight = (binding.root.height * PANEL_MAX_HEIGHT_RATIO).toInt()

        for (column in columns) {
            val columnView = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = if (multiColumn) {
                    LinearLayout.LayoutParams(dp(PANEL_COLUMN_WIDTH_DP), ViewGroup.LayoutParams.WRAP_CONTENT)
                } else {
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                }
            }
            if (column.header != null) {
                columnView.addView(TextView(context, null, 0, R.style.MpvPanelHeader).apply { text = column.header })
            }
            val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            var selectedRow: View? = null
            for (option in column.options) {
                val row = createPanelRow(option)
                if (option.selected) selectedRow = row
                list.addView(row)
            }
            val scroll = object : ScrollView(context) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    super.onMeasure(
                        widthMeasureSpec,
                        View.MeasureSpec.makeMeasureSpec(maxListHeight, View.MeasureSpec.AT_MOST),
                    )
                }
            }.apply {
                isVerticalScrollBarEnabled = true
                addView(list)
            }
            columnView.addView(scroll)
            selectedRow?.let { row -> scroll.post { scroll.scrollTo(0, max(0, row.top - row.height)) } }
            container.addView(columnView)
        }

        handler.removeCallbacks(hideControls)
        panelOpen = true
        fadeIn(binding.mpvPanelScrim)
        binding.mpvPanel.scaleX = PANEL_START_SCALE
        binding.mpvPanel.scaleY = PANEL_START_SCALE
        binding.mpvPanel.animate().scaleX(1f).scaleY(1f).setDuration(ANIM_MS).start()
    }

    private fun createPanelRow(option: PanelOption): View {
        val context = requireContext()
        val accent = ContextCompat.getColor(context, R.color.jellyfin_accent)
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(PANEL_ROW_HEIGHT_DP)
            setPadding(dp(12), dp(6), dp(20), dp(6))
            setBackgroundResource(R.drawable.mpv_bar_button_bg)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                // Close first: the option may open another panel (settings → speed / decoder / zoom)
                closePanel()
                option.onClick()
            }
            addView(
                ImageView(context).apply {
                    setImageResource(R.drawable.ic_mpv_check)
                    imageTintList = ColorStateList.valueOf(accent)
                    visibility = if (option.selected) View.VISIBLE else View.INVISIBLE
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                },
                LinearLayout.LayoutParams(dp(22), dp(22)),
            )
            val texts = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                addView(
                    TextView(context).apply {
                        text = option.label
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, PANEL_TEXT_SP)
                        setTextColor(if (option.selected) 0xFFFFFFFF.toInt() else 0xB3FFFFFF.toInt())
                        typeface = if (option.selected) Typeface.create("sans-serif-medium", Typeface.NORMAL) else Typeface.DEFAULT
                        maxLines = 2
                    },
                )
                if (!option.detail.isNullOrEmpty()) {
                    addView(
                        TextView(context).apply {
                            text = option.detail
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, PANEL_DETAIL_SP)
                            setTextColor(0x80FFFFFF.toInt())
                            maxLines = 1
                        },
                    )
                }
            }
            addView(
                texts,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(16) },
            )
        }
    }

    private fun closePanel() {
        val binding = _binding ?: return
        if (!panelOpen) return
        panelOpen = false
        fadeOut(binding.mpvPanelScrim)
        scheduleHideControls()
    }

    // Lock
    private fun setLocked(lock: Boolean) {
        val binding = _binding ?: return
        locked = lock
        if (lock) {
            setControlsVisible(false)
            // Lock ends the fill: the button comes back with the controls after unlocking
            if (skipState == SkipState.FILLING) {
                cancelSkipAnimations()
                binding.mpvSkipFill.scaleX = 1f
                skipState = SkipState.DISMISSED
            }
            fadeOut(binding.mpvSkipSegment)
            showOsd(getString(R.string.mpv_controls_locked))
            flashUnlockButton()
        } else {
            handler.removeCallbacks(hideUnlock)
            fadeOut(binding.mpvUnlock)
            setControlsVisible(true)
        }
    }

    private fun flashUnlockButton() {
        val binding = _binding ?: return
        fadeIn(binding.mpvUnlock)
        handler.removeCallbacks(hideUnlock)
        handler.postDelayed(hideUnlock, UNLOCK_TIMEOUT_MS)
    }

    // UI helpers
    private fun setControlsVisible(visible: Boolean) {
        val binding = _binding ?: return
        if (visible && locked) return
        controlsVisible = visible
        val controls = binding.mpvControls
        controls.animate().cancel()
        if (visible) {
            if (!controls.isVisible) {
                controls.alpha = 0f
                controls.isVisible = true
            }
            controls.animate().alpha(1f).setDuration(ANIM_MS).start()
            scheduleHideControls()
        } else {
            handler.removeCallbacks(hideControls)
            controls.animate().alpha(0f).setDuration(FADE_OUT_MS).withEndAction { controls.isVisible = false }.start()
        }
        syncSkipWithControls()
    }

    private fun scheduleHideControls() {
        handler.removeCallbacks(hideControls)
        if (viewModel.paused.value != true && !panelOpen && !episodesOpen && !userSeeking) {
            handler.postDelayed(hideControls, CONTROLS_TIMEOUT_MS)
        }
    }

    private fun showSeekFeedback(side: Int, stepMs: Long) {
        val binding = _binding ?: return
        if (side != seekFeedbackSide) seekFeedbackAccumMs = 0
        seekFeedbackSide = side
        seekFeedbackAccumMs += stepMs
        val seconds = seekFeedbackAccumMs / MS_PER_SECOND
        val (shown, other) = if (side < 0) {
            binding.mpvSeekFeedbackLeftText.text = "-$seconds s"
            binding.mpvSeekFeedbackLeft to binding.mpvSeekFeedbackRight
        } else {
            binding.mpvSeekFeedbackRightText.text = "+$seconds s"
            binding.mpvSeekFeedbackRight to binding.mpvSeekFeedbackLeft
        }
        val width = (binding.root.width * SEEK_FEEDBACK_WIDTH_RATIO).toInt()
        shown.updateLayoutParams { this.width = width }
        other.animate().cancel()
        other.alpha = 0f
        other.visibility = View.INVISIBLE
        fadeIn(shown, FAST_ANIM_MS)
        handler.removeCallbacks(hideSeekFeedback)
        handler.postDelayed(hideSeekFeedback, SEEK_FEEDBACK_TIMEOUT_MS)
    }

    private fun showOsd(text: String) {
        val binding = _binding ?: return
        binding.mpvOsd.text = text
        fadeIn(binding.mpvOsd)
        handler.removeCallbacks(hideOsd)
        handler.postDelayed(hideOsd, OSD_TIMEOUT_MS)
    }

    private fun fadeIn(view: View, duration: Long = ANIM_MS) {
        view.animate().cancel()
        if (view.visibility != View.VISIBLE) {
            view.alpha = 0f
            view.visibility = View.VISIBLE
        }
        view.animate().alpha(1f).setDuration(duration).start()
    }

    private fun fadeOut(view: View, hiddenVisibility: Int = View.GONE) {
        if (view.visibility != View.VISIBLE) return
        view.animate().cancel()
        view.animate().alpha(0f).setDuration(FADE_OUT_MS).withEndAction { view.visibility = hiddenVisibility }.start()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun formatTime(seconds: Double): String {
        val total = abs(seconds).toLong()
        val h = total / 3600
        val m = total % 3600 / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s) else String.format(Locale.ROOT, "%d:%02d", m, s)
    }

    private fun formatSpeed(speed: Double): String =
        if (speed % 1.0 == 0.0) "${speed.toInt()}x" else "${speed}x"

    private fun MpvTrack.primaryLabel(): String = title ?: language?.uppercase(Locale.ROOT) ?: "#$id"

    private fun MpvTrack.detailLabel(): String = listOfNotNull(
        if (title != null) language?.uppercase(Locale.ROOT) else null,
        codec?.uppercase(Locale.ROOT),
        channels?.let { "${it}ch" },
        if (isExternal) "external" else null,
    ).joinToString(" · ")

    private fun MpvController.VideoScale.labelRes(): Int = when (this) {
        MpvController.VideoScale.FIT -> R.string.mpv_scale_fit
        MpvController.VideoScale.CROP -> R.string.mpv_scale_crop
        MpvController.VideoScale.STRETCH -> R.string.mpv_scale_stretch
    }

    private fun PlayerException.messageRes(): Int = when (this) {
        is PlayerException.InvalidPlayOptions -> R.string.player_error_invalid_play_options
        is PlayerException.NetworkFailure -> R.string.player_error_network_failure
        is PlayerException.UnsupportedContent -> R.string.player_error_unsupported_content
    }

    override fun onInterceptBackPressed(): Boolean {
        if (panelOpen) {
            closePanel()
            return true
        }
        if (episodesOpen) {
            closeEpisodesPanel()
            return true
        }
        viewModel.close()
        return true
    }

    override fun onPause() {
        super.onPause()
        // No background playback for now: pause when leaving the app
        if (!requireActivity().isChangingConfigurations) viewModel.controller?.setPaused(true)
    }

    override fun onDestroyView() {
        handler.removeCallbacksAndMessages(null)
        cancelSkipAnimations()
        skipSegmentId = null
        skipState = SkipState.NONE
        viewModel.controller?.let { _binding?.mpvSurface?.holder?.removeCallback(it) }
        val activity = requireActivity()
        activity.requestedOrientation = previousOrientation
        fullscreenHelper.disableFullscreen()
        activity.window.keepScreenOn = false
        // Give the screen brightness back to the system
        activity.window.attributes = activity.window.attributes.apply {
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val CONTROLS_TIMEOUT_MS = 4000L
        private const val OSD_TIMEOUT_MS = 1200L
        private const val UNLOCK_TIMEOUT_MS = 2500L
        private const val SEEK_FEEDBACK_TIMEOUT_MS = 700L
        private const val EDGE_INDICATOR_TIMEOUT_MS = 900L
        private const val ANIM_MS = 200L
        private const val SHEET_ANIM_MS = 260L
        private const val FAST_ANIM_MS = 120L
        private const val FADE_OUT_MS = 250L
        private const val MS_PER_SECOND = 1000
        private const val SECONDS_PER_MINUTE = 60.0
        private const val SEEK_FEEDBACK_WIDTH_RATIO = 0.3f
        private const val PANEL_MAX_HEIGHT_RATIO = 0.6f
        private const val PANEL_COLUMN_WIDTH_DP = 340
        private const val PANEL_ROW_HEIGHT_DP = 52
        private const val PANEL_START_SCALE = 0.96f
        private const val PANEL_TEXT_SP = 16f
        private const val PANEL_DETAIL_SP = 12f
        private const val EPISODES_WIDTH_RATIO = 0.36f
        private const val EPISODES_MIN_WIDTH_DP = 320
        private const val EPISODE_THUMB_WIDTH_DP = 80
        private const val EPISODE_THUMB_HEIGHT_DP = 45
        private const val EPISODE_PROGRESS_DP = 3
        private const val EPISODE_ROW_GAP_DP = 4
        private const val EPISODE_TITLE_SP = 15f
        private const val EPISODE_DETAIL_SP = 12f
        private const val EPISODE_PROGRESS_TRACK_COLOR = 0x80000000.toInt()
        private const val FULL_PERCENT = 100.0
        private const val SKIP_APPEAR_MS = 500L
        private const val SKIP_FILL_MS = 10_000L
        private const val SKIP_DISMISS_MS = 700L
        private const val SWIPE_NONE = 0
        private const val SWIPE_BRIGHTNESS = 1
        private const val SWIPE_VOLUME = 2
        private const val SWIPE_EDGE_EXCLUSION_DP = 40
        private const val SWIPE_FULL_RANGE_RATIO = 0.7f
        private const val MIN_BRIGHTNESS = 0.01f
        private const val DEFAULT_SYSTEM_BRIGHTNESS = 128
        private const val MAX_SYSTEM_BRIGHTNESS = 255f
        private const val TRACK_LABEL_LANGUAGE_CHARS = 3
        private const val TRACK_LABEL_TITLE_CHARS = 12
        private const val SPEED_EPSILON = 0.001
        private val SPEEDS = listOf(0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0)
        private val EPISODE_REGEX = Regex("""S\d+:E\d+(-\d+)?""")
        private val YEAR_SUFFIX_REGEX = Regex("""\s\(\d{4}\)$""")
    }
}
