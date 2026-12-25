package app.diandu

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.util.concurrent.Executors

class ReaderService : AccessibilityService() {

    companion object {
        const val TAG = "DianDu"
        private const val AUTO_RESCAN_DEBOUNCE_MS = 500L
        private const val APP_SWITCH_CHECK_DELAY_MS = 250L
        private const val MESSAGE_DURATION_MS = 2000L
        private val ENTRY_PREFERENCE = compareBy<DictEntry>(
            { it.pinyin.firstOrNull()?.isUpperCase() == true },
            { -it.defs.size },
        )
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val translateExecutor = Executors.newSingleThreadExecutor()
    private lateinit var wm: WindowManager
    private lateinit var speaker: Speaker
    @Volatile private var hanViet: HanViet? = null

    private var floatingButton: View? = null
    private var buttonParams: WindowManager.LayoutParams? = null

    private var overlay: FrameLayout? = null
    private var highlightView: HighlightView? = null
    private var panelView: LinearLayout? = null
    private var defsScrollView: BoundedScrollView? = null
    private var panelAtTop = false
    private var tvWord: TextView? = null
    private var tvDefs: TextView? = null
    private var btnSentence: TextView? = null
    private var lastHighlightRects: List<RectF> = emptyList()

    private var messageView: View? = null
    private val hideMessageRunnable = Runnable { hideMessage() }

    private var snapshot: ScreenSnapshot? = null
    private var scannedPackage: String? = null
    private var selection: CharRef? = null
    private var currentMatch: WordMatch? = null
    private var sentenceMode = false
    private var translateToken = 0

    // Must stay a field: SharedPreferences only holds listeners weakly.
    private val prefListener =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == Prefs.KEY_OVERLAY_ENABLED) applyOverlayEnabled()
        }

    override fun onServiceConnected() {
        Log.i(TAG, "service connected")
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        speaker = Speaker(this)
        executor.execute {
            loadDict(Prefs.defLang(this))
            runCatching { hanViet = HanViet.get(this) }
                .onFailure { Log.e(TAG, "hanviet load failed", it) }
        }
        showFloatingButton()
        Prefs.registerListener(this, prefListener)
        DictionaryActivity.onVisibilityChanged = ::applyOverlayEnabled
        applyOverlayEnabled()
    }

    /** The in-app toggle: hiding the overlay leaves reading mode and hides
     *  the bubble without touching the accessibility service itself. */
    private fun applyOverlayEnabled() {
        val enabled = bubbleAllowed()
        Log.i(TAG, "overlay enabled: $enabled")
        if (!enabled && overlay != null) exitReadingMode()
        setButtonVisible(enabled)
    }

    private fun bubbleAllowed() = Prefs.overlayEnabled(this) && !DictionaryActivity.isVisible

    private fun loadDict(lang: String) {
        try {
            val d = Dictionary.activate(this, lang)
            Log.i(TAG, "dictionary '$lang' ready: ${d.entryCount} entries")
        } catch (t: Throwable) {
            Log.e(TAG, "dictionary '$lang' load failed", t)
        }
    }

    /** The dictionary for the enabled definition language. If it isn't open
     *  yet (first use, or the user just switched languages), kicks off a
     *  background build/open and returns null. English stands alone (other
     *  languages are closed); German keeps English open as its fallback. */
    private fun currentDict(): Dictionary? {
        val lang = Prefs.defLang(this)
        val d = Dictionary.loaded(lang)
        if (d != null) {
            if (lang == Dictionary.LANG_EN) {
                Dictionary.releaseOthers(lang)
            }
            return d
        }
        val pct = Dictionary.buildProgress
        toast(if (pct >= 0) getString(R.string.status_dict_building, pct)
              else getString(R.string.status_dict_loading))
        executor.execute { loadDict(lang) }
        return null
    }

    private val handler = Handler(Looper.getMainLooper())
    private val autoRescanRunnable = Runnable { autoRescan() }
    private val appSwitchCheck = Runnable {
        // Reading mode belongs to the app it scanned; when the foreground
        // app changes (app closed, home pressed, switched away), leave it.
        val scanned = scannedPackage
        val active = rootInActiveWindow?.packageName?.toString()
        if (overlay != null && scanned != null && active != null &&
            active != scanned && active != packageName) {
            Log.i(TAG, "foreground app changed $scanned -> $active, exiting reading mode")
            exitReadingMode()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (overlay == null || event == null) return
        if (event.packageName == packageName) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            handler.removeCallbacks(appSwitchCheck)
            handler.postDelayed(appSwitchCheck, APP_SWITCH_CHECK_DELAY_MS)
        }
        // While reading mode is up, the app underneath may still change on
        // its own (incoming messages, animations, live content). Debounce the
        // change events and re-scan so tap targets stay in sync. Only the
        // scanned app's own events count: the status bar (clock ticks!) and
        // other system windows churn constantly without moving its text.
        if (!Prefs.autoRescan(this)) return
        if (event.packageName?.toString() != scannedPackage) return
        handler.removeCallbacks(autoRescanRunnable)
        handler.postDelayed(autoRescanRunnable, AUTO_RESCAN_DEBOUNCE_MS)
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        DictionaryActivity.onVisibilityChanged = null
        Prefs.unregisterListener(this, prefListener)
        handler.removeCallbacks(autoRescanRunnable)
        handler.removeCallbacks(appSwitchCheck)
        hideMessage()
        removeOverlay()
        floatingButton?.let { runCatching { wm.removeView(it) } }
        floatingButton = null
        if (::speaker.isInitialized) speaker.shutdown()
        translateExecutor.shutdownNow()
        executor.shutdown()
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (overlay != null) {
            // Screen geometry changed; stale rectangles would mislead.
            exitReadingMode()
        }
    }

    // ---------------------------------------------------------------- button

    private fun showFloatingButton() {
        if (floatingButton != null) return
        val size = dp(52)
        val button = TextView(this).apply {
            text = "讀"
            setTextColor(0x33FFFFFF)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(2), 0x80000000.toInt())
            }
        }
        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = resources.displayMetrics.heightPixels / 3
        }

        val slop = dp(8)
        var downX = 0f; var downY = 0f
        var startX = 0; var startY = 0
        var moved = false
        button.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = params.x; startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX; val dy = ev.rawY - downY
                    if (moved || Math.abs(dx) > slop || Math.abs(dy) > slop) {
                        if (!moved) Log.i(TAG, "drag started, dx=$dx dy=$dy")
                        moved = true
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        runCatching { wm.updateViewLayout(v, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    // Judge the click by DOWN→UP distance rather than a flag
                    // accumulated over MOVE events: some devices deliver
                    // spurious MOVEs that would otherwise swallow the tap.
                    val dist = Math.max(Math.abs(ev.rawX - downX), Math.abs(ev.rawY - downY))
                    Log.i(TAG, "button up, moved=$moved dist=$dist")
                    if (dist <= slop) {
                        if (overlay == null) enterReadingMode() else exitReadingMode()
                    }
                    true
                }
                else -> false
            }
        }

        runCatching { wm.addView(button, params) }.onSuccess {
            floatingButton = button
            buttonParams = params
        }
    }

    private fun setButtonVisible(visible: Boolean) {
        floatingButton?.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /** In reading mode the bubble becomes a draggable ✕ that exits. */
    private fun setButtonReading(reading: Boolean) {
        (floatingButton as? TextView)?.text = if (reading) "✕" else "讀"
    }

    /** Windows of the same type stack by add order; re-add the button so it
     *  stays tappable above the fullscreen reading overlay. */
    private fun raiseButton() {
        val b = floatingButton ?: return
        val p = buttonParams ?: return
        runCatching { wm.removeView(b); wm.addView(b, p) }
    }

    // ---------------------------------------------------------- reading mode

    private fun enterReadingMode() {
        if (currentDict() == null) return
        val snap = ScreenScanner.scan(this)
        Log.i(TAG, "scan: ${snap.runs.size} runs, ${snap.order.size} tappable chars")
        if (snap.order.isEmpty()) {
            toast(getString(R.string.toast_no_text))
            return
        }
        snapshot = snap
        scannedPackage = rootInActiveWindow?.packageName?.toString()
        selection = null
        currentMatch = null
        if (overlay == null) buildOverlay()
        // No panel until a word is selected — nothing occludes the text. The
        // bubble morphs into a draggable ✕ raised above the overlay.
        panelView?.visibility = View.GONE
        highlightView?.rects = emptyList()
        setButtonReading(true)
        raiseButton()
        toast(getString(R.string.hint_tap))
    }

    private fun exitReadingMode() {
        handler.removeCallbacks(autoRescanRunnable)
        handler.removeCallbacks(appSwitchCheck)
        translateToken++
        if (::speaker.isInitialized) speaker.stop()
        removeOverlay()
        snapshot = null
        scannedPackage = null
        selection = null
        currentMatch = null
        sentenceMode = false
        setButtonReading(false)
        setButtonVisible(bubbleAllowed())
    }

    private fun autoRescan() {
        if (overlay == null) return
        val prevSel = selection
        val prevMatch = currentMatch
        val prevRunText = prevSel?.let { snapshot?.runs?.getOrNull(it.run)?.text }
        val prevRect = prevSel?.let { snapshot?.runs?.getOrNull(it.run)?.rects?.getOrNull(it.index) }
        val snap = ScreenScanner.scan(this)
        Log.i(TAG, "auto-rescan: ${snap.runs.size} runs, ${snap.order.size} tappable chars")
        snapshot = snap
        // Re-select the same character if its text run still exists on screen;
        // several runs can share the same text (duplicate title views), so
        // prefer the one closest to where the selection was. The match (incl.
        // any manual ⊖⊕ adjustment) carries over since the text is identical.
        if (prevSel != null && prevRunText != null && prevMatch != null) {
            val best = snap.runs.withIndex()
                .filter { it.value.text == prevRunText }
                .minByOrNull { (_, run) ->
                    val r = run.rects.getOrNull(prevSel.index) ?: return@minByOrNull Float.MAX_VALUE
                    val old = prevRect ?: return@minByOrNull 0f
                    val dx = r.centerX() - old.centerX()
                    val dy = r.centerY() - old.centerY()
                    dx * dx + dy * dy
                }
            if (best != null) {
                selection = CharRef(best.index, prevSel.index)
                applyMatch(best.value, prevMatch)
                return
            }
        }
        selection = null
        highlightView?.rects = emptyList()
    }

    private fun removeOverlay() {
        overlay?.let { runCatching { wm.removeView(it) } }
        overlay = null
        highlightView = null
        panelView = null
        defsScrollView = null
        panelAtTop = false
        tvWord = null
        tvDefs = null
        btnSentence = null
        lastHighlightRects = emptyList()
    }

    // ------------------------------------------------------------ overlay UI

    private fun buildOverlay() {
        val root = object : FrameLayout(this) {
            var downX = 0f; var downY = 0f
            var dragAnchor: CharRef? = null
            var dragEndIndex: Int = -1
            var dragging = false
            private var backCallback: OnBackInvokedCallback? = null

            init {
                isFocusable = true
                isFocusableInTouchMode = true
            }

            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                requestFocus()
                if (Build.VERSION.SDK_INT >= 33) {
                    val cb = OnBackInvokedCallback { exitReadingMode() }
                    backCallback = cb
                    findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                        OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb
                    )
                }
            }

            override fun onDetachedFromWindow() {
                if (Build.VERSION.SDK_INT >= 33) {
                    backCallback?.let { cb ->
                        findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(cb)
                    }
                    backCallback = null
                }
                super.onDetachedFromWindow()
            }

            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                        exitReadingMode()
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                val dragSlop = dp(12).toFloat()
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.rawX; downY = ev.rawY
                        dragging = false
                        dragAnchor = snapshot?.hitTest(downX, downY, dp(20).toFloat())
                        dragEndIndex = dragAnchor?.index ?: -1
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val snap = snapshot ?: return true
                        val dist = maxOf(Math.abs(ev.rawX - downX), Math.abs(ev.rawY - downY))
                        if (!dragging && dist >= dragSlop) {
                            if (dragAnchor == null) {
                                dragAnchor = snap.hitTest(ev.rawX, ev.rawY, dp(24).toFloat())
                                dragEndIndex = dragAnchor?.index ?: -1
                            }
                            if (dragAnchor != null) {
                                dragging = true
                                // Hide the floating ✕ while highlighting so it doesn't distract.
                                setButtonVisible(false)
                            }
                        }
                        val anchor = dragAnchor ?: return true
                        if (dragging) {
                            val idx = snap.nearestCharInRun(anchor.run, ev.rawX, ev.rawY, dp(72).toFloat())
                            if (idx != null && idx != dragEndIndex) {
                                dragEndIndex = idx
                                val run = snap.runs[anchor.run]
                                val lo = minOf(anchor.index, idx)
                                val hi = maxOf(anchor.index, idx)
                                highlightView?.rects = mergeLineRects(
                                    (lo..hi).mapNotNull { run.rects.getOrNull(it) }
                                )
                                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        val anchor = dragAnchor
                        val wasDragging = dragging
                        val endIdx = dragEndIndex
                        dragging = false
                        dragAnchor = null
                        dragEndIndex = -1

                        if (wasDragging && anchor != null && endIdx >= 0) {
                            val lo = minOf(anchor.index, endIdx)
                            val hi = maxOf(anchor.index, endIdx)
                            if (lo == hi) {
                                select(anchor)
                            } else {
                                selectRange(anchor.run, lo, hi)
                            }
                        } else if (Math.abs(ev.rawX - downX) < dragSlop && Math.abs(ev.rawY - downY) < dragSlop) {
                            onScreenTapped(ev.rawX, ev.rawY)
                        }
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        dragging = false
                        dragAnchor = null
                        dragEndIndex = -1
                        restoreHighlight()
                    }
                }
                return true
            }
        }

        val highlight = HighlightView(this)
        root.addView(highlight, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // ---- compact definition panel
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xF5222222.toInt())
                setStroke(dp(1), 0x33FFFFFF)
            }
            setPadding(dp(14), dp(10), dp(14), dp(6))
            elevation = dp(8).toFloat()
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val word = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 26f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            // The headword doubles as the copy button.
            setOnClickListener { copySelection() }
        }
        headerRow.addView(word, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
        ))

        fun headerPill(label: String, bgColor: Int, onClick: () -> Unit) = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            minHeight = dp(36)
            minWidth = dp(36)
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(0x55, 0xFF, 0xFF, 0xFF)),
                GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(bgColor)
                },
                GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(Color.WHITE)
                }
            )
            isClickable = true
            setOnClickListener { onClick() }
        }

        val speakBtn = headerPill("🔊", 0x33FFFFFF) { speakSelection() }.apply {
            textSize = 16f
        }
        headerRow.addView(speakBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(6) })

        val sentenceBtn = headerPill(getString(R.string.btn_sentence), 0x4D2E7D32) {
            toggleSentenceMode()
        }
        headerRow.addView(sentenceBtn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(6) })

        panel.addView(headerRow)

        val defs = TextView(this).apply {
            setTextColor(0xFFDDDDDD.toInt())
            textSize = 14.5f
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        val scroll = BoundedScrollView(this).apply {
            maxHeightPx = resources.displayMetrics.heightPixels / 3
            isVerticalScrollBarEnabled = true
            addView(defs)
        }
        panel.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(4) })

        // ---- compact single-row navigation bar (includes dictionary shortcut)
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun navButton(label: String, onClick: () -> Unit) = TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            minHeight = dp(40)
            background = RippleDrawable(
                ColorStateList.valueOf(Color.argb(0x50, 0xFF, 0xFF, 0xFF)),
                null,
                GradientDrawable().apply {
                    setColor(Color.WHITE)
                    cornerRadius = dp(8).toFloat()
                }
            )
            isClickable = true
            setOnClickListener { onClick() }
        }
        nav.addView(navButton("◀") { step(-1) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        nav.addView(navButton("⊖") { adjustSelection(-1) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        nav.addView(navButton("⊕") { adjustSelection(+1) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        nav.addView(navButton("▶") { step(+1) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        nav.addView(navButton("📖") {
            val selected = currentMatch?.word ?: return@navButton
            exitReadingMode()
            startActivity(Intent(this, DictionaryActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(DictionaryActivity.EXTRA_WORD, selected))
        }.apply { contentDescription = "Open in dictionary" },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        nav.addView(navButton("✕") { exitReadingMode() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        panel.addView(nav, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(2) })

        panel.visibility = View.GONE
        root.addView(panel, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ).apply { leftMargin = dp(10); rightMargin = dp(10); bottomMargin = dp(10) })

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        runCatching { wm.addView(root, params) }.onSuccess {
            overlay = root
            highlightView = highlight
            panelView = panel
            defsScrollView = scroll
            panelAtTop = false
            tvWord = word
            tvDefs = defs
            btnSentence = sentenceBtn
        }
    }

    private fun speakSelection() {
        val text = currentMatch?.word ?: return
        speaker.speak(text, traditional = Prefs.traditional(this)) { err ->
            handler.post { toast(err) }
        }
    }

    private fun toggleSentenceMode() {
        val snap = snapshot ?: return
        val sel = selection ?: return
        val run = snap.runs.getOrNull(sel.run) ?: return
        if (sentenceMode) {
            sentenceMode = false
            select(sel)
            return
        }
        val span = extractSentenceSpan(run.text, sel.index)
        if (span.isEmpty()) return
        sentenceMode = true
        val phrase = run.text.substring(span.first, span.last + 1)
        applyMatch(run, WordMatch(phrase, span.first, phrase.length, emptyList()))
    }

    private fun copySelection() {
        val word = currentMatch?.word ?: run {
            toast(getString(R.string.hint_headword_copies))
            return
        }
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("DianDu", word))
        // Android 13+ shows its own clipboard confirmation too, but that one
        // is layered below accessibility overlays and hides behind our panel,
        // so always show our own bubble in front.
        toast(getString(R.string.toast_copied, word))
    }

    // ------------------------------------------------------------- selection

    private fun onScreenTapped(x: Float, y: Float) {
        val snap = snapshot ?: return
        val ref = snap.hitTest(x, y, dp(16).toFloat())
        if (ref == null) {
            if (panelView?.visibility == View.VISIBLE) clearSelection()
            return
        }
        select(ref)
    }

    /** Hides the current translation card and clears the highlight while
     *  staying in reading mode (bringing back the floating ✕ bubble). */
    private fun clearSelection() {
        translateToken++
        if (::speaker.isInitialized) speaker.stop()
        selection = null
        currentMatch = null
        sentenceMode = false
        lastHighlightRects = emptyList()
        highlightView?.rects = emptyList()
        panelView?.visibility = View.GONE
        setButtonVisible(true)
        raiseButton()
    }

    private fun step(delta: Int) {
        val snap = snapshot ?: return
        if (snap.order.isEmpty()) return
        val ref = stepTarget(snap.order, selection, currentMatch, delta) ?: return
        select(ref, startsHere = delta > 0)
    }

    private fun select(ref: CharRef, startsHere: Boolean = false) {
        val snap = snapshot ?: return
        val d = currentDict() ?: return
        sentenceMode = false
        selection = ref
        val run = snap.runs[ref.run]
        val match = d.matchAt(run.text, ref.index, startsHere) ?: return
        applyMatch(run, match)
    }

    /** Selects an explicit dragged span [startInclusive]..[endInclusive] in [runIndex]. */
    private fun selectRange(runIndex: Int, startInclusive: Int, endInclusive: Int) {
        val snap = snapshot ?: return
        val d = currentDict() ?: return
        val run = snap.runs.getOrNull(runIndex) ?: return
        val lo = startInclusive.coerceIn(0, run.text.lastIndex)
        val hi = endInclusive.coerceIn(lo, run.text.lastIndex)
        val phrase = run.text.substring(lo, hi + 1)
        if (!Dictionary.hasChinese(phrase)) {
            restoreHighlight()
            return
        }
        sentenceMode = false
        selection = CharRef(runIndex, lo)
        val entries = d.lookup(phrase)
        applyMatch(run, WordMatch(phrase, lo, phrase.length, entries))
    }

    private fun restoreHighlight() {
        val snap = snapshot
        val sel = selection
        val match = currentMatch
        if (snap != null && sel != null && match != null) {
            val run = snap.runs.getOrNull(sel.run)
            if (run != null) {
                highlightView?.rects = mergeLineRects(
                    (match.start until match.start + match.length).mapNotNull { run.rects.getOrNull(it) }
                )
                return
            }
        }
        highlightView?.rects = emptyList()
    }

    /** Grow (⊕) or shrink (⊖) the selection by one character at its right
     *  edge; the start stays anchored. Growing extends smoothly across phrases. */
    private fun adjustSelection(delta: Int) {
        val snap = snapshot ?: return
        val d = currentDict() ?: return
        val sel = selection ?: return
        val match = currentMatch ?: return
        val run = snap.runs.getOrNull(sel.run) ?: return
        sentenceMode = false
        val newLen = match.length + delta
        if (newLen < 1) return
        val end = match.start + newLen
        if (end > run.text.length) return
        val word = run.text.substring(match.start, end)
        applyMatch(run, WordMatch(word, match.start, newLen, d.lookup(word)))
    }

    private fun applyMatch(run: TextRun, match: WordMatch) {
        currentMatch = match
        btnSentence?.text = getString(
            if (sentenceMode) R.string.btn_word_mode else R.string.btn_sentence
        )

        val rects = mergeLineRects(
            (match.start until match.start + match.length).mapNotNull { run.rects.getOrNull(it) })
        lastHighlightRects = rects
        highlightView?.rects = rects

        // Pre-dock and cap the scroll area before measuring so the panel never
        // covers the highlighted text even when showing VI + EN + Hán-Việt.
        panelView?.let { panel ->
            panel.visibility = View.VISIBLE
            dockPanelAwayFrom(rects)
        }
        renderMatch(match)

        // With a selection on screen the panel takes over from the ✕ bubble.
        setButtonVisible(false)
        panelView?.post { dockPanelAwayFrom(rects) }
    }

    /**
     * Docks the panel on whichever side of the highlighted text has more
     * unobstructed room and dynamically caps the scrollable body height so
     * multi-language cards (Hán-Việt + VI + EN) never overlap the selection.
     */
    private fun dockPanelAwayFrom(rects: List<RectF>) {
        val panel = panelView ?: return
        val root = overlay ?: return
        val scroll = defsScrollView ?: return
        if (rects.isEmpty() || root.height == 0) return

        val sel = RectF(rects[0])
        for (r in rects) sel.union(r)

        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        val rootTop = loc[1].toFloat()
        val rootBottom = rootTop + root.height
        @Suppress("DEPRECATION")
        val topInset = root.rootWindowInsets?.systemWindowInsetTop ?: 0
        @Suppress("DEPRECATION")
        val bottomInset = root.rootWindowInsets?.systemWindowInsetBottom ?: 0

        val gap = dp(12).toFloat()
        val margin = dp(10).toFloat()
        val spaceBelow = (rootBottom - bottomInset - margin) - (sel.bottom + gap)
        val spaceAbove = (sel.top - gap) - (rootTop + topInset + margin)

        // Approximate non-scroll chrome inside the panel (header + nav + padding).
        val chrome = if (panel.height > 0 && scroll.height > 0) {
            (panel.height - scroll.height).coerceAtLeast(dp(96))
        } else {
            dp(110)
        }

        // Prefer bottom when it fits comfortably (>= 260dp total), otherwise pick
        // whichever side gives more unobstructed vertical space.
        val wantTop = spaceBelow < dp(260) && spaceAbove > spaceBelow
        val availableTotal = (if (wantTop) spaceAbove else spaceBelow).toInt()
        val defaultCap = (root.height * 34) / 100
        val newScrollCap = (availableTotal - chrome).coerceIn(dp(96), defaultCap)

        if (scroll.maxHeightPx != newScrollCap) {
            scroll.maxHeightPx = newScrollCap
            scroll.requestLayout()
        }

        val lp = panel.layoutParams as FrameLayout.LayoutParams
        val targetGravity = if (wantTop) Gravity.TOP else Gravity.BOTTOM
        val targetTop = if (wantTop) topInset + dp(8) else 0
        val targetBottom = if (wantTop) 0 else bottomInset + dp(10)
        if (panelAtTop != wantTop || lp.gravity != targetGravity ||
            lp.topMargin != targetTop || lp.bottomMargin != targetBottom
        ) {
            panelAtTop = wantTop
            lp.gravity = targetGravity
            lp.topMargin = targetTop
            lp.bottomMargin = targetBottom
            panel.layoutParams = lp
        }
    }

    private fun appendLangTag(sb: SpannableStringBuilder, tag: String) {
        val color = when (tag) {
            "VI" -> 0xFF8CE0A8.toInt()
            "EN" -> 0xFF81D4FA.toInt()
            "DE" -> 0xFFCE93D8.toInt()
            else -> 0xFFB0BEC5.toInt()
        }
        val s = sb.length
        sb.append(tag).append("  ")
        sb.setSpan(ForegroundColorSpan(color), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(StyleSpan(Typeface.BOLD), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sb.setSpan(RelativeSizeSpan(0.88f), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun renderMatch(match: WordMatch) {
        val word = tvWord ?: return
        val defs = tvDefs ?: return
        translateToken++

        val entries = match.entries
        if (sentenceMode || (entries.isEmpty() && match.length >= 2)) {
            renderPhraseWithTranslation(match)
            return
        }
        if (entries.isEmpty()) {
            word.textSize = 26f
            word.text = match.word
            val hv = if (Prefs.showHanViet(this)) hanViet?.reading(match.word, null) else null
            defs.text = if (!hv.isNullOrBlank()) {
                "${getString(R.string.hanviet_prefix, hv)}\n${getString(R.string.no_entry)}"
            } else {
                getString(R.string.no_entry)
            }
            return
        }

        word.textSize = if (match.length > 6) 20f else 26f
        val trad = Prefs.traditional(this)
        val showHv = Prefs.showHanViet(this)
        val hvEngine = if (showHv) hanViet else null
        fun formOf(e: DictEntry) = if (trad) e.trad else e.simp

        // Headword in the preferred script, characters colored by the tones
        // of the first entry.
        val mainEntry = preferredEntry(entries) ?: entries[0]
        val primary = formOf(mainEntry)
        val firstSyllables = Prefs.renderPhonetic(this, mainEntry.pinyin)
        val head = SpannableStringBuilder(primary)
        if (firstSyllables.size == primary.length) {
            for (i in firstSyllables.indices) {
                head.setSpan(ForegroundColorSpan(toneColor(firstSyllables[i].tone)),
                    i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        word.text = head

        // Group bilingual entries by (form, pinyin) so Pinyin & Hán-Việt appear
        // ONCE per reading with compact VI / EN lines underneath.
        val grouped = groupEntriesByReading(entries, trad)
        val compactMultiLang = grouped.any { it.sections.size > 1 }
        val sb = SpannableStringBuilder()
        for ((n, g) in grouped.withIndex()) {
            if (n > 0) sb.append("\n\n")
            if (g.form != primary) {
                val s = sb.length
                sb.append(g.form).append("  ")
                sb.setSpan(ForegroundColorSpan(Color.WHITE), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(StyleSpan(Typeface.BOLD), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(RelativeSizeSpan(1.08f), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            val pStart = sb.length
            for ((i, syl) in Prefs.renderPhonetic(this, g.pinyin).withIndex()) {
                if (i > 0) sb.append(" ")
                val s = sb.length
                sb.append(syl.text)
                sb.setSpan(ForegroundColorSpan(toneColor(syl.tone)), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            sb.setSpan(StyleSpan(Typeface.BOLD), pStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(1.08f), pStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            hvEngine?.reading(g.simp, g.pinyin, tradWord = g.trad)?.let { hv ->
                sb.append("  ·  ")
                val hs = sb.length
                sb.append(getString(R.string.hanviet_prefix, hv))
                sb.setSpan(ForegroundColorSpan(0xFFFFCA62.toInt()), hs, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(StyleSpan(Typeface.BOLD), hs, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            for ((langTag, glosses) in g.sections) {
                if (compactMultiLang && langTag != null) {
                    // Compact single-line-per-language format so VI + EN fit together cleanly.
                    sb.append("\n")
                    appendLangTag(sb, langTag)
                    sb.append(glosses.joinToString("; "))
                } else {
                    if (langTag != null) {
                        sb.append("\n")
                        appendLangTag(sb, langTag)
                        sb.append(glosses.joinToString("; "))
                    } else {
                        for ((i, def) in glosses.withIndex()) {
                            sb.append("\n")
                            val s = sb.length
                            sb.append("${i + 1}. ")
                            sb.setSpan(ForegroundColorSpan(0xFF777777.toInt()), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            sb.append(def)
                        }
                    }
                }
            }
        }
        defs.text = sb
        defsScrollView?.scrollTo(0, 0)
    }

    /** Phrase / full-sentence view: shows compact online translation (both VI
     *  and EN in bilingual mode), segmented tone-colored Pinyin, Hán-Việt, and
     *  a clean word-by-word breakdown below. */
    private fun renderPhraseWithTranslation(match: WordMatch) {
        val word = tvWord ?: return
        val defs = tvDefs ?: return
        val d = currentDict() ?: return

        val phrase = match.word
        word.textSize = when {
            phrase.length > 18 -> 17f
            phrase.length > 8 -> 20f
            else -> 24f
        }

        val defLang = Prefs.defLang(this)
        val dualViEn = defLang == Dictionary.LANG_VI_EN
        val segWords = sentenceWords(phrase, 8, d::lookup)
        val showHv = Prefs.showHanViet(this)
        val hvEngine = if (showHv) hanViet else null

        // Colorize the phrase characters using the segmented word readings.
        val head = SpannableStringBuilder(phrase)
        var searchFrom = 0
        val allSyllables = ArrayList<Pinyin.Syllable>()
        for (sw in segWords) {
            val best = preferredEntry(sw.entries)
            val syls = if (best != null) Prefs.renderPhonetic(this, best.pinyin)
            else sw.text.map { Pinyin.Syllable("?", 0) }
            allSyllables.addAll(syls)
            val pos = phrase.indexOf(sw.text, searchFrom)
            if (pos >= 0) {
                if (syls.size == sw.text.length) {
                    for (i in syls.indices) {
                        head.setSpan(
                            ForegroundColorSpan(toneColor(syls[i].tone)),
                            pos + i, pos + i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                        )
                    }
                }
                searchFrom = pos + sw.text.length
            }
        }
        word.text = head

        val primaryTarget = OnlineTranslator.targetLangFor(defLang)
        val cachedPrimary = OnlineTranslator.cached(phrase, primaryTarget)
        val cachedEn = if (dualViEn) OnlineTranslator.cached(phrase, "en") else null

        fun buildBody(
            primaryTrans: String?,
            enTrans: String?,
            isLoading: Boolean,
            isError: Boolean,
        ): SpannableStringBuilder {
            val sb = SpannableStringBuilder()

            // 1. Full phrase translation(s) compactly at the top
            when {
                !primaryTrans.isNullOrBlank() -> {
                    if (dualViEn) appendLangTag(sb, "VI")
                    val ts = sb.length
                    sb.append(primaryTrans)
                    sb.setSpan(ForegroundColorSpan(0xFF8CE0A8.toInt()), ts, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(StyleSpan(Typeface.BOLD), ts, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(RelativeSizeSpan(1.06f), ts, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    if (dualViEn && !enTrans.isNullOrBlank()) {
                        sb.append("\n")
                        appendLangTag(sb, "EN")
                        val es = sb.length
                        sb.append(enTrans)
                        sb.setSpan(ForegroundColorSpan(0xFF81D4FA.toInt()), es, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
                isLoading -> {
                    val ts = sb.length
                    sb.append(getString(R.string.translating_phrase))
                    sb.setSpan(ForegroundColorSpan(0xFF9E9E9E.toInt()), ts, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                isError -> {
                    val ts = sb.length
                    sb.append(getString(R.string.translate_failed))
                    sb.setSpan(ForegroundColorSpan(0xFFE57373.toInt()), ts, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }

            // 2. Compact Pinyin + Hán-Việt block (single newline spacing)
            if (allSyllables.isNotEmpty()) {
                sb.append("\n")
                val pStart = sb.length
                for ((i, syl) in allSyllables.withIndex()) {
                    if (i > 0) sb.append(" ")
                    val s = sb.length
                    sb.append(syl.text)
                    sb.setSpan(ForegroundColorSpan(toneColor(syl.tone)), s, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                sb.setSpan(StyleSpan(Typeface.BOLD), pStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            hvEngine?.readingForWords(segWords)?.let { hv ->
                sb.append("\n")
                val hs = sb.length
                sb.append(getString(R.string.hanviet_prefix, hv))
                sb.setSpan(ForegroundColorSpan(0xFFFFCA62.toInt()), hs, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(StyleSpan(Typeface.BOLD), hs, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }

            // 3. Compact segmented word-by-word breakdown (shows both VI + EN when bilingual)
            if (segWords.isNotEmpty()) {
                sb.append("\n\n")
                val bs = sb.length
                sb.append(getString(R.string.no_entry_breakdown))
                sb.setSpan(ForegroundColorSpan(0xFF888888.toInt()), bs, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(RelativeSizeSpan(0.85f), bs, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

                for (sw in segWords) {
                    val best = preferredEntry(sw.entries)
                    sb.append("\n")
                    val ws = sb.length
                    sb.append(sw.text).append(" ")
                    sb.setSpan(StyleSpan(Typeface.BOLD), ws, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    sb.setSpan(ForegroundColorSpan(Color.WHITE), ws, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

                    if (best == null) {
                        val ns = sb.length
                        sb.append(getString(R.string.no_entry))
                        sb.setSpan(ForegroundColorSpan(0xFF777777.toInt()), ns, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    } else {
                        val syls = Prefs.renderPhonetic(this, best.pinyin)
                        val ps = sb.length
                        sb.append(syls.joinToString(" ") { it.text })
                        val tone = syls.firstOrNull()?.tone ?: 0
                        sb.setSpan(ForegroundColorSpan(toneColor(tone)), ps, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

                        hvEngine?.reading(best.simp, best.pinyin, tradWord = best.trad)?.let { hv ->
                            val hs = sb.length
                            sb.append(" [").append(hv).append("]")
                            sb.setSpan(ForegroundColorSpan(0xFFFFCA62.toInt()), hs, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }

                        if (dualViEn) {
                            val viEntry = preferredEntry(sw.entries.filter { it.language == "VI" })
                            val enEntry = preferredEntry(sw.entries.filter { it.language == "EN" })
                            val parts = buildList {
                                viEntry?.defs?.firstOrNull()?.let { add(it) }
                                enEntry?.defs?.firstOrNull()?.let { add(it) }
                            }
                            if (parts.isNotEmpty()) {
                                val ds = sb.length
                                sb.append(" — ").append(parts.joinToString(" · "))
                                sb.setSpan(ForegroundColorSpan(0xFFCCCCCC.toInt()), ds, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                            }
                        } else {
                            val ds = sb.length
                            sb.append(" — ").append(best.defs.take(2).joinToString("; "))
                            sb.setSpan(ForegroundColorSpan(0xFFCCCCCC.toInt()), ds, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        }
                    }
                }
            }
            return sb
        }

        if (cachedPrimary != null && (!dualViEn || cachedEn != null)) {
            defs.text = buildBody(cachedPrimary, cachedEn, isLoading = false, isError = false)
            defsScrollView?.scrollTo(0, 0)
            return
        }

        defs.text = buildBody(cachedPrimary, cachedEn, isLoading = cachedPrimary == null, isError = false)
        defsScrollView?.scrollTo(0, 0)

        val token = translateToken
        translateExecutor.execute {
            val primaryRes = if (cachedPrimary != null) Result.success(cachedPrimary)
            else OnlineTranslator.translate(phrase, primaryTarget)
            val enText = if (dualViEn) {
                cachedEn ?: OnlineTranslator.translate(phrase, "en").getOrNull()
            } else null

            handler.post {
                if (token != translateToken || overlay == null) return@post
                val tv = tvDefs ?: return@post
                primaryRes.fold(
                    onSuccess = { translated ->
                        tv.text = buildBody(translated, enText, isLoading = false, isError = false)
                    },
                    onFailure = {
                        tv.text = buildBody(null, enText, isLoading = false, isError = true)
                    }
                )
                panelView?.post { dockPanelAwayFrom(lastHighlightRects) }
            }
        }
    }

    /** One box around the whole word rather than per character: union
     *  consecutive character rects that sit on the same text line, starting
     *  a new box only at a line wrap. */
    private fun mergeLineRects(rects: List<RectF>): List<RectF> {
        val out = ArrayList<RectF>()
        for (r in rects) {
            val last = out.lastOrNull()
            val overlap = if (last == null) 0f else
                minOf(last.bottom, r.bottom) - maxOf(last.top, r.top)
            if (last != null && overlap > 0.5f * minOf(last.height(), r.height())) {
                last.union(r)
            } else {
                out.add(RectF(r))
            }
        }
        return out
    }

    /** For characters/words with several entries (多音字), prefer the common
     *  reading: not a capitalized proper noun, then the one with more
     *  definitions (读 dú beats the pause-mark reading dòu). */
    private fun preferredEntry(entries: List<DictEntry>): DictEntry? =
        entries.sortedWith(ENTRY_PREFERENCE).firstOrNull()

    private fun toneColor(tone: Int): Int = ToneColors.color(tone, dark = true, fallback = Color.WHITE)

    // ---------------------------------------------------------------- helpers

    /** Toast-like transient bubble drawn as our own overlay window: system
     *  toasts from background services are unreliably suppressed on newer
     *  Android versions, and we have overlay powers anyway. */
    private fun toast(msg: String) {
        hideMessage()
        val tv = TextView(this).apply {
            text = msg
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(24).toFloat()
                setColor(0xF2333333.toInt())
                setStroke(dp(1), 0x33FFFFFF)
            }
            elevation = dp(6).toFloat()
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(140)
        }
        runCatching { wm.addView(tv, params) }.onSuccess { messageView = tv }
        handler.removeCallbacks(hideMessageRunnable)
        handler.postDelayed(hideMessageRunnable, MESSAGE_DURATION_MS)
    }

    private fun hideMessage() {
        messageView?.let { runCatching { wm.removeView(it) } }
        messageView = null
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** ScrollView whose maximum height can be tightened dynamically so the
     *  panel never covers the highlighted text on screen. */
    private class BoundedScrollView(service: ReaderService) : ScrollView(service) {
        var maxHeightPx: Int = Int.MAX_VALUE
        override fun onMeasure(w: Int, h: Int) {
            val cap = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(w, cap)
        }
    }

    /** Draws the highlight boxes for the currently selected word. */
    private class HighlightView(service: ReaderService) : View(service) {
        var rects: List<RectF> = emptyList()
            set(value) { field = value; invalidate() }

        private val fill = Paint().apply { color = 0x40FFC107; style = Paint.Style.FILL }
        private val stroke = Paint().apply {
            color = 0xFFFFC107.toInt(); style = Paint.Style.STROKE
            strokeWidth = 2 * resources.displayMetrics.density; isAntiAlias = true
        }
        private val loc = IntArray(2)

        override fun onDraw(canvas: Canvas) {
            if (rects.isEmpty()) return
            getLocationOnScreen(loc)
            canvas.save()
            canvas.translate(-loc[0].toFloat(), -loc[1].toFloat())
            val r = 3 * resources.displayMetrics.density
            val pad = 1.5f * resources.displayMetrics.density
            for (rect in rects) {
                val rr = RectF(rect.left - pad, rect.top - pad, rect.right + pad, rect.bottom + pad)
                canvas.drawRoundRect(rr, r, r, fill)
                canvas.drawRoundRect(rr, r, r, stroke)
            }
            canvas.restore()
        }
    }
}

internal fun stepTarget(order: List<CharRef>, current: CharRef?, match: WordMatch?, delta: Int): CharRef? {
    if (order.isEmpty()) return null
    if (current == null) return if (delta > 0) order.first() else order.last()
    // Shrinking can leave the original tap outside the highlight.
    val anchor = match?.let { CharRef(current.run, it.start) } ?: current
    var i = order.indexOf(anchor).coerceAtLeast(0)
    repeat(order.size) {
        i = (i + delta).mod(order.size)
        val ref = order[i]
        if (match == null || ref.run != current.run ||
            ref.index !in match.start until match.start + match.length) return ref
    }
    return null
}
