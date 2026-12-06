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
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.isVisible

/**
 * One translucent TV surface in three columns: sections, short setting rows, and help for the highlighted row. An on/off
 * setting has a switch and the word, a pick-one list has radio marks, and a row that opens a list shows its current choice
 * (owner, 2026-12-02). Rows change in place, so a switch never redraws the page or moves the list.
 */
@SuppressLint("ViewConstructor", "SetTextI18n")
class SettingsPanel(context: Context, private val render: (String) -> Unit, private val close: () -> Unit) : LinearLayout(context) {
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private val navigation = LinearLayout(context).apply { orientation = VERTICAL; tag = "settings-navigation" }
    private val content = LinearLayout(context).apply { orientation = VERTICAL; setPadding(dp(24), 0, dp(8), dp(16)); tag = "settings-content" }
    private val contentScroll = ScrollView(context).apply { overScrollMode = OVER_SCROLL_NEVER; isVerticalScrollBarEnabled = false; isFocusableInTouchMode = true; addView(content) }
    private val navRows = linkedMapOf<String, TextView>()
    private val controls = mutableListOf<View>()
    /** Re-reads each row's state after any of them changes a setting. */
    private val rows = mutableListOf<() -> Unit>()
    private val helpTitle = label("", 16f).apply { tag = "settings-help-title"; setPadding(0, 0, 0, dp(8)) }
    private val helpText = label("", 13f).apply { tag = "settings-help"; setTextColor(Color.LTGRAY); setLineSpacing(0f, 1.1f) }
    private val aside = LinearLayout(context).apply { orientation = VERTICAL; setPadding(0, dp(20), 0, 0) }
    private val help = LinearLayout(context).apply { orientation = VERTICAL; setPadding(dp(20), dp(8), dp(8), 0); addView(helpTitle); addView(helpText); addView(aside) }
    private val helpEdge = View(context).apply { setBackgroundColor(0x33FFFFFF) }
    private var pageTitle = ""
    private var pageDescription = ""
    private val settleHelp = Runnable { if (controls.none { it.hasFocus() }) pageHelp() }
    var leaveNavigation: (() -> Unit)? = null
    private var selected = "Playlists"
    private var renderPending = false
    private val renderSelection = Runnable { if (opened && renderPending) { renderPending = false; render(selected) } }
    private var detailBack: (() -> Unit)? = null
    val opened get() = isVisible
    init {
        orientation = HORIZONTAL; visibility = GONE; tag = "settings-panel"; setPadding(dp(28), dp(24), dp(24), dp(24))
        background = GuideTheme.settingsBackground()
        val left = LinearLayout(context).apply { orientation = VERTICAL; setPadding(0, 0, dp(18), 0) }
        left.addView(label("Settings", 23f), LayoutParams(-1, dp(48)))
        left.addView(ScrollView(context).apply { overScrollMode = OVER_SCROLL_NEVER; isVerticalScrollBarEnabled = false; addView(navigation) }, LayoutParams(-1, 0, 1f))
        left.addView(label("← / Back   Return", 10f), LayoutParams(-1, dp(26)))
        addView(left, LayoutParams(dp(220), -1))
        addView(contentScroll, LayoutParams(dp(CONTENT_DP), -1))
        addView(helpEdge, LayoutParams(dp(1), -1).apply { topMargin = dp(48) })
        addView(help, LayoutParams(0, -1, 1f).apply { topMargin = dp(48) })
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
                setOnFocusChangeListener { _, active -> if (active) { if (selected != item) selectPage(item, defer = true) else pageHelp() } }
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
    /** [wide] pages (editors, reports) use the help column too; their description sits above the rows. */
    fun hideKeyboard() { (context.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(windowToken, 0) }
    fun page(title: String, description: String, wide: Boolean = false) {
        hideKeyboard()
        // Keep focus on a stable content container while replacing a focused option.
        // Otherwise Android can enter a different navigation page during the render.
        val inside = content.hasFocus()
        if (inside) { contentScroll.descendantFocusability = FOCUS_BEFORE_DESCENDANTS; contentScroll.requestFocus(); contentScroll.descendantFocusability = FOCUS_AFTER_DESCENDANTS }
        controls.clear(); rows.clear(); content.removeAllViews(); aside.removeAllViews()
        pageTitle = title; pageDescription = description
        help.isVisible = !wide; helpEdge.isVisible = !wide
        contentScroll.layoutParams = if (wide) LayoutParams(0, -1, 1f) else LayoutParams(dp(CONTENT_DP), -1)
        content.addView(label(title, 23f).apply { tag = "settings-page-title"; typeface = AppFont.face(true); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LayoutParams(-1, dp(45)))
        if (wide && description.isNotEmpty()) note(description)
        // A row usually takes the cursor again at once and shows its own help; only a page left without one shows the page's.
        removeCallbacks(settleHelp); if (inside) postDelayed(settleHelp, 100) else pageHelp()
    }
    private fun pageHelp() = showHelp(pageTitle, pageDescription)
    private fun showHelp(title: String, text: String) { helpTitle.text = title; helpText.text = text.ifEmpty { pageDescription } }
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
    /** Large text to read from across the room, such as a sign-in code. */
    fun large(message: String, identifier: String? = null) { content.addView(label(message, 34f).apply { tag = identifier; typeface = AppFont.face(true); letterSpacing = 0.08f; setPadding(0, dp(4), 0, dp(14)) }, LayoutParams(-1, -2)) }
    fun note(message: String, identifier: String? = null) { content.addView(label(message, 12f).apply { tag = identifier; setTextColor(Color.LTGRAY); setPadding(0, dp(4), 0, dp(14)) }, LayoutParams(-1, -2)) }
    /**
     * A text field. [address] fields take a web address: no autocorrect or suggestions, room for a long one, and the
     * keyboard's Go key runs [done]. The keyboard closes whenever the page changes.
     */
    fun input(title: String, value: String, hint: String, address: Boolean = false, done: (() -> Unit)? = null): EditText {
        note(title)
        val field = EditText(context).apply {
            tag = "settings-input:$title"; setText(value); this.hint = hint; setSingleLine(); setSelectAllOnFocus(true)
            setTextColor(Color.WHITE); setHintTextColor(Color.LTGRAY); textSize = 15f
            if (address) {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            }
            if (done != null) setOnEditorActionListener { _, _, _ -> hideKeyboard(); done(); true }
            filters = arrayOf(android.text.InputFilter.LengthFilter(if (address) 300 else 80))
            setOnKeyListener { _, key, event -> if (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.action == KeyEvent.ACTION_DOWN) controls[(controls.indexOf(this) + if (key == KeyEvent.KEYCODE_DPAD_UP) -1 else 1).coerceIn(controls.indices)].requestFocus(); true
            } else false }
        }
        controls.add(field); content.addView(field, LayoutParams(-1, dp(48)).apply { bottomMargin = dp(12) })
        return field
    }
    /** A QR code for [link] in the help column, whichever row has the cursor. Spare opens nothing; a phone does. */
    fun code(title: String, message: String, link: String) {
        aside.addView(label(title, 16f), LayoutParams(-1, -2))
        aside.addView(label(message, 13f).apply { setTextColor(Color.LTGRAY); setPadding(0, dp(4), 0, dp(10)) }, LayoutParams(-1, -2))
        aside.addView(android.widget.ImageView(context).apply {
            tag = "settings-qr"; contentDescription = "QR code for $link"; scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setImageDrawable(QrCode.encode(link).bitmap().toDrawable(resources).apply { isFilterBitmap = false; setAntiAlias(false) })
        }, LayoutParams(dp(160), dp(160)))
    }
    /** A short heading over a group of rows. */
    fun heading(text: String) { content.addView(label(text, 12f).apply { setTextColor(Color.LTGRAY); setPadding(dp(12), dp(8), 0, dp(4)) }, LayoutParams(-1, -2)) }
    /** A row that does something. [value] is its current state, read again after any change; [caption] is a second line. */
    fun action(title: String, help: String = "", value: () -> String = { "" }, caption: String = "", execute: () -> Unit) =
        row(title, { help }, value, caption) { execute(); sync() }
    /** A row that opens another page, showing its current choice. */
    fun link(title: String, help: String = "", caption: String = "", value: () -> String = { "" }, open: () -> Unit) =
        row(title, { help }, { value().let { if (it.isEmpty()) "›" else "$it  ›" } }, caption, execute = open)
    fun toggle(title: String, help: String = "", on: () -> Boolean, change: () -> Unit) = toggle(title, { help }, on, change)
    fun toggle(title: String, help: () -> String, on: () -> Boolean, change: () -> Unit) = row(title, help, { "" }, "", SettingsMark.Kind.SWITCH, on) { change(); sync() }
    /** One of several; the chosen one carries the filled mark. */
    fun pick(title: String, help: String = "", chosen: () -> Boolean, choose: () -> Unit) = row(title, { help }, { "" }, "", SettingsMark.Kind.RADIO, chosen) { choose(); sync() }
    private fun sync() = rows.toList().forEach { it() }
    private fun row(title: String, help: () -> String, value: () -> String, caption: String, kind: SettingsMark.Kind? = null, on: () -> Boolean = { false }, execute: () -> Unit) {
        val row = SettingsRow(context, kind)
        row.title.text = title; row.caption.text = caption; row.caption.isVisible = caption.isNotEmpty()
        row.tag = "settings-option:$title"
        fun show() {
            val state = on(); val current = value()
            row.show(current, state)
            row.contentDescription = title + when (kind) { SettingsMark.Kind.SWITCH -> if (state) ", on" else ", off"; SettingsMark.Kind.RADIO -> if (state) ", selected" else ""; null -> "" } +
                listOf(current.removeSuffix("›").trim(), caption, help()).filter { it.isNotEmpty() }.joinToString(" · ").let { if (it.isEmpty()) "" else ". $it" }
            if (row.hasFocus()) showHelp(title, help())
        }
        row.whenFocused = { showHelp(title, help()) }
        row.setOnClickListener { execute() }
        row.setOnKeyListener { _, key, event -> when (key) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) execute(); true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) focusNavigation(); true }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { if (event.action == KeyEvent.ACTION_DOWN) controls[(controls.indexOf(row) + if (key == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1).coerceIn(controls.indices)].requestFocus(); true }
            else -> false
        } }
        show(); rows.add(::show); controls.add(row)
        content.addView(row, LayoutParams(dp(ROW_DP), -2).apply { bottomMargin = dp(3) })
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
            override fun onCreateViewHolder(parent: android.view.ViewGroup, type: Int) = ChoiceHolder(SettingsRow(context, SettingsMark.Kind.SWITCH).apply {
                whenFocused = { pageHelp() }
                layoutParams = androidx.recyclerview.widget.RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = dp(3) }
            })
            override fun onBindViewHolder(holder: ChoiceHolder, position: Int) {
                val row = holder.row; row.title.text = values[position]
                fun show() { val on = checked(position); row.show("", on); row.contentDescription = values[position] + if (on) ", on" else ", off" }
                show(); row.theme(); row.setOnClickListener { choose(position); show(); sync() }
                row.setOnKeyListener { _, key, event -> when (key) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) focusNavigation(); true }
                    KeyEvent.KEYCODE_DPAD_UP -> { if (event.action == KeyEvent.ACTION_DOWN) { if (position == 0) { if (event.repeatCount == 0) controls.firstOrNull()?.requestFocus() } else focusAt(position - 1) }; true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { if (event.action == KeyEvent.ACTION_DOWN) focusAt(position + 1); true }
                    else -> false
                } }
            }
        }
        controls.add(list); content.addView(list, LayoutParams(dp(ROW_DP), dp(384)))
    }
    private class ChoiceHolder(val row: SettingsRow) : androidx.recyclerview.widget.RecyclerView.ViewHolder(row)
    fun refresh(focus: String? = null) {
        removeCallbacks(renderSelection); renderPending = false
        val restore = focus ?: content.findFocus()?.tag?.toString()?.removePrefix("settings-option:")
        navRows.values.forEach { it.background = GuideTheme.background(resources.displayMetrics.density) }
        render(selected); if (restore != null) post { if (opened) content.findViewWithTag<View>("settings-option:$restore")?.requestFocus() }
    }
    fun selectSetting(item: String) { navRows[item]?.requestFocus(); selectPage(item); focusContent() }
    fun focusNavigation() { navRows[selected]?.requestFocus() }
    fun focusContent() { if (renderPending) { removeCallbacks(renderSelection); renderPending = false; render(selected) }; val first = controls.firstOrNull(); if (first is SettingsContent) first.focusContent() else if (first?.requestFocus() != true) { contentScroll.requestFocus(); pageHelp() } }
    fun focusOption(title: String) { content.findViewWithTag<View>("settings-option:$title")?.requestFocus() }
    fun back() { if (contentScroll.hasFocus() && detailBack != null) { val action = detailBack; detailBack = null; action?.invoke() } else if (contentScroll.hasFocus()) focusNavigation() else close() }
    private companion object {
        const val ROW_DP = 384
        const val CONTENT_DP = ROW_DP + 32
    }
}

