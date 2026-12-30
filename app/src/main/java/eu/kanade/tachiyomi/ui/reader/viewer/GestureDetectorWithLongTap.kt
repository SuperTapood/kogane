package eu.kanade.tachiyomi.ui.reader.viewer

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ViewConfiguration
import kotlin.math.abs

/**
 * Recognizes a hold without claiming the second tap of a double-tap zoom gesture.
 */
internal class GestureDetectorWithLongTap(
    context: Context,
    listener: Listener,
) : GestureDetector(context, listener) {

    private val handler = Handler(Looper.getMainLooper())
    private val configuration = ViewConfiguration.get(context)
    private val touchSlop = configuration.scaledTouchSlop
    private val doubleTapSlop = configuration.scaledDoubleTapSlop
    private val longTapTime = ViewConfiguration.getLongPressTimeout().toLong()
    private val doubleTapTime = ViewConfiguration.getDoubleTapTimeout().toLong()

    private var lastTapUp = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var downEvent: MotionEvent? = null
    private var holding = false

    private val confirmLongTap = Runnable {
        val event = downEvent ?: return@Runnable
        downEvent = null
        holding = true
        event.action = MotionEvent.ACTION_CANCEL
        try {
            // Cancel this detector's pending tap as well as the viewer's touch stream.
            super.onTouchEvent(event)
            listener.onLongTapConfirmed(event)
        } finally {
            event.recycle()
        }
    }

    /** Call before dispatching to the viewer so a hold cannot become a drag or a tap on release. */
    fun consumeLongTap(event: MotionEvent): Boolean {
        if (!holding) return false
        val action = event.actionMasked
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> holding = false
        }
        return action != MotionEvent.ACTION_DOWN
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelPendingLongTap()
                val dx = ev.rawX - lastTapX
                val dy = ev.rawY - lastTapY
                val isSecondTap = lastTapUp != 0L && ev.downTime - lastTapUp in 0..doubleTapTime &&
                    dx * dx + dy * dy < doubleTapSlop * doubleTapSlop
                lastTapUp = 0L
                if (!isSecondTap) {
                    downEvent = MotionEvent.obtain(ev)
                    handler.postDelayed(confirmLongTap, longTapTime)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                downEvent?.let { down ->
                    if (abs(ev.rawX - down.rawX) > touchSlop || abs(ev.rawY - down.rawY) > touchSlop) {
                        cancelPendingLongTap()
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                downEvent?.let { down ->
                    lastTapUp = ev.eventTime
                    lastTapX = down.rawX
                    lastTapY = down.rawY
                }
                cancelPendingLongTap()
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> cancelPendingLongTap()
        }
        return super.onTouchEvent(ev)
    }

    fun cancelPendingLongTap() {
        handler.removeCallbacks(confirmLongTap)
        downEvent?.recycle()
        downEvent = null
    }

    abstract class Listener : SimpleOnGestureListener() {
        /** The viewer should dispatch [cancelEvent] before showing the reader controls. */
        abstract fun onLongTapConfirmed(cancelEvent: MotionEvent)
    }
}
