package org.jellyfin.mobile.player.mpv

import org.jellyfin.sdk.model.api.MediaSegmentType
import java.util.UUID

/**
 * Data exposed by [MpvPlayerViewModel] to [MpvPlayerFragment] for the "C+" player design.
 */

/** A media segment drawn on the seek bar (OP = intro, ED = outro, recap, preview…), whatever its skip action. */
data class SegmentMarker(
    val type: MediaSegmentType,
    val startSeconds: Double,
    val endSeconds: Double,
)

data class SeasonInfo(
    val id: UUID,
    val name: String,
)

data class EpisodeInfo(
    val id: UUID,
    /** e.g. "E10 · Le match" */
    val title: String,
    val indexNumber: Int?,
    val runtimeSeconds: Double?,
    /** 0..100, null if never started */
    val playedPercentage: Double?,
    val isPlayed: Boolean,
    val isCurrent: Boolean,
    /** Primary image (thumbnail) URL with auth, or null */
    val imageUrl: String?,
)

data class EpisodeList(
    val seriesName: String,
    val seasons: List<SeasonInfo>,
    val selectedSeasonId: UUID?,
    val episodes: List<EpisodeInfo>,
)