/** One setting: its name, and at the right its current choice, or On/Off with a switch, or a radio mark. */
@SuppressLint("ViewConstructor", "SetTextI18n")
class SettingsRow(context: Context, private val kind: SettingsMark.Kind?) : LinearLayout(context) {
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun text(size: Float) = TextView(context).apply { textSize = size; typeface = AppFont.face(); gravity = Gravity.CENTER_VERTICAL }
    val title = text(13f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
    val caption = text(11f).apply { visibility = GONE }
    /** Fixed width beside a switch, so On and Off never move anything. */
    private val value = text(12f).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = dp(190) }
    private val mark = kind?.let { SettingsMark(context, it) }
    var whenFocused: () -> Unit = {}
    private var on = false
    init {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; isFocusableInTouchMode = true; isClickable = true
        minimumHeight = dp(40); setPadding(dp(12), dp(5), dp(12), dp(5)); theme()
        addView(LinearLayout(context).apply { orientation = VERTICAL; addView(title); addView(caption) }, LayoutParams(0, -2, 1f))
        if (kind == SettingsMark.Kind.SWITCH) addView(value, LayoutParams(dp(34), -2).apply { marginEnd = dp(10) })
        else if (kind == null) addView(value, LayoutParams(-2, -2).apply { marginStart = dp(12) })
        mark?.let { addView(it, LayoutParams(dp(if (kind == SettingsMark.Kind.SWITCH) 38 else 20), dp(20)).apply { marginStart = dp(4) }) }
        setOnFocusChangeListener { _, focused -> colors(); if (focused) whenFocused() }
    }
    fun show(current: String, state: Boolean) {
        on = state; isSelected = state
        value.text = if (kind == SettingsMark.Kind.SWITCH) (if (state) "On" else "Off") else current
        mark?.on = state; colors()
    }
    /** The switch or radio mark says what is chosen, so a chosen row keeps the plain background. */
    fun theme() { background = GuideTheme.background(resources.displayMetrics.density, selected = Color.TRANSPARENT); colors() }
    private fun colors() {
        val ink = if (isFocused) GuideTheme.focusText else Color.WHITE
        val quiet = if (isFocused) GuideTheme.focusText else Color.LTGRAY
        title.setTextColor(ink); caption.setTextColor(quiet)
        value.setTextColor(if (kind == SettingsMark.Kind.SWITCH && on && !isFocused) GuideTheme.on else quiet)
        mark?.let { it.focused = isFocused; it.invalidate() }
    }
}

