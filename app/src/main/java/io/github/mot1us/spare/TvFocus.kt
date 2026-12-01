package io.github.mot1us.spare

import android.content.Context
import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Holding Up or Down in a long list speeds up (issue #13): one row a step at first, then 3 after a second, then 8.
 * Android repeats a held key about 20 times a second.
 */
object HeldScroll {
    // Gentle on purpose: 0.61.0 jumped 3 then 8 rows a step and the list seemed to leap about on a TV (owner, 2026-11-30).
    fun rows(heldMs: Long) = when { heldMs >= 3000 -> 4; heldMs >= 1200 -> 2; else -> 1 }
    /** "245 / 3,180" for the fast-scroll label. */
    fun position(index: Int, count: Int) = "%,d / %,d".format(index + 1, count)
}

/** One frame-paced scroll owner, retargeted rather than restarted for each remote repeat. */
object TvFocus {
    class Layout(context: Context) : LinearLayoutManager(context) {
        override fun requestChildRectangleOnScreen(parent: RecyclerView, child: View, rect: Rect, immediate: Boolean, focusedChildVisible: Boolean): Boolean = false
        override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
            extraLayoutSpace[0] = height / 2; extraLayoutSpace[1] = height / 2
        }
    }
    private class Motion(list: RecyclerView) : Runnable {
        private val list = WeakReference(list)
        var row = WeakReference<View>(null)
        var posted = false
        override fun run() {
            posted = false
            val list = list.get() ?: return; val row = row.get() ?: return
            if (!list.isShown || !row.hasFocus() || row.parent !== list) return
            if (!list.isComputingLayout) {
                val horizontal = list.layoutManager?.canScrollHorizontally() == true
                val delta = if (horizontal) row.left + row.width / 2 - list.width / 2 else row.top + row.height / 2 - list.height / 2
                if (abs(delta) <= 1) return
                val step = (delta * .42f).roundToInt().let { if (it == 0) delta.compareTo(0) else it }
                list.scrollBy(if (horizontal) step else 0, if (horizontal) 0 else step)
                // At either end the list may have no scroll space left.
                if (if (horizontal) list.canScrollHorizontally(delta.compareTo(0)) else list.canScrollVertically(delta.compareTo(0))) schedule()
            } else schedule()
        }
        fun schedule() { if (!posted) { posted = true; list.get()?.postOnAnimation(this) } }
    }
    private val motions = WeakHashMap<RecyclerView, Motion>()
    fun center(list: RecyclerView, row: View) {
        if (list.height == 0 || list.width == 0) return
        val motion = motions.getOrPut(list) { Motion(list) }
        motion.row = WeakReference(row); motion.schedule()
    }
}
