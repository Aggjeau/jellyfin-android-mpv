package org.jellyfin.mobile.player.mpv

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import org.jellyfin.mobile.R
import org.jellyfin.sdk.model.api.MediaSegmentType

/**
 * Seek bar of the mpv player: 6dp track, accent progress, white-ringed thumb and
 * media segment highlights (OP / ED in coral, other segments in a light neutral) with small labels under the track.
 */
class MpvSeekBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    interface Listener {
        fun onStartTracking()
        fun onProgressChanged(seconds: Double)
        fun onStopTracking(seconds: Double)
    }

    var listener: Listener? = null

    var durationSeconds: Double = 0.0
        set(value) {
            field = value
            invalidate()
        }

    var positionSeconds: Double = 0.0
        set(value) {
            if (isTracking) return
            field = value
            invalidate()
        }

    var markers: List<SegmentMarker> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    var isTracking = false
        private set

    private val density = resources.displayMetrics.density
    private val trackHeight = 6 * density
    private val thumbRadius = 9 * density
    private val thumbRadiusActive = 12 * density
    private val thumbRing = 2 * density
    private val sidePadding = thumbRadiusActive

    private val accent = ContextCompat.getColor(context, R.color.jellyfin_accent)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TRACK_COLOR }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val mainSegmentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = MAIN_SEGMENT_COLOR }
    private val otherSegmentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = OTHER_SEGMENT_COLOR }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MAIN_SEGMENT_COLOR
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, LABEL_SP, resources.displayMetrics)
    }
    private val rect = RectF()

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = (DEFAULT_HEIGHT_DP * density).toInt()
        setMeasuredDimension(
            getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
            resolveSize(desiredHeight, heightMeasureSpec),
        )
    }

    private val trackLeft get() = sidePadding
    private val trackRight get() = width - sidePadding
    private val trackWidth get() = (trackRight - trackLeft).coerceAtLeast(1f)
    private val trackCenterY get() = height / 2f

    private fun xFor(seconds: Double): Float {
        if (durationSeconds <= 0) return trackLeft
        val fraction = (seconds / durationSeconds).coerceIn(0.0, 1.0)
        return trackLeft + (trackWidth * fraction).toFloat()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val top = trackCenterY - trackHeight / 2
        val bottom = trackCenterY + trackHeight / 2
        val radius = trackHeight / 2

        // Background track
        rect.set(trackLeft, top, trackRight, bottom)
        canvas.drawRoundRect(rect, radius, radius, trackPaint)

        // Segment highlights (under the progress)
        if (durationSeconds > 0) {
            for (marker in markers) {
                val startX = xFor(marker.startSeconds)
                val endX = xFor(marker.endSeconds)
                if (endX - startX < 1f) continue
                rect.set(startX, top, endX, bottom)
                canvas.drawRoundRect(rect, radius, radius, if (marker.isMain()) mainSegmentPaint else otherSegmentPaint)
            }
        }

        // Progress
        val thumbX = xFor(positionSeconds)
        if (thumbX > trackLeft) {
            rect.set(trackLeft, top, thumbX, bottom)
            canvas.drawRoundRect(rect, radius, radius, progressPaint)
        }

        // Labels under the track ("OP" / "ED")
        if (durationSeconds > 0) {
            val baseline = bottom + LABEL_GAP_DP * density - labelPaint.ascent()
            for (marker in markers) {
                val label = marker.label() ?: continue
                val centerX = (xFor(marker.startSeconds) + xFor(marker.endSeconds)) / 2
                canvas.drawText(label, centerX, baseline, labelPaint)
            }
        }

        // Thumb with white ring
        val thumbRadius = if (isTracking) thumbRadiusActive else thumbRadius
        canvas.drawCircle(thumbX, trackCenterY, thumbRadius, ringPaint)
        canvas.drawCircle(thumbX, trackCenterY, thumbRadius - thumbRing, thumbPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || durationSeconds <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isTracking = true
                listener?.onStartTracking()
                updateFromTouch(event.x)
            }
            MotionEvent.ACTION_MOVE -> if (isTracking) updateFromTouch(event.x)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (isTracking) {
                updateFromTouch(event.x)
                isTracking = false
                parent?.requestDisallowInterceptTouchEvent(false)
                listener?.onStopTracking(positionSeconds)
                invalidate()
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private fun updateFromTouch(x: Float) {
        val fraction = ((x - trackLeft) / trackWidth).coerceIn(0f, 1f)
        val seconds = durationSeconds * fraction
        // Bypass the tracking guard of the setter
        isTracking = false
        positionSeconds = seconds
        isTracking = true
        listener?.onProgressChanged(seconds)
    }

    private fun SegmentMarker.isMain() = type == MediaSegmentType.INTRO || type == MediaSegmentType.OUTRO

    private fun SegmentMarker.label(): String? = when (type) {
        MediaSegmentType.INTRO -> "OP"
        MediaSegmentType.OUTRO -> "ED"
        else -> null
    }

    companion object {
        private const val DEFAULT_HEIGHT_DP = 48
        private const val LABEL_SP = 10f
        private const val LABEL_GAP_DP = 3
        private const val TRACK_COLOR = 0x4DFFFFFF
        private const val MAIN_SEGMENT_COLOR = 0xFFF0997B.toInt()
        private const val OTHER_SEGMENT_COLOR = 0x99D9D4CF.toInt()
    }
}
