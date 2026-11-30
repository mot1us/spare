package io.github.mot1us.spare

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

data class GuideSection(val title: String, val key: String, val active: Boolean = false, val playlist: String = "", val category: String? = null, val header: Boolean = false) {
    val rowId: Long by lazy { Channel.stableLongId(key) }
}

class SidebarAdapter(private val context: Context, private val select: (GuideSection) -> Unit, private val enterGuide: () -> Unit, private val openToolbar: () -> Unit, private val openModes: () -> Unit, private val move: (Int) -> Unit,
    private val highlight: (GuideSection, Boolean) -> Unit = { _, _ -> }) : RecyclerView.Adapter<SidebarAdapter.Holder>() {
    private var items = emptyList<GuideSection>()
    private var focusedKey: String? = null
    private var activeKey: String? = null
    private var positions = emptyMap<String, Int>()
    /** Settings › Guide › Fast scrolling: a held Up or Down speeds up here too (see [HeldScroll]). */
    var fastScroll: () -> Boolean = { false }
    /** Called with the cursor's row while Up or Down is held, for the still position label. */
    var held: (Int, GuideSection) -> Unit = { _, _ -> }
    private var holdStart = 0L
    init { setHasStableIds(true) }
    fun submit(next: List<GuideSection>) {
        if (items == next) return
        val previous = items
        val diff = androidx.recyclerview.widget.DiffUtil.calculateDiff(object : androidx.recyclerview.widget.DiffUtil.Callback() {
            override fun getOldListSize() = previous.size
            override fun getNewListSize() = next.size
            override fun areItemsTheSame(old: Int, new: Int) = previous[old].key == next[new].key
            override fun areContentsTheSame(old: Int, new: Int) = previous[old] == next[new]
        })
        items = next; positions = next.withIndex().associate { it.value.key to it.index }; activeKey = next.firstOrNull { it.active }?.key; diff.dispatchUpdatesTo(this)
    }
    fun activate(key: String?) {
        if (activeKey == key) return
        val before = activeKey; activeKey = key
        listOfNotNull(positions[before], positions[key]).distinct().forEach { notifyItemChanged(it, "active") }
    }
    override fun getItemId(position: Int) = items[position].rowId
    fun rememberedPosition() = positions[focusedKey] ?: activePosition()
    fun activePosition() = positions[activeKey] ?: 0
    /** The category whose channels are on screen, when it has a row here; otherwise where the cursor last was. */
    fun shownPosition() = positions[activeKey] ?: rememberedPosition()
    fun focusedSection() = positions[focusedKey]?.let(items::get)
    override fun getItemCount() = items.size
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val d = context.resources.displayMetrics.density
        val text = object : TextView(context) {
            override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                    val at = items.indexOfFirst { it.key == tag }
                    val now = android.os.SystemClock.uptimeMillis()
                    if (event.repeatCount == 0) holdStart = now
                    val rows = if (fastScroll() && event.repeatCount > 0) HeldScroll.rows(now - holdStart) else 1
                    val direction = if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
                    val next = at + direction * rows
                    // A fast run stops at either end; only a single Up from the first category leaves the list.
                    if (next < 0 && at > 0) move(0)
                    else if (next < 0) { if (event.repeatCount == 0) openModes() }
                    else if (next > items.lastIndex) { if (at < items.lastIndex) move(items.lastIndex) }
                    else move(next)
                    if (event.repeatCount > 0) items.getOrNull(next.coerceIn(0, items.lastIndex))?.let { held(next.coerceIn(0, items.lastIndex), it) }
                    return true
                }
                if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) { openToolbar(); return true }
                if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) { enterGuide(); return true }
                return super.onKeyDown(keyCode, event)
            }
        }.apply {
            isFocusable = true; isFocusableInTouchMode = true; isClickable = true; textSize = 12f; gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding((10*d).toInt(), 0, (8*d).toInt(), 0); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(GuideTheme.focusText, Color.WHITE)))
            fun shape(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = 4*d }
            background = FocusFade().apply { addState(intArrayOf(android.R.attr.state_focused), shape(Color.WHITE)); addState(intArrayOf(android.R.attr.state_selected), shape(0x553F4754)); addState(intArrayOf(), shape(Color.TRANSPARENT)) }
            layoutParams = RecyclerView.LayoutParams(-1, (34*d).toInt()).apply { bottomMargin = (4*d).toInt() }
        }
        return Holder(text)
    }
    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.label.background = GuideTheme.background(context.resources.displayMetrics.density)
        val item = items[position]
        holder.label.tag = item.key; holder.label.text = item.title; holder.label.contentDescription = item.title
        holder.label.isSelected = item.key == activeKey
        holder.label.typeface = AppFont.face(item.key == activeKey || item.header)
        holder.label.setOnFocusChangeListener { _, focused -> if (focused) focusedKey = item.key; highlight(item, focused) }
        holder.label.setOnClickListener { select(item) }
    }
    override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) onBindViewHolder(holder, position) else {
            val item = items[position]; holder.label.isSelected = item.key == activeKey
            holder.label.typeface = AppFont.face(item.key == activeKey || item.header)
        }
    }
    class Holder(val label: TextView) : RecyclerView.ViewHolder(label)
}
