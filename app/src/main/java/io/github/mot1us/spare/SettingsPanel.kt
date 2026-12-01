package io.github.mot1us.spare

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.EditText
import androidx.core.view.isVisible

/** One translucent TV surface: navigation stays on the left, actual settings on the right. */
@SuppressLint("ViewConstructor", "SetTextI18n")
class SettingsPanel(context: Context, private val render: (String) -> Unit, private val close: () -> Unit, heading: String = "Settings") : LinearLayout(context) {
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private val navigation = LinearLayout(context).apply { orientation = VERTICAL; tag = "settings-navigation" }
    private val content = LinearLayout(context).apply { orientation = VERTICAL; setPadding(dp(24), 0, dp(8), dp(16)); tag = "settings-content" }
    private val contentScroll = ScrollView(context).apply { overScrollMode = OVER_SCROLL_NEVER; isVerticalScrollBarEnabled = false; isFocusableInTouchMode = true; addView(content) }
    private val navRows = linkedMapOf<String, TextView>()
    private val controls = mutableListOf<View>()
    var leaveNavigation: (() -> Unit)? = null
    private var selected = "Playlists"
    private var renderPending = false
    private val renderSelection = Runnable { if (opened && renderPending) { renderPending = false; render(selected) } }
    private var detailBack: (() -> Unit)? = null
    val opened get() = isVisible
    init {
        orientation = HORIZONTAL; visibility = GONE; tag = "settings-panel"; setPadding(dp(28), dp(24), dp(24), dp(24))
        background = GuideTheme.guideBackground()
        val left = LinearLayout(context).apply { orientation = VERTICAL; setPadding(0, 0, dp(18), 0) }
        left.addView(label(heading, 23f), LayoutParams(-1, dp(48)))
        left.addView(ScrollView(context).apply { overScrollMode = OVER_SCROLL_NEVER; isVerticalScrollBarEnabled = false; addView(navigation) }, LayoutParams(-1, 0, 1f))
        left.addView(label("← / Back   Return", 10f), LayoutParams(-1, dp(26)))
        addView(left, LayoutParams(dp(220), -1))
        addView(contentScroll, LayoutParams(0, -1, 1f))
        contentScroll.setOnKeyListener { _, key, event -> if (key == KeyEvent.KEYCODE_DPAD_LEFT) { if (event.action == KeyEvent.ACTION_DOWN) focusNavigation(); true } else false }
    }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && (findFocus() is EditText || controls.filterIsInstance<SettingsContent>().any { it.handlesLeft(findFocus()) })) return super.dispatchKeyEvent(event)
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (contentScroll.hasFocus()) focusNavigation() else (leaveNavigation ?: close).invoke()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }
    private fun label(value: String, size: Float) = TextView(context).apply { text = value; textSize = size; typeface = AppFont.face(); setTextColor(Color.WHITE); gravity = Gravity.CENTER_VERTICAL }
    fun open(items: List<String>) {
        navigation.removeAllViews(); navRows.clear()
        items.forEachIndexed { index, item ->
            val row = label(item, 12f).apply {
                isFocusableInTouchMode = true; isClickable = true; setPadding(dp(12), 0, dp(8), 0)
                background = GuideTheme.background(resources.displayMetrics.density); setTextColor(GuideTheme.ink())
                tag = "settings-nav:$item"; layoutParams = LayoutParams(-1, dp(37)).apply { bottomMargin = dp(4) }
                setOnFocusChangeListener { _, active -> if (active && selected != item) selectPage(item, defer = true) }
                setOnClickListener { selectPage(item); focusContent() }
                setOnKeyListener { _, key, event -> when (key) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { if (event.action == KeyEvent.ACTION_DOWN) navRows[items[(index + if (key == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1).coerceIn(items.indices)]]?.requestFocus(); true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { if (event.action == KeyEvent.ACTION_DOWN) focusContent(); true }
                    KeyEvent.KEYCODE_DPAD_LEFT -> { if (event.action == KeyEvent.ACTION_UP && event.repeatCount == 0) close(); true }
                    else -> false
                } }
            }
            navRows[item] = row; navigation.addView(row)
        }
        if (selected !in items) selected = items.first()
        visibility = VISIBLE; selectPage(selected); navRows[selected]?.requestFocus()
    }
    private fun selectPage(item: String, defer: Boolean = false) {
        removeCallbacks(renderSelection); selected = item; navRows.forEach { (name, row) -> row.isSelected = name == item }
        renderPending = defer
        if (defer) postDelayed(renderSelection, 120) else render(item)
    }
    fun onDetailBack(action: (() -> Unit)?) { detailBack = action }
    fun custom(view: View, heightDp: Int = 390) {
        controls.add(view); content.addView(view, LayoutParams(-1, dp(heightDp)))
    }
    fun page(title: String, description: String) {
        // Keep focus on a stable content container while replacing a focused option.
        // Otherwise Android can enter a different navigation page during the render.
        if (content.hasFocus()) { contentScroll.descendantFocusability = FOCUS_BEFORE_DESCENDANTS; contentScroll.requestFocus(); contentScroll.descendantFocusability = FOCUS_AFTER_DESCENDANTS }
        controls.clear(); content.removeAllViews()
        content.addView(label(title, 23f).apply { tag = "settings-page-title"; typeface = AppFont.face(true) }, LayoutParams(-1, dp(45)))
        if (description.isNotEmpty()) note(description)
    }
    /**
     * Long text the remote can scroll: it takes the cursor (with a focus outline), and Up/Down move it half a screen at a
     * time. At the top, Up moves to the control above as usual.
     */
    fun scrollingNote(message: String, identifier: String? = null) {
        val text = label(message, 12f).apply {
            // Focused, the note takes the theme's focus colour (white in some themes), so its text takes the focus ink.
            tag = identifier; setPadding(dp(8), dp(6), dp(8), dp(14)); isFocusableInTouchMode = true; isFocusable = true
            setTextColor(android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(GuideTheme.focusText, Color.LTGRAY)))
            setOnFocusChangeListener { view, focused -> view.background = if (focused) GuideTheme.background(resources.displayMetrics.density, 0x33323D4B) else null }
            setOnKeyListener { _, key, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener key == KeyEvent.KEYCODE_DPAD_DOWN || key == KeyEvent.KEYCODE_DPAD_UP && contentScroll.scrollY > 0
                val step = contentScroll.height / 2
                when (key) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> { contentScroll.smoothScrollBy(0, step); true }
                    KeyEvent.KEYCODE_DPAD_UP -> if (contentScroll.scrollY > 0) { contentScroll.smoothScrollBy(0, -step); true } else false
                    else -> false
                }
            }
        }
        content.addView(text, LayoutParams(-1, -2))
    }
    fun note(message: String, identifier: String? = null) { content.addView(label(message, 12f).apply { tag = identifier; setTextColor(Color.LTGRAY); setPadding(0, dp(4), 0, dp(14)) }, LayoutParams(-1, -2)) }
    fun input(title: String, value: String, hint: String): EditText {
        note(title)
        val field = EditText(context).apply {
            tag = "settings-input:$title"; setText(value); this.hint = hint; setSingleLine(); setSelectAllOnFocus(true)
            setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY); textSize = 15f
            filters = arrayOf(android.text.InputFilter.LengthFilter(80))
            setOnKeyListener { _, key, event -> if (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.action == KeyEvent.ACTION_DOWN) controls[(controls.indexOf(this) + if (key == KeyEvent.KEYCODE_DPAD_UP) -1 else 1).coerceIn(controls.indices)].requestFocus(); true
            } else false }
        }
        controls.add(field); content.addView(field, LayoutParams(-1, dp(48)).apply { bottomMargin = dp(12) })
        return field
    }
    fun action(title: String, detail: String = "", selected: Boolean = false, execute: () -> Unit) {
        val text = label(title, 13f); val subtitle = label(detail, 11f).apply { setTextColor(Color.LTGRAY) }
        val box = LinearLayout(context).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isFocusableInTouchMode = true; isClickable = true
            setPadding(dp(14), dp(9), dp(14), dp(9)); background = GuideTheme.background(resources.displayMetrics.density, 0x66323D4B, marker = true, short = true); isSelected = selected
            tag = "settings-option:$title"; contentDescription = title + (if (selected) ", selected" else "") + if (detail.isEmpty()) "" else ". $detail"
            val labels = LinearLayout(context).apply { orientation = VERTICAL; addView(text); if (detail.isNotEmpty()) addView(subtitle) }
            // A chosen option is underlined (see GuideTheme.marked), not ticked.
            addView(labels, LayoutParams(0, -2, 1f))
            setOnFocusChangeListener { _, focused -> text.setTextColor(if (focused) GuideTheme.focusText else Color.WHITE); subtitle.setTextColor(if (focused) GuideTheme.focusText else Color.LTGRAY) }
            setOnClickListener { execute() }
            setOnKeyListener { _, key, event -> when (key) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) execute(); true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) focusNavigation(); true }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { if (event.action == KeyEvent.ACTION_DOWN) controls[(controls.indexOf(this) + if (key == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1).coerceIn(controls.indices)].requestFocus(); true }
                else -> false
            } }
        }
        controls.add(box); content.addView(box, LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
    }
    fun choices(values: List<String>, checked: (Int) -> Boolean, choose: (Int) -> Unit) {
        val list = androidx.recyclerview.widget.RecyclerView(context).apply {
            layoutManager = androidx.recyclerview.widget.LinearLayoutManager(context); itemAnimator = null; overScrollMode = OVER_SCROLL_NEVER
            descendantFocusability = FOCUS_AFTER_DESCENDANTS
        }
        var pending = false
        fun focusAt(index: Int) {
            if (index !in values.indices || pending) return
            val child = list.findViewHolderForAdapterPosition(index)?.itemView
            if (child != null) { child.requestFocus(); return }
            pending = true; list.stopScroll(); list.scrollToPosition(index)
            fun attempt(left: Int) {
                if (!opened) { pending = false; return }
                val row = list.findViewHolderForAdapterPosition(index)?.itemView
                if (row != null) { pending = false; row.requestFocus() } else if (left > 0) list.postOnAnimation { attempt(left - 1) } else pending = false
            }; list.postOnAnimation { attempt(20) }
        }
        list.adapter = object : androidx.recyclerview.widget.RecyclerView.Adapter<ChoiceHolder>() {
            override fun getItemCount() = values.size
            override fun onCreateViewHolder(parent: android.view.ViewGroup, type: Int) = ChoiceHolder(label("", 12f).apply {
                isFocusableInTouchMode = true; isClickable = true; setPadding(dp(12), 0, dp(8), 0)
                setTextColor(GuideTheme.ink()); background = GuideTheme.background(resources.displayMetrics.density, marker = true, short = true)
                layoutParams = androidx.recyclerview.widget.RecyclerView.LayoutParams(-1, dp(38))
            })
            override fun onBindViewHolder(holder: ChoiceHolder, position: Int) {
                holder.label.text = values[position]; holder.label.isSelected = checked(position)
                holder.label.contentDescription = values[position] + if (checked(position)) ", selected" else ""
                holder.label.setOnClickListener { choose(position); notifyItemChanged(position) }
                holder.label.setOnKeyListener { _, key, event -> when (key) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) focusNavigation(); true }
                    KeyEvent.KEYCODE_DPAD_UP -> { if (event.action == KeyEvent.ACTION_DOWN) { if (position == 0) { if (event.repeatCount == 0) controls.firstOrNull()?.requestFocus() } else focusAt(position - 1) }; true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { if (event.action == KeyEvent.ACTION_DOWN) focusAt(position + 1); true }
                    else -> false
                } }
            }
        }
        controls.add(list); content.addView(list, LayoutParams(-1, dp(320)))
    }
    private class ChoiceHolder(val label: TextView) : androidx.recyclerview.widget.RecyclerView.ViewHolder(label)
    fun refresh(focus: String? = null) {
        removeCallbacks(renderSelection); renderPending = false
        val restore = focus ?: content.findFocus()?.tag?.toString()?.removePrefix("settings-option:")
        navRows.values.forEach { it.background = GuideTheme.background(resources.displayMetrics.density) }
        render(selected); if (restore != null) post { if (opened) content.findViewWithTag<View>("settings-option:$restore")?.requestFocus() }
    }
    fun selectSetting(item: String) { navRows[item]?.requestFocus(); selectPage(item); focusContent() }
    fun focusNavigation() { navRows[selected]?.requestFocus() }
    fun focusContent() { if (renderPending) { removeCallbacks(renderSelection); renderPending = false; render(selected) }; val first = controls.firstOrNull(); if (first is SettingsContent) first.focusContent() else if (first?.requestFocus() != true) contentScroll.requestFocus() }
    fun focusOption(title: String) { content.findViewWithTag<View>("settings-option:$title")?.requestFocus() }
    fun back() { if (contentScroll.hasFocus() && detailBack != null) { val action = detailBack; detailBack = null; action?.invoke() } else if (contentScroll.hasFocus()) focusNavigation() else close() }
}