/**
 * A switch or radio mark: filled in the theme's own "on" colour when chosen, an outline when not. Under the cursor the
 * fill keeps that colour inside an outline in the row's ink, so it stands out from the row whatever the theme.
 */
@SuppressLint("ViewConstructor")
class SettingsMark(context: Context, private val kind: Kind) : View(context) {
    enum class Kind { SWITCH, RADIO }
    var on = false
    var focused = false
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    override fun onDraw(canvas: android.graphics.Canvas) {
        val density = resources.displayMetrics.density
        val line = 2 * density; val h = height.toFloat(); val w = width.toFloat()
        fun body(color: Int, style: android.graphics.Paint.Style, inset: Float) {
            paint.color = color; paint.style = style; paint.strokeWidth = line
            canvas.drawRoundRect(inset, inset, w - inset, h - inset, h / 2, h / 2, paint)
        }
        if (on) body(GuideTheme.on, android.graphics.Paint.Style.FILL, 0f)
        if (focused) body(GuideTheme.focusText, android.graphics.Paint.Style.STROKE, line / 2) else if (!on) body(OFF, android.graphics.Paint.Style.STROKE, line / 2)
        paint.style = android.graphics.Paint.Style.FILL
        paint.color = if (on) KNOB else if (focused) GuideTheme.focusText else OFF
        when {
            kind == Kind.SWITCH && on -> canvas.drawCircle(w - h / 2, h / 2, h / 2 - 4 * density, paint)
            kind == Kind.SWITCH -> canvas.drawCircle(h / 2, h / 2, h / 2 - 6 * density, paint)
            on -> canvas.drawCircle(w / 2, h / 2, h / 2 - 6 * density, paint)
        }
    }
    companion object {
        const val OFF = 0xFFA0A7B0.toInt()
        const val KNOB = 0xFF0B1018.toInt()
    }
}
