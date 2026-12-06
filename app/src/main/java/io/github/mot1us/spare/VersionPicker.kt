package io.github.mot1us.spare

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.drawable.toDrawable
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** The one player keeps running while this drawer looks for other copies. Back only dismisses it. */
@android.annotation.SuppressLint("SetTextI18n")
internal class VersionPicker(activity: Activity, title: String, current: String,
    private val memory: VersionMemory, private val choose: (PlaybackCopy, List<PlaybackCopy>) -> Unit) : Dialog(activity) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(n: Int) = (n * density).toInt()
    private fun line(size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        textSize = size; setTextColor(color); typeface = AppFont.face(bold)
        maxLines = 1; ellipsize = TextUtils.TruncateAt.END
    }
    private val muted = 0xFFC0C9D6.toInt()
    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(26), dp(24), dp(20))
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(0xFF192434.toInt(), 0xFF0A101A.toInt(), 0xFF080D16.toInt()))
        tag = "player-version-panel"
    }
    private val hint = line(12f, muted).apply { maxLines = 2; text = "Finding other copies…" }
    private val footer = line(12f, muted)
    private val entries = mutableListOf<PlaybackCopy>()
    private class Holder(val row: TextView) : RecyclerView.ViewHolder(row)
    private val choices = object : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = entries.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(line(14f, Color.WHITE, true).apply {
            layoutParams = RecyclerView.LayoutParams(-1, dp(66)).apply { bottomMargin = dp(7) }
            isFocusable = true; isFocusableInTouchMode = true; isClickable = true
            maxLines = 2; gravity = Gravity.CENTER_VERTICAL; setLineSpacing(dp(3).toFloat(), 1f)
            LibraryStyle.control(this)
            val focus = intArrayOf(android.R.attr.state_focused)
            setTextColor(ColorStateList(arrayOf(focus, intArrayOf()), intArrayOf(GuideTheme.focusText, Color.WHITE)))
        })
        override fun onBindViewHolder(holder: Holder, position: Int) {
            val choice = entries[position]
            val status = when {
                choice.caution -> " · Check Dolby Vision support"
                memory.outcome(choice.key) > 0 -> " · Played well"
                memory.outcome(choice.key) < 0 -> " · Recent trouble"
                else -> ""
            }
            val label = (choice.source + status).take(54)
            holder.row.text = android.text.SpannableString("$label\n${names[position]}").apply {
                setSpan(android.text.style.RelativeSizeSpan(.84f), 0, label.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            holder.row.tag = "switch-version:$position"
            holder.row.setOnClickListener { if (isShowing) choose(choice, entries.toList()) }
        }
    }
    private var names = emptyList<String>()
    private val list = RecyclerView(context).apply {
        layoutManager = LinearLayoutManager(context); itemAnimator = null; adapter = choices
        overScrollMode = View.OVER_SCROLL_NEVER
    }
    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        fun add(view: View, gap: Int) = panel.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(gap) })
        add(line(12f, muted, true).apply { text = "VERSIONS"; letterSpacing = .12f }, 0)
        add(line(23f, Color.WHITE, true).apply { text = title; maxLines = 2 }, 6)
        add(line(13f, Color.WHITE).apply { text = "Current  ·  ${current.removePrefix("From ")}"; maxLines = 2 }, 10)
        add(hint, 15)
        panel.addView(list, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(10) })
        add(footer, 10)
        setContentView(panel)
        window?.apply {
            setWindowAnimations(0)
            setBackgroundDrawable(Color.TRANSPARENT.toDrawable()); setGravity(Gravity.END)
            setDimAmount(.36f); addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setLayout(minOf(dp(430), activity.resources.displayMetrics.widthPixels), -1)
        }
    }
    override fun onStart() {
        super.onStart()
        if (Motion.panel > 0L) {
            panel.translationX = dp(26).toFloat(); panel.alpha = .6f
            panel.animate().translationX(0f).alpha(1f).setDuration(Motion.panel).start()
        }
    }
    fun at(position: Long) { footer.text = "Switch at ${LibraryController.duration(position)}   ·   Back to close" }
    fun offer(found: List<PlaybackCopy>, done: Boolean, partial: Boolean) {
        val before = entries.size
        val known = entries.mapTo(HashSet()) { it.item.url }
        entries.addAll(found.filter { known.add(it.item.url) })
        val labels = MovieVersions.distinguish(entries.map { it.source + "\n" + it.quality })
        val previous = names
        names = labels.map { it.substringAfter('\n') }
        previous.indices.filter { previous[it] != names[it] }.forEach { choices.notifyItemChanged(it) }
        if (entries.size > before) {
            choices.notifyItemRangeInserted(before, entries.size - before)
            if (before == 0) list.post { list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
        }
        hint.text = when {
            !done -> "Finding other copies…"
            partial && entries.isEmpty() -> "Couldn’t check every source. Try again in a moment."
            entries.isEmpty() -> "No other compatible copies found for this title."
            partial -> "Some sources didn’t respond. Choose a copy below."
            else -> "Choose another copy  ·  ${entries.size} available"
        }
    }
}
