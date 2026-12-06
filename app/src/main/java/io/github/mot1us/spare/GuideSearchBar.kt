package io.github.mot1us.spare

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged

/** Search belongs to the guide. Speech capture uses the configured system service without leaving this UI. */
@SuppressLint("ViewConstructor") // Constructed with callbacks in code; never inflated from XML.
class GuideSearchBar(
    context: Context,
    makeButton: (String, () -> Unit) -> Button,
    onChanged: () -> Unit,
    onVoice: () -> Unit,
    private val onTyping: () -> Unit,
    onResults: () -> Unit,
    onClose: () -> Unit,
) : LinearLayout(context) {
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private val keyboard get() = context.getSystemService(InputMethodManager::class.java)
    val input = EditText(context).apply {
        tag = "guide-search-input"; hint = "Search channels, movies, series and episodes"; contentDescription = "Search playlist"
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        setSingleLine(true); textSize = 14f; filters = arrayOf(InputFilter.LengthFilter(128))
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        showSoftInputOnFocus = false
        setOnClickListener { openKeyboard() }
        setOnEditorActionListener { _, action, event ->
            if (action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_DONE || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                hideKeyboard(); onResults(); true
            } else false
        }
        doAfterTextChanged { message(""); onChanged() }
    }
    val voice = makeButton("Voice", onVoice).apply { tag = "guide-search-voice"; contentDescription = "Search by voice" }
    private val clear = makeButton("Clear") { onTyping(); message(""); input.setText(""); input.requestFocus() }.apply { tag = "guide-search-clear" }
    internal var retryServer: () -> Unit = {}
    private val retry = makeButton("Retry") { onTyping(); message(""); retryServer() }.apply {
        tag = "search-retry"; contentDescription = "Retry media server search"; visibility = GONE
    }
    internal val controls = listOf(input, voice, clear, retry)
    internal var direction: ((Int, Int) -> Unit)? = null
    private fun status(name: String) = TextView(context).apply {
        tag = name; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL; includeFontPadding = false
        textSize = 11f; setTextColor(Color.LTGRAY); visibility = INVISIBLE
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val hint = status("guide-search-hint")
    private val notice = status("search-notice")
    init {
        orientation = VERTICAL; tag = "guide-search"; visibility = View.GONE
        setPadding(dp(160), dp(2), 0, dp(6))
        val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(input, LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(12) })
        row.addView(voice, LayoutParams(-2, dp(38)).apply { marginEnd = dp(8) })
        row.addView(clear, LayoutParams(-2, dp(38)))
        row.addView(retry, LayoutParams(-2, dp(38)).apply { marginStart = dp(8) })
        addView(row)
        // Speech temporarily takes the same line as search guidance. The grid stays still.
        addView(FrameLayout(context).apply {
            addView(notice, FrameLayout.LayoutParams(-1, -1))
            addView(hint, FrameLayout.LayoutParams(-1, -1))
        }, LayoutParams(-1, dp(22)))
        for (i in 0 until row.childCount) row.getChildAt(i).setOnKeyListener { view, code, event ->
            when {
                view === input && code == KeyEvent.KEYCODE_DPAD_CENTER -> { if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) openKeyboard(); true }
                direction != null && code in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.action == KeyEvent.ACTION_DOWN) direction?.invoke(i, code)
                    true
                }
                code == KeyEvent.KEYCODE_DPAD_DOWN -> { if (event.action == KeyEvent.ACTION_DOWN) { hideKeyboard(); onResults() }; true }
                else -> false
            }
        }
        message("")
        appearance()
    }
    internal fun appearance() {
        val density = resources.displayMetrics.density
        val accent = GuideTheme.current.accent
        input.background = FocusFade().apply {
            addState(intArrayOf(android.R.attr.state_focused), LibraryStyle.surface(density, 0xFF202B3B.toInt()).apply {
                setStroke(dp(2), accent)
            })
            addState(intArrayOf(), LibraryStyle.surface(density, 0xDD17212E.toInt()))
        }
        input.setTextColor(Color.WHITE); input.setHintTextColor(0xFFBDC8D6.toInt())
        input.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0)
        input.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
        input.compoundDrawablePadding = dp(10)
        input.setPadding(dp(14), 0, dp(14), 0)
        LibraryStyle.control(voice, overlay = true)
        LibraryStyle.control(clear, overlay = true)
        LibraryStyle.control(retry, overlay = true)
    }
    fun query() = input.text.toString().trim().take(128)
    fun setQuery(value: String) { if (input.text.toString() != value) { input.setText(value); input.setSelection(input.length()) } }
    fun message(value: String) {
        if (hint.text != value) hint.text = value
        hint.visibility = if (value.isBlank()) INVISIBLE else VISIBLE
        updateNotice()
    }
    internal fun guidance(value: String, canRetry: Boolean) {
        if (notice.text != value) notice.text = value
        updateNotice()
        if (!canRetry && retry.hasFocus()) input.requestFocus()
        retry.visibility = if (canRetry) VISIBLE else GONE
    }
    private fun updateNotice() {
        notice.visibility = if (hint.visibility != VISIBLE && notice.text.isNotBlank()) VISIBLE else INVISIBLE
    }
    fun hideKeyboard() { keyboard.hideSoftInputFromWindow(input.windowToken, 0) }
    private fun openKeyboard() {
        onTyping()
        message("")
        input.setSelection(input.length())
        keyboard.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
    }
}
