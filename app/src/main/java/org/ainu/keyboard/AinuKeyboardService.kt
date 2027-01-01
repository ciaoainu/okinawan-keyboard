package org.ainu.keyboard

import android.inputmethodservice.InputMethodService
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.content.Context
import android.content.ClipboardManager
import android.content.ClipDescription
import android.text.InputType
import android.text.TextPaint
import android.text.TextUtils
import android.view.inputmethod.InputMethodManager
import android.view.View
import android.view.ViewGroup
import android.view.MotionEvent
import android.view.KeyEvent
import android.graphics.Path
import android.os.Build
import android.view.inputmethod.EditorInfo
import kotlin.math.abs

class AinuKeyboardService : InputMethodService() {

    private var latinMode = false
    private var katakanaMode = false
    private var latinShift = false
    private var capsLock = false
    private var lastShiftTapTime = 0L
    private var emojiMode = false
    private val undoHistory = mutableListOf<Pair<String, String>>()
    private data class CursorSignature(val leftHash: Int, val leftLength: Int,
        val rightHash: Int, val rightLength: Int)
    private data class RedoEdit(val previous: String, val replacement: String,
        val signature: CursorSignature?)
    private val redoHistory = mutableListOf<RedoEdit>()
    private var lastTypedText: String? = null
    private var activeKeyboard: KeyboardView? = null
    private var keyboardVisible = false
    private val clipboardSuggestionLifetime = 120_000L
    private var dismissedClipboardTimestamp: Long? = null

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        // A restart in the same editor (including an empty editor) is not
        // a new text field. Retain the edit history in that case.
        if (!restarting || hideClipboardPreview()) {
            clearEditHistory()
            lastTypedText = null
        }
        activeKeyboard?.dismissSymbolPopup()
        if (keyboardVisible) activeKeyboard?.startClipboardUpdates()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        keyboardVisible = true
        activeKeyboard?.startClipboardUpdates()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        keyboardVisible = false
        activeKeyboard?.stopClipboardUpdates()
        super.onFinishInputView(finishingInput)
    }

    override fun onWindowShown() {
        super.onWindowShown()
        keyboardVisible = true
        activeKeyboard?.startClipboardUpdates()
    }

    override fun onWindowHidden() {
        keyboardVisible = false
        activeKeyboard?.stopClipboardUpdates()
        super.onWindowHidden()
    }

    override fun onCreateInputView(): View {
        return KeyboardView().apply {
            activeKeyboard = this
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                keyboardHeight()
            )
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    // Keep an equal, permanent clearance above and below the key grid.
    // Both clearances host editing shortcuts, and temporarily yield to centered
    // edge-row flick previews without resizing or moving the keyboard.
    private fun keyAreaHeight(): Int = dp(if (emojiMode) 300 else 250)
    private fun edgeClearance(): Int = dp(48)
    private fun keyboardHeight(): Int = keyAreaHeight() + 2 * edgeClearance()

    private fun clipboardManager(): ClipboardManager? =
        getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

    private fun hideClipboardPreview(): Boolean {
        val info = currentInputEditorInfo ?: return true
        val type = info.inputType
        val inputClass = type and InputType.TYPE_MASK_CLASS
        val variation = type and InputType.TYPE_MASK_VARIATION
        val password = when (inputClass) {
            InputType.TYPE_CLASS_TEXT -> variation in listOf(
                InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            )
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
        return password || (info.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
    }

    // The string form also respects the sensitivity hint on pre-Android 13 devices.
    private fun isSensitiveClip(description: ClipDescription?): Boolean =
        Build.VERSION.SDK_INT >= 24 &&
            description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false) == true

    // Android provides the actual clipboard copy time on API 26 and later.
    // Do not guess whether an old clipboard entry is recent on older Android.
    private fun recentClipboardTimestamp(description: ClipDescription?): Long? {
        if (Build.VERSION.SDK_INT < 26 || description == null ||
            isSensitiveClip(description) || hideClipboardPreview()
        ) return null
        val timestamp = description.timestamp
        val age = System.currentTimeMillis() - timestamp
        return timestamp.takeIf {
            it > 0L && age >= 0L && age < clipboardSuggestionLifetime &&
                it != dismissedClipboardTimestamp
        }
    }

    private fun pasteClipboard(expectedTimestamp: Long): Boolean {
        val ic = currentInputConnection ?: return false
        // Re-read and validate the same fresh, non-sensitive text at tap time.
        // Never paste a newer or private clip in place of a visible suggestion.
        val manager = clipboardManager() ?: return false
        val text = runCatching {
            if (recentClipboardTimestamp(manager.primaryClipDescription) != expectedTimestamp) {
                null
            } else {
                val clip = manager.primaryClip
                if (clip != null && clip.itemCount == 1 &&
                    recentClipboardTimestamp(clip.description) == expectedTimestamp
                ) clip.getItemAt(0).text?.toString() else null
            }
        }.getOrNull() ?: return false
        if (text.isBlank()) return false

        val selected = ic.getSelectedText(0)?.toString().orEmpty()
        if (!ic.commitText(text, 1)) return false
        rememberEdit(selected, text)
        dismissedClipboardTimestamp = expectedTimestamp
        return true
    }

    // The permanent paste button is independent of the two-minute suggestion.
    // Clipboard content is never copied into a separate keyboard-owned history.
    private fun pasteCurrentClipboard() {
        val ic = currentInputConnection ?: return
        val manager = clipboardManager()
        if (manager != null && !hideClipboardPreview()) {
            val clip = runCatching {
                val description = manager.primaryClipDescription
                if (description == null || isSensitiveClip(description)) null
                else manager.primaryClip
            }.getOrNull()
            if (clip != null && clip.itemCount == 1 && !isSensitiveClip(clip.description)) {
                val item = clip.getItemAt(0)
                val text = item.text?.toString()
                if (text != null && item.htmlText == null && item.uri == null && item.intent == null) {
                    val selected = ic.getSelectedText(0)?.toString().orEmpty()
                    if (ic.commitText(text, 1)) {
                        rememberEdit(selected, text)
                        if (Build.VERSION.SDK_INT >= 26 && clip.description.timestamp > 0L) {
                            dismissedClipboardTimestamp = clip.description.timestamp
                        }
                    }
                    return
                }
            }
        }
        // Rich content, inaccessible clips and private editors are handled by the editor.
        // Do not read sensitive clipboard content or store it for undo.
        val timestamp = if (Build.VERSION.SDK_INT >= 26) runCatching {
            manager?.primaryClipDescription?.timestamp
        }.getOrNull() else null
        if (ic.performContextMenuAction(android.R.id.paste)) {
            clearEditHistory()
            lastTypedText = null
            if (timestamp != null && timestamp > 0L) dismissedClipboardTimestamp = timestamp
        }
    }

    private fun moveCursor(keyCode: Int) {
        clearEditHistory()
        sendDownUpKeyEvents(keyCode)
    }

    private fun showKeyboardPicker() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.showInputMethodPicker()
    }

    private fun handleToolbarAction(label: String) {
        if (label == "TOOL_PICKER") {
            showKeyboardPicker()
            return
        }
        val ic = currentInputConnection ?: return
        when (label) {
            "TOOL_CUT" -> {
                // Capture an ordinary selected deletion before delegating the cut
                // to the editor so Undo can restore even an entirely cleared field.
                val selected = if (hideClipboardPreview()) null
                    else ic.getSelectedText(0)?.toString()
                if (ic.performContextMenuAction(android.R.id.cut)) {
                    if (!selected.isNullOrEmpty()) rememberEdit(selected, "")
                    else {
                        clearEditHistory()
                        lastTypedText = null
                    }
                }
            }
            "TOOL_COPY" -> ic.performContextMenuAction(android.R.id.copy)
            "TOOL_ALL" -> ic.performContextMenuAction(android.R.id.selectAll)
            "TOOL_PASTE" -> pasteCurrentClipboard()
            "TOOL_REDO" -> redo()
        }
    }

    private inner class KeyboardView : View(this@AinuKeyboardService) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val uchinaaTypeface = runCatching {
            Typeface.createFromAsset(
                this@AinuKeyboardService.assets,
                "fonts/UchinaaSansPrototype04-Regular.otf"
            )
        }.getOrDefault(Typeface.DEFAULT)
        private val previewPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val toolbarPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
        private val clipboardBounds = RectF()
        private val toolbarBounds = mutableMapOf<String, RectF>()
        private var clipboardTextPreview: String? = null
        private var clipboardTimestamp: Long? = null
        private var pressedClipboardTimestamp: Long? = null
        private var clipboardListening = false
        private val expireClipboardSuggestion = Runnable { refreshClipboard() }
        private val clipboardListener = ClipboardManager.OnPrimaryClipChangedListener {
            post { if (clipboardListening && keyboardVisible) refreshClipboard() }
        }

        fun startClipboardUpdates() {
            if (!keyboardVisible || !isAttachedToWindow) return
            if (!clipboardListening) {
                val manager = clipboardManager()
                if (manager != null) {
                    clipboardListening = runCatching {
                        manager.addPrimaryClipChangedListener(clipboardListener)
                        true
                    }.getOrDefault(false)
                }
            }
            refreshClipboard()
        }

        fun stopClipboardUpdates() {
            dismissSymbolPopup()
            if (clipboardListening) {
                runCatching { clipboardManager()?.removePrimaryClipChangedListener(clipboardListener) }
            }
            clipboardListening = false
            clearClipboardSuggestion()
            invalidate()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            activeKeyboard = this
            if (keyboardVisible) startClipboardUpdates()
        }

        private fun clearClipboardSuggestion() {
            removeCallbacks(expireClipboardSuggestion)
            clipboardTextPreview = null
            clipboardTimestamp = null
            clipboardBounds.setEmpty()
        }

        private fun refreshClipboard() {
            clearClipboardSuggestion()
            if (!keyboardVisible || !isAttachedToWindow || hideClipboardPreview()) {
                invalidate()
                return
            }
            val manager = clipboardManager()
            if (manager != null) runCatching {
                val timestamp = recentClipboardTimestamp(manager.primaryClipDescription)
                if (timestamp != null) {
                    val clip = manager.primaryClip
                    if (clip != null && clip.itemCount == 1 &&
                        recentClipboardTimestamp(clip.description) == timestamp
                    ) {
                        val text = clip.getItemAt(0).text?.toString()
                        if (!text.isNullOrBlank()) {
                            // Only the visible label is shortened. The tap inserts the full text.
                            val count = Character.codePointCount(text, 0, text.length)
                            val end = Character.offsetByCodePoints(text, 0, minOf(count, 64))
                            val snippet = text.substring(0, end).replace(Regex("[\\r\\n\\t]+"), " ").trim()
                            val remaining = clipboardSuggestionLifetime -
                                (System.currentTimeMillis() - timestamp)
                            if (snippet.isNotEmpty() && remaining > 0L) {
                                clipboardTextPreview = snippet + if (end < text.length) "…" else ""
                                clipboardTimestamp = timestamp
                                postDelayed(expireClipboardSuggestion, remaining)
                            }
                        }
                    }
                }
            }
            invalidate()
        }

        private var startX = 0f
        private var startY = 0f
        private var activePointer = -1
        private var pressedKey: String? = null
        private var previewChoices: List<String?>? = null
        private var previewDirection = ""
        private var previewAnchorX = 0f
        private var previewAnchorY = 0f
        private var spaceLongPressed = false
        private var periodLongPressed = false

        private val periodHold = Runnable {
            if (pressedKey == "." && latinMode && !emojiMode) {
                periodLongPressed = true
                symbolPopupOpen = true
                popupAnchorX = startX
                popupSelection = null
                previewChoices = null
                invalidate()
            }
        }

        private val spaceHold = Runnable {
            if (pressedKey == "SPACE" && !spaceLongPressed) {
                val manager = this@AinuKeyboardService.getSystemService(
                    Context.INPUT_METHOD_SERVICE
                ) as? InputMethodManager
                if (manager != null) {
                    spaceLongPressed = true
                    // Set this before opening the picker: Android may cancel the touch.
                    previewChoices = null
                    invalidate()
                    manager.showInputMethodPicker()
                }
            }
        }

        private val kanaRows = listOf(
            listOf("UNDO", "あ", "か", "さ", "⌫"),
            listOf("◂", "た", "な", "は", "▸"),
            listOf("☺︎記", "ま", "や", "ら", "SPACE"),
            listOf("MODE", "DIACRITICS", "わ", "PUNCTUATION", "↵")
        )

        private val latinRows = listOf(
            listOf("Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P"),
            listOf("A", "S", "D", "F", "G", "H", "J", "K", "L"),
            listOf("⇧", "Z", "X", "C", "V", "B", "N", "M", "⌫"),
            listOf("MODE", ",", "SPACE", ".", "↵")
        )

        
        // Original number/punctuation set, plus five useful Latin symbols.
        private val popupSymbols = listOf(
            "1", "2", "3", "4", "5", "6", "7",
            "8", "9", "0", "@", "#", "%", "&",
            "~", "¥", "_", "=", "-", "+", "/",
            "(", ")", "[", "]", "*", "\"", "'",
            ":", ";", "!", "?", ",", ".", "☺︎記"
        )
        private val popupColumns = 7
        private val popupRows = 5
        private var symbolPopupOpen = false
        private var popupSelection: String? = null
        private var popupAnchorX = 0f

        private val emojiRows = listOf(
            listOf("😊", "😂", "🥹", "😭", "🤣", "😅", "🥰", "😘"),
            listOf("😆", "🤔", "😳", "😱", "❤️", "💕", "🙏", "👍"),
            listOf("👏", "👌", "💪", "👋", "🙆", "🙇", "✨", "💦"),
            listOf("✅", "❗", "❓", "📱", "📆", "🎉", "☕", "🍻"),
            listOf("🍰", "🍜", "🍣", "🚋", "☀️", "🌸", "🐱", "💤")
        )

        private val emojiBottomRow = listOf(
            listOf("RETURN", "SPACE", "⌫")
        )


        private fun rows(): List<List<String>> {
            return when {
                emojiMode -> emojiRows + emojiBottomRow
                latinMode -> latinRows
                else -> kanaRows
            }
        }

        // Use the very same centered grid geometry for drawing and hit testing.
        // In a constrained window, scale the clearance down with available height.
        private fun gridHeight(): Float {
            val clearance = minOf(edgeClearance().toFloat(), height * 0.14f)
            return minOf(keyAreaHeight().toFloat(), (height - 2f * clearance).coerceAtLeast(0f))
        }

        private fun gridTop(): Float = (height - gridHeight()) / 2f
        private fun gridBottom(): Float = gridTop() + gridHeight()

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val measuredWidth = MeasureSpec.getSize(widthMeasureSpec)
            setMeasuredDimension(measuredWidth, resolveSize(keyboardHeight(), heightMeasureSpec))
        }

        
        private fun drawModeSwitchKey(
            canvas: Canvas,
            rect: RectF
        ) {
            val chars = listOf("あ", "ア", "A")
            val activeChar = when {
                latinMode -> "A"
                katakanaMode -> "ア"
                else -> "あ"
            }

            val sizes = chars.map { char ->
                if (char == "A") dp(16).toFloat() else dp(14).toFloat()
            }

            paint.textAlign = Paint.Align.CENTER
            paint.isFakeBoldText = false

            val naturalWidths = chars.indices.map { i ->
                paint.textSize = sizes[i]
                paint.isFakeBoldText = chars[i] == activeChar
                paint.measureText(chars[i])
            }
            val scale = minOf(1f,
                (rect.width() - dp(4)).coerceAtLeast(1f) / naturalWidths.sum().coerceAtLeast(1f))
            val widths = naturalWidths.map { it * scale }

            var x = rect.centerX() - widths.sum() / 2f

            for (i in chars.indices) {
                val char = chars[i]
                paint.textSize = sizes[i] * scale
                paint.isFakeBoldText = char == activeChar

                val metrics = paint.fontMetrics
                val y = rect.centerY() - (metrics.ascent + metrics.descent) / 2f

                canvas.drawText(
                    char,
                    x + widths[i] / 2f,
                    y,
                    paint
                )

                x += widths[i]
            }

            paint.isFakeBoldText = false
        }
        
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Color.rgb(224, 229, 237))

            val currentRows = rows()
            val latin = latinMode
            val topPadding = gridTop()
            val rowH = gridHeight() / currentRows.size

            for (r in currentRows.indices) {
                val row = currentRows[r]

                val weights = if (emojiMode) {
                    if (r == currentRows.lastIndex) {
                        row.map { key ->
                            when (key) {
                                "SPACE" -> 4.5f
                                else -> 1f
                            }
                        }
                    } else {
                        List(row.size) { 1f }
                    }
                } else if (latin) {
                    when (r) {
                        0 -> List(row.size) { 1f }
                        1 -> List(row.size) { 1f }
                        2 -> row.map {
                            if (it == "⇧" || it == "☺︎記" || it == "⌫") 1.4f else 1f
                        }
                        3 -> row.map {
                            when (it) {
                                "MODE", "↵" -> 1.2f
                                "," , "." -> 0.8f
                                "SPACE" -> 4.5f
                                else -> 1f
                            }
                        }
                        else -> List(row.size) { 1f }
                    }
                } else {
                    List(row.size) { 1f }
                }

                val totalWeight = weights.sum()
                val unitW = if (!emojiMode && latinMode && r == 1) {
                    width.toFloat() / 10f
                } else {
                    width.toFloat() / totalWeight
                }
                val rowWidth = width.toFloat()
                val offsetX = if (!emojiMode && latinMode && r == 1) {
                    (rowWidth - rowWidth * totalWeight / 10f) / 2f
                } else {
                    0f
                }

                var x = offsetX

                for (c in row.indices) {
                    val label = row[c]
                    val cellW = unitW * weights[c]

                    val rect = RectF(
                        x + dp(2).toFloat(),
                        topPadding + r * rowH + dp(2).toFloat(),
                        x + cellW - dp(2).toFloat(),
                        topPadding + (r + 1) * rowH - dp(2).toFloat()
                    )

                    val displayLabel = when (label) {
                        "UNDO" -> "↶"
                        "SPACE" -> if (emojiMode || latin) "" else "␣"
                        "DIACRITICS" -> "゛゜"
                        "PUNCTUATION" -> "、"
                        "RETURN" -> when {
                            latinMode -> "ABC"
                            katakanaMode -> "アイウ"
                            else -> "あいう"
                        }
                        "MODE" -> "あアA"
                        "⇧" -> if (capsLock || latinShift) "⇪" else "⇧"
                        else -> when {
                            !latin && !emojiMode && katakanaMode && label in kanaMap -> toKatakana(label)
                            !emojiMode && latinMode && label.length == 1 && label[0].isLetter() ->
                                if (latinShift || capsLock) label.uppercase() else label.lowercase()
                            else -> label
                        }
                    }

                    paint.color = when {
                        emojiMode && label in listOf(
                            "RETURN", "⌫"
                        ) -> Color.rgb(204, 222, 241)

                        latinMode && label in listOf(
                            "⇧", "⌫", "MODE", ",", ".", "↵"
                        ) -> Color.rgb(204, 222, 241)

                        !latinMode && !emojiMode && label in listOf(
                            "SPACE", "↵", "▸", "⌫", "UNDO",
                            "◂", "☺︎記", "MODE"
                        ) -> Color.rgb(204, 222, 241)

                        else -> Color.WHITE
                    }

                    canvas.drawRoundRect(
                        rect, dp(7).toFloat(), dp(7).toFloat(), paint
                    )

                    if (displayLabel.isNotEmpty()) {
                        paint.typeface = if (!latin && !emojiMode &&
                            (label in kanaMap || label == "DIACRITICS" ||
                                label == "PUNCTUATION" || label == "MODE")
                        ) uchinaaTypeface else Typeface.DEFAULT
                        paint.color = Color.rgb(35, 43, 55)
                        paint.textAlign = Paint.Align.CENTER
                        paint.textSize = when {
                            displayLabel == "␣" -> dp(22).toFloat()
                            label == "SPACE" -> dp(13).toFloat()
                            label == "UNDO" -> dp(26).toFloat()
                            label == "☺︎記" -> dp(21).toFloat()
                            label == "DIACRITICS" -> dp(20).toFloat()
                            label == "PUNCTUATION" -> dp(26).toFloat()
                            label == "◂" -> dp(32).toFloat()
                            label == "▸" -> dp(34).toFloat()
                            label == "↵" -> dp(40).toFloat()
                            label.length > 2 -> dp(14).toFloat()
                            else -> dp(22).toFloat()
                        }

                        val textY = rect.centerY() -
                            (paint.ascent() + paint.descent()) / 2 +
                            if (label == "↵") dp(-7).toFloat() else 0f

                        if (label == "MODE") {
                            drawModeSwitchKey(canvas, rect)
                        } else if (label == "DIACRITICS") {
                            canvas.drawText(displayLabel, rect.centerX(), textY - dp(7), paint)
                            paint.textSize = dp(10).toFloat()
                            canvas.drawText("↓ちょん", rect.centerX(), textY + dp(11), paint)
                        } else {
                            canvas.drawText(
                                displayLabel,
                                rect.centerX(),
                                textY,
                                paint
                            )
                        }
                    }

                    x += cellW
                }
            }
            drawToolbars(canvas)
            drawFlickPreview(canvas)
            if (symbolPopupOpen) drawSymbolPopup(canvas)
        }

        private fun drawToolbars(canvas: Canvas) {
            toolbarBounds.clear()
            clipboardBounds.setEmpty()

            val top = gridTop()
            val bottom = gridBottom()
            val previewRadius = if (previewChoices != null) 1.5f * previewCellSize() else 0f
            val hideTop = previewChoices != null && previewAnchorY - previewRadius < top
            val hideBottom = previewChoices != null && previewAnchorY + previewRadius > bottom

            // Upper editing shortcuts stay at fixed positions regardless of clipboard state.
            if (!hideTop && top > dp(12)) {
                val cy = top / 2f
                val side = minOf(dp(44).toFloat(), top - dp(6), width / 7f)
                val gap = minOf(dp(5).toFloat(), width / 50f)
                val pad = minOf(dp(7).toFloat(), width / 40f)
                val left = pad + side / 2f
                val right = width - pad - side / 2f
                drawToolbarButton(canvas, "TOOL_CUT", left, cy, side)
                drawToolbarButton(canvas, "TOOL_COPY", left + side + gap, cy, side)
                drawToolbarButton(canvas, "TOOL_ALL", right - side - gap, cy, side)
                drawToolbarButton(canvas, "TOOL_PASTE", right, cy, side)
                val centerLeft = pad + 2f * side + 2f * gap
                val centerRight = width - centerLeft
                drawClipboardSuggestion(canvas, centerLeft, centerRight, cy, side)
            }

            // Full-width corner buttons align with the original five-column grid.
            if (!hideBottom && height - bottom > dp(12)) {
                val cy = (bottom + height) / 2f
                val side = minOf(dp(44).toFloat(), height - bottom - dp(6))
                val buttonWidth = (width / 5f - 2f * dp(2)).coerceAtLeast(1f)
                drawToolbarButton(canvas, "TOOL_REDO", width / 10f, cy, side, buttonWidth)
                drawToolbarButton(canvas, "TOOL_PICKER", width * 0.9f, cy, side, buttonWidth)
            }
        }

        private fun drawToolbarButton(
            canvas: Canvas, id: String, cx: Float, cy: Float, side: Float,
            buttonWidth: Float = side
        ) {
            if (side <= 0f || buttonWidth <= 0f) return
            val rect = RectF(cx - buttonWidth / 2f, cy - side / 2f,
                cx + buttonWidth / 2f, cy + side / 2f)
            toolbarBounds[id] = rect
            val pressed = pressedKey == id
            val background = if (pressed) Color.rgb(204, 222, 241) else Color.rgb(239, 242, 247)
            val ink = Color.rgb(35, 43, 55)
            toolbarPaint.style = Paint.Style.FILL
            toolbarPaint.color = background
            canvas.drawRoundRect(rect, dp(9).toFloat(), dp(9).toFloat(), toolbarPaint)
            drawToolbarIcon(canvas, id, cx, cy, minOf(dp(23).toFloat(), side * 0.72f),
                ink, background)
        }

        private fun drawClipboardSuggestion(
            canvas: Canvas, left: Float, right: Float, cy: Float, side: Float
        ) {
            val value = clipboardTextPreview ?: return
            val maxChipWidth = right - left
            val iconSide = minOf(dp(18).toFloat(), side * 0.48f)
            val padding = minOf(dp(8).toFloat(), maxChipWidth / 8f)
            if (maxChipWidth <= iconSide + 3f * padding + dp(12)) return

            toolbarPaint.style = Paint.Style.FILL
            toolbarPaint.typeface = uchinaaTypeface
            toolbarPaint.textSize = minOf(dp(15).toFloat(), side * 0.40f)
            toolbarPaint.textAlign = Paint.Align.LEFT
            val minChipWidth = minOf(dp(90).toFloat(), maxChipWidth)
            val chipWidth = (toolbarPaint.measureText(value) + iconSide + 3f * padding)
                .coerceIn(minChipWidth, maxChipWidth)
            val chipHeight = minOf(dp(40).toFloat(), side).coerceAtLeast(1f)
            val cx = (left + right) / 2f
            clipboardBounds.set(cx - chipWidth / 2f, cy - chipHeight / 2f,
                cx + chipWidth / 2f, cy + chipHeight / 2f)
            toolbarPaint.color = if (pressedKey == "PASTE") Color.rgb(204, 222, 241) else Color.WHITE
            canvas.drawRoundRect(clipboardBounds, dp(12).toFloat(), dp(12).toFloat(), toolbarPaint)
            val ink = Color.rgb(35, 43, 55)
            val iconX = clipboardBounds.left + padding + iconSide / 2f
            drawClipboardIcon(canvas, iconX, cy, iconSide, ink)
            val textX = clipboardBounds.left + 2f * padding + iconSide
            val remaining = (clipboardBounds.right - padding - textX).coerceAtLeast(1f)
            val shown = TextUtils.ellipsize(value, toolbarPaint, remaining, TextUtils.TruncateAt.END).toString()
            toolbarPaint.color = ink
            toolbarPaint.style = Paint.Style.FILL
            toolbarPaint.textAlign = Paint.Align.LEFT
            val baseline = cy - (toolbarPaint.ascent() + toolbarPaint.descent()) / 2f
            canvas.drawText(shown, textX, baseline, toolbarPaint)
        }

        private fun drawToolbarIcon(
            canvas: Canvas, id: String, cx: Float, cy: Float, size: Float, ink: Int, background: Int
        ) {
            if (id == "TOOL_PASTE") {
                drawClipboardIcon(canvas, cx, cy, size, ink)
                return
            }
            canvas.save()
            canvas.translate(cx, cy)
            canvas.scale(size / 24f, size / 24f)
            toolbarPaint.color = ink
            toolbarPaint.style = Paint.Style.STROKE
            toolbarPaint.strokeWidth = 1.8f
            toolbarPaint.strokeCap = Paint.Cap.ROUND
            toolbarPaint.strokeJoin = Paint.Join.ROUND

            fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
                canvas.drawLine(x1, y1, x2, y2, toolbarPaint)
            }
            when (id) {
                "TOOL_CUT" -> {
                    canvas.drawCircle(-5.4f, 5.7f, 3.2f, toolbarPaint)
                    canvas.drawCircle(5.4f, 5.7f, 3.2f, toolbarPaint)
                    line(-3.2f, 3.2f, 7.8f, -8.7f)
                    line(3.2f, 3.2f, -7.8f, -8.7f)
                }
                "TOOL_COPY" -> {
                    canvas.drawRoundRect(RectF(-8f, -9f, 4f, 5f), 1.5f, 1.5f, toolbarPaint)
                    val front = RectF(-3f, -4f, 9f, 10f)
                    toolbarPaint.style = Paint.Style.FILL
                    toolbarPaint.color = background
                    canvas.drawRoundRect(front, 1.5f, 1.5f, toolbarPaint)
                    toolbarPaint.style = Paint.Style.STROKE
                    toolbarPaint.color = ink
                    canvas.drawRoundRect(front, 1.5f, 1.5f, toolbarPaint)
                }
                "TOOL_ALL" -> {
                    // Four selection corners surrounding lines of text.
                    line(-9f, -5f, -9f, -9f); line(-9f, -9f, -5f, -9f)
                    line(5f, -9f, 9f, -9f); line(9f, -9f, 9f, -5f)
                    line(-9f, 5f, -9f, 9f); line(-9f, 9f, -5f, 9f)
                    line(5f, 9f, 9f, 9f); line(9f, 9f, 9f, 5f)
                    line(-4f, -3.5f, 4f, -3.5f)
                    line(-4f, 0f, 4f, 0f)
                    line(-4f, 3.5f, 2f, 3.5f)
                }
                "TOOL_REDO" -> {
                    val path = Path().apply {
                        moveTo(-8f, 6f)
                        cubicTo(-8f, -5f, 0f, -7f, 8f, -3f)
                    }
                    canvas.drawPath(path, toolbarPaint)
                    line(8f, -3f, 3f, -8f)
                    line(8f, -3f, 3f, 2f)
                }
                "TOOL_PICKER" -> {
                    canvas.drawCircle(0f, 0f, 9f, toolbarPaint)
                    canvas.drawOval(RectF(-4f, -9f, 4f, 9f), toolbarPaint)
                    line(-9f, 0f, 9f, 0f)
                }
            }
            canvas.restore()
            toolbarPaint.style = Paint.Style.FILL
        }

        private fun drawClipboardIcon(canvas: Canvas, cx: Float, cy: Float, size: Float, color: Int) {
            toolbarPaint.color = color
            toolbarPaint.style = Paint.Style.STROKE
            toolbarPaint.strokeWidth = dp(2).coerceAtLeast(1).toFloat()
            val body = RectF(cx - size * 0.30f, cy - size * 0.32f, cx + size * 0.30f, cy + size * 0.40f)
            canvas.drawRoundRect(body, dp(2).toFloat(), dp(2).toFloat(), toolbarPaint)
            val clip = RectF(cx - size * 0.15f, cy - size * 0.47f, cx + size * 0.15f, cy - size * 0.23f)
            canvas.drawRoundRect(clip, dp(2).toFloat(), dp(2).toFloat(), toolbarPaint)
            canvas.drawLine(cx - size * 0.16f, cy, cx + size * 0.16f, cy, toolbarPaint)
            canvas.drawLine(cx - size * 0.16f, cy + size * 0.16f, cx + size * 0.16f, cy + size * 0.16f, toolbarPaint)
            toolbarPaint.style = Paint.Style.FILL
        }

        private fun previewCellSize(): Float {
            val margin = dp(3).toFloat()
            val horizontalRoom = minOf(previewAnchorX, width - previewAnchorX) - margin
            val verticalRoom = minOf(previewAnchorY, height - previewAnchorY) - margin
            // Always use square tiles, centered on the key, even in a small window.
            return minOf(dp(48).toFloat(), horizontalRoom / 1.5f, verticalRoom / 1.5f)
                .coerceAtLeast(0f)
        }

        private fun drawFlickPreview(canvas: Canvas) {
            if (previewChoices == null) return
            val cell = previewCellSize()
            if (cell <= 0f) return
            renderFlickPreview(canvas, previewAnchorX, previewAnchorY, cell, cell, cell, cell)
        }

        private fun renderFlickPreview(
            canvas: Canvas, cx: Float, cy: Float, cellW: Float,
            centerH: Float, upperH: Float, lowerH: Float
        ) {
            val choices = previewChoices ?: return
            if (choices.size != 5) return
            val selectedIndex = flickIndex(previewDirection)
            val modifier = pressedKey == "DIACRITICS"
            val gap = dp(1).toFloat()
            // Same order as input: center, left, up, right, down.
            for (i in choices.indices) {
                val x = when (i) {
                    1 -> cx - cellW
                    3 -> cx + cellW
                    else -> cx
                }
                val tileH = when (i) {
                    2 -> upperH
                    4 -> lowerH
                    else -> centerH
                }
                val y = when (i) {
                    2 -> cy - (centerH + upperH) / 2f
                    4 -> cy + (centerH + lowerH) / 2f
                    else -> cy
                }
                val rect = RectF(
                    x - cellW / 2f + gap, y - tileH / 2f + gap,
                    x + cellW / 2f - gap, y + tileH / 2f - gap
                )
                if (rect.height() <= 0f || rect.width() <= 0f) continue
                val available = choices[i] != null
                // The modifier's center is deliberately blank and WHITE, even on tap.
                val selected = selectedIndex == i && available && !(modifier && i == 0)

                previewPaint.style = Paint.Style.FILL
                previewPaint.color = when {
                    selected -> Color.rgb(53, 100, 160)
                    available -> Color.WHITE
                    else -> Color.rgb(230, 233, 239)
                }
                val radius = minOf(dp(9).toFloat(), rect.height() / 3f)
                canvas.drawRoundRect(rect, radius, radius, previewPaint)
                previewPaint.color = Color.rgb(110, 135, 165)
                previewPaint.style = Paint.Style.STROKE
                previewPaint.strokeWidth = dp(1).coerceAtLeast(1).toFloat()
                canvas.drawRoundRect(rect, radius, radius, previewPaint)
                previewPaint.style = Paint.Style.FILL

                val value = choices[i] ?: "—"
                if (value.isEmpty()) continue
                // Use the system font for the four conventional modifier symbols,
                // including dotted circle + U+0313. Kana use the custom font.
                previewPaint.typeface = if (available && !modifier) uchinaaTypeface else Typeface.DEFAULT
                previewPaint.color = when {
                    selected -> Color.WHITE
                    available -> Color.rgb(35, 43, 55)
                    else -> Color.rgb(144, 151, 164)
                }
                previewPaint.textAlign = Paint.Align.CENTER
                previewPaint.textSize = minOf(dp(28).toFloat(), cellW * 0.58f, rect.height() * 0.85f)
                val maxTextWidth = (rect.width() - dp(5)).coerceAtLeast(1f)
                val measured = previewPaint.measureText(value)
                if (measured > maxTextWidth) previewPaint.textSize *= maxTextWidth / measured
                val baseline = y - (previewPaint.ascent() + previewPaint.descent()) / 2f
                canvas.save()
                canvas.clipRect(rect)
                canvas.drawText(value, x, baseline, previewPaint)
                canvas.restore()
            }
        }

        // The popup is inset in the existing IME canvas, above the period key.
        // It overlays the QWERTY grid rather than replacing it or growing the IME.
        private fun symbolPopupGrid(): RectF? {
            val margin = dp(4).toFloat()
            val padding = dp(5).toFloat()
            val bottom = gridTop() + gridHeight() * 0.75f - margin
            val usableWidth = width - 2f * (margin + padding)
            val usableHeight = bottom - margin - 2f * padding
            if (usableWidth <= 0f || usableHeight <= 0f) return null
            val cellWidth = minOf(dp(42).toFloat(), usableWidth / popupColumns)
            val cellHeight = minOf(dp(38).toFloat(), usableHeight / popupRows)
            val gridWidth = cellWidth * popupColumns
            val gridHeight = cellHeight * popupRows
            val minLeft = margin + padding
            val maxLeft = (width - margin - padding - gridWidth).coerceAtLeast(minLeft)
            val left = (popupAnchorX + cellWidth / 2f - gridWidth)
                .coerceIn(minLeft, maxLeft)
            val top = bottom - padding - gridHeight
            return RectF(left, top, left + gridWidth, top + gridHeight)
        }

        private fun popupSymbolAt(x: Float, y: Float): String? {
            val rect = symbolPopupGrid() ?: return null
            if (!rect.contains(x, y)) return null
            val col = ((x - rect.left) / (rect.width() / popupColumns))
                .toInt().coerceIn(0, popupColumns - 1)
            val row = ((y - rect.top) / (rect.height() / popupRows))
                .toInt().coerceIn(0, popupRows - 1)
            return popupSymbols.getOrNull(row * popupColumns + col)
        }

        private fun drawSymbolPopup(canvas: Canvas) {
            val grid = symbolPopupGrid() ?: return
            val padding = dp(5).toFloat()
            val outer = RectF(grid).apply { inset(-padding, -padding) }
            // Dim the underlying keyboard just enough to indicate modal selection.
            canvas.drawColor(Color.argb(72, 35, 43, 55))
            previewPaint.style = Paint.Style.FILL
            previewPaint.color = Color.rgb(224, 229, 237)
            canvas.drawRoundRect(outer, dp(12).toFloat(), dp(12).toFloat(), previewPaint)
            previewPaint.style = Paint.Style.STROKE
            previewPaint.strokeWidth = dp(1).coerceAtLeast(1).toFloat()
            previewPaint.color = Color.rgb(110, 135, 165)
            canvas.drawRoundRect(outer, dp(12).toFloat(), dp(12).toFloat(), previewPaint)

            val cellW = grid.width() / popupColumns
            val cellH = grid.height() / popupRows
            val gap = minOf(dp(1).toFloat(), cellW * 0.06f, cellH * 0.06f)
            for ((i, symbol) in popupSymbols.withIndex()) {
                val x = grid.left + (i % popupColumns) * cellW
                val y = grid.top + (i / popupColumns) * cellH
                val tile = RectF(x + gap, y + gap, x + cellW - gap, y + cellH - gap)
                val selected = symbol == popupSelection
                previewPaint.style = Paint.Style.FILL
                previewPaint.color = if (selected) Color.rgb(53, 100, 160) else Color.WHITE
                val radius = minOf(dp(6).toFloat(), tile.height() / 4f)
                canvas.drawRoundRect(tile, radius, radius, previewPaint)
                previewPaint.color = if (selected) Color.WHITE else Color.rgb(35, 43, 55)
                previewPaint.typeface = Typeface.DEFAULT
                previewPaint.textAlign = Paint.Align.CENTER
                previewPaint.textSize = minOf(dp(if (symbol == "☺︎記") 13 else 20).toFloat(),
                    tile.height() * 0.72f)
                val textWidth = previewPaint.measureText(symbol)
                val maxWidth = (tile.width() - dp(3)).coerceAtLeast(1f)
                if (textWidth > maxWidth) previewPaint.textSize *= maxWidth / textWidth
                val baseline = tile.centerY() - (previewPaint.ascent() + previewPaint.descent()) / 2f
                canvas.save()
                canvas.clipRect(tile)
                canvas.drawText(symbol, tile.centerX(), baseline, previewPaint)
                canvas.restore()
            }
        }

        fun dismissSymbolPopup() {
            if (!symbolPopupOpen) return
            symbolPopupOpen = false
            popupSelection = null
            invalidate()
        }

        private fun commitPopupSymbol(symbol: String) {
            dismissSymbolPopup()
            if (symbol == "☺︎記") handleKey(symbol, "") else insertText(symbol)
        }

        private fun clearGesture() {
            removeCallbacks(spaceHold)
            removeCallbacks(periodHold)
            periodLongPressed = false
            popupSelection = null
            pressedClipboardTimestamp = null
            activePointer = -1
            pressedKey = null
            previewChoices = null
            previewDirection = ""
            spaceLongPressed = false
        }

        override fun onDetachedFromWindow() {
            stopClipboardUpdates()
            clearGesture()
            if (activeKeyboard === this) activeKeyboard = null
            super.onDetachedFromWindow()
        }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val currentRows = rows()
        val latin = latinMode
        val topPadding = gridTop()
        val cellH = gridHeight() / currentRows.size

        fun keyWeights(rowIndex: Int): List<Float> {
            val row = currentRows[rowIndex]
            if (emojiMode) {
                return if (rowIndex == currentRows.lastIndex) {
                    row.map { key ->
                        if (key == "SPACE") 4.5f else 1f
                    }
                } else {
                    List(row.size) { 1f }
                }
            }

            return if (!latin) {
                List(row.size) { 1f }
            } else {
                when (rowIndex) {
                    0, 1 -> List(row.size) { 1f }
                    2 -> row.map {
                        if (it == "⇧" || it == "☺︎記" || it == "⌫") 1.4f else 1f
                    }
                    3 -> row.map {
                        when (it) {
                            "MODE", "↵" -> 1.2f
                            ",", "." -> 0.8f
                            "SPACE" -> 4.5f
                            else -> 1f
                        }
                    }
                    else -> List(row.size) { 1f }
                }
            }
        }

        fun findColumn(rowIndex: Int, touchX: Float): Int {
            val row = currentRows[rowIndex]
            val weights = keyWeights(rowIndex)

            val unitW = if (!emojiMode && latinMode && rowIndex == 1) {
                width.toFloat() / 10f
            } else {
                width.toFloat() / weights.sum()
            }

            val offsetX = if (!emojiMode && latinMode && rowIndex == 1) {
                width.toFloat() / 20f
            } else {
                0f
            }

            var x = offsetX

            for (c in row.indices) {
                val right = x + unitW * weights[c]
                if (touchX >= x && touchX < right) {
                    return c
                }
                x = right
            }

            return if (touchX < offsetX) 0 else row.lastIndex
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                clearGesture()
                startX = event.x
                startY = event.y
                if (symbolPopupOpen) {
                    val symbol = popupSymbolAt(startX, startY)
                    if (symbol == null) {
                        dismissSymbolPopup()
                    } else {
                        activePointer = event.getPointerId(0)
                        pressedKey = "SYMBOL_POPUP"
                        popupSelection = symbol
                        invalidate()
                    }
                    // Never pass a popup dismissal or selection through to a key beneath it.
                    return true
                }
                if (startY < topPadding || startY >= gridBottom()) {
                    // Only a gesture that BEGINS on a toolbar can activate it.
                    // A key flick finishing in either strip never triggers a shortcut.
                    val stamp = clipboardTimestamp
                    if (startY < topPadding && stamp != null &&
                        clipboardBounds.contains(startX, startY)
                    ) {
                        activePointer = event.getPointerId(0)
                        pressedKey = "PASTE"
                        pressedClipboardTimestamp = stamp
                    } else {
                        val hit = toolbarBounds.entries.firstOrNull {
                            it.value.contains(startX, startY)
                        }
                        if (hit != null) {
                            activePointer = event.getPointerId(0)
                            pressedKey = hit.key
                        }
                    }
                    invalidate()
                    return true
                }
                if (cellH <= 0f) return true
                activePointer = event.getPointerId(0)

                val startRow = ((startY - topPadding) / cellH)
                    .toInt().coerceIn(0, currentRows.lastIndex)
                val startCol = findColumn(startRow, startX)
                val label = currentRows[startRow][startCol]
                pressedKey = label

                if (!latin && !emojiMode) {
                    previewChoices = choicesForKey(label)
                    previewAnchorX = (startCol + 0.5f) * width / currentRows[startRow].size
                    previewAnchorY = topPadding + (startRow + 0.5f) * cellH
                }
                if (label == "SPACE") {
                    postDelayed(spaceHold, 350L)
                } else if (label == "." && latinMode && !emojiMode) {
                    postDelayed(periodHold, 350L)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(activePointer)
                if (index < 0 || pressedKey == null) return true
                if (symbolPopupOpen && (periodLongPressed || pressedKey == "SYMBOL_POPUP")) {
                    popupSelection = popupSymbolAt(event.getX(index), event.getY(index))
                    invalidate()
                    return true
                }
                val dx = event.getX(index) - startX
                val dy = event.getY(index) - startY
                if (abs(dx) > dp(12) || abs(dy) > dp(12)) {
                    if (pressedKey == "SPACE") removeCallbacks(spaceHold)
                    if (pressedKey == ".") removeCallbacks(periodHold)
                }
                val direction = flickDirection(dx, dy)
                if (direction != previewDirection) {
                    previewDirection = direction
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (symbolPopupOpen && (periodLongPressed || pressedKey == "SYMBOL_POPUP")) {
                    val wasHold = periodLongPressed
                    val correctPointer = event.getPointerId(event.actionIndex) == activePointer
                    val symbol = if (correctPointer) popupSymbolAt(event.x, event.y) else null
                    clearGesture()
                    if (symbol != null) commitPopupSymbol(symbol)
                    else if (!wasHold || !correctPointer) dismissSymbolPopup()
                    // Releasing the initial hold below the panel leaves it open
                    // for a subsequent tap. It never inserts a period.
                    invalidate()
                    return true
                }
                val label = pressedKey
                val wasLongPress = spaceLongPressed || periodLongPressed
                val direction = flickDirection(event.x - startX, event.y - startY)
                val correctPointer = event.getPointerId(event.actionIndex) == activePointer
                val pasteStamp = pressedClipboardTimestamp
                val validPasteTap = label == "PASTE" && pasteStamp != null &&
                    pasteStamp == clipboardTimestamp && clipboardBounds.contains(event.x, event.y)
                val validToolbarTap = label != null &&
                    toolbarBounds[label]?.contains(event.x, event.y) == true
                clearGesture()
                if (label != null && correctPointer && !wasLongPress) {
                    when {
                        label == "PASTE" -> {
                            if (validPasteTap && pasteStamp != null) pasteClipboard(pasteStamp)
                            refreshClipboard()
                        }
                        label.startsWith("TOOL_") -> {
                            if (validToolbarTap) {
                                handleToolbarAction(label)
                                if (label == "TOOL_PASTE") refreshClipboard()
                            }
                        }
                        else -> handleKey(label, direction)
                    }
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == activePointer) {
                    clearGesture()
                    dismissSymbolPopup()
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                clearGesture()
                dismissSymbolPopup()
                invalidate()
                return true
            }
        }

        return true
    }

    }

    private fun flickDirection(dx: Float, dy: Float): String {
        val threshold = dp(18).toFloat()
        return when {
            abs(dx) > abs(dy) && abs(dx) > threshold -> if (dx < 0) "left" else "right"
            abs(dy) > threshold -> if (dy < 0) "up" else "down"
            else -> ""
        }
    }

    private fun flickIndex(direction: String): Int = when (direction) {
        "left" -> 1
        "up" -> 2
        "right" -> 3
        "down" -> 4
        else -> 0
    }

    private val punctuationChoices = listOf("、", "。", "?", "!", "・")

    // Unicode-equivalent katakana, including U+1B001 → U+1B121 (archaic YE).
    // Only kana bases are shifted. Chon U+0313, combining voicing marks,
    // prolonged-vowel marks, punctuation, and other characters are unchanged.
    private fun toKatakana(text: String): String = buildString {
        var i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            val converted = when (cp) {
                in 0x3041..0x3096, in 0x309D..0x309E -> cp + 0x60
                0x1B001 -> 0x1B121
                else -> cp
            }
            appendCodePoint(converted)
            i += Character.charCount(cp)
        }
    }

    private fun choicesForKey(label: String): List<String?>? = when (label) {
        "DIACRITICS" -> listOf("", "゛", "小", "゜", "◌\u0313")
        "PUNCTUATION" -> punctuationChoices
        else -> kanaMap[label]?.let { choices ->
            if (katakanaMode) choices.map { toKatakana(it) } else choices
        }
    }

    private fun insertText(text: String) {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)?.toString().orEmpty()
        if (ic.commitText(text, 1)) {
            rememberEdit(selected, text)
        }
    }

    private fun clearEditHistory() {
        undoHistory.clear()
        redoHistory.clear()
    }

    private fun cursorSignature(): CursorSignature? {
        val ic = currentInputConnection ?: return null
        // Store fingerprints, not extra surrounding text, to guard redo after a
        // manual cursor move or an edit made outside this keyboard.
        val before = ic.getTextBeforeCursor(48, 0)?.toString() ?: return null
        val after = ic.getTextAfterCursor(48, 0)?.toString() ?: return null
        return CursorSignature(before.hashCode(), before.length, after.hashCode(), after.length)
    }

    private fun rememberEdit(previous: String, replacement: String) {
        if (hideClipboardPreview()) {
            clearEditHistory()
            lastTypedText = null
            return
        }
        redoHistory.clear()
        if (previous == replacement) return
        if (replacement.isNotEmpty()) lastTypedText = replacement
        undoHistory.add(previous to replacement)
        if (undoHistory.size > 100) undoHistory.removeAt(0)
    }

    private fun replacePreviousText(previous: String, replacement: String) {
        val ic = currentInputConnection ?: return
        if (previous.isEmpty() || !ic.getSelectedText(0).isNullOrEmpty()) return
        if (ic.getTextBeforeCursor(previous.length, 0)?.toString() != previous) return

        // InputConnection lengths here are UTF-16 code units. A matched complete
        // string such as 𛀁 + U+0313 is therefore removed without splitting it.
        ic.beginBatchEdit()
        try {
            if (!ic.deleteSurroundingText(previous.length, 0)) return
            if (replacement.isNotEmpty() && !ic.commitText(replacement, 1)) {
                ic.commitText(previous, 1)
                return
            }
            rememberEdit(previous, replacement)
        } finally {
            ic.endBatchEdit()
        }
    }

    private fun deletePreviousCharacter() {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)?.toString().orEmpty()
        if (selected.isNotEmpty()) {
            if (ic.commitText("", 1)) rememberEdit(selected, "")
            return
        }

        val before = ic.getTextBeforeCursor(64, 0)?.toString().orEmpty()
        if (before.isEmpty()) return
        val start = if (Build.VERSION.SDK_INT >= 24) {
            val breaks = android.icu.text.BreakIterator.getCharacterInstance()
            breaks.setText(before)
            breaks.last()
            breaks.previous().coerceAtLeast(0)
        } else {
            // API 23 fallback: consume combining marks with their base character.
            // This also preserves supplementary characters such as U+1B001.
            var i = before.length
            while (i > 0) {
                val cp = Character.codePointBefore(before, i)
                i -= Character.charCount(cp)
                val type = Character.getType(cp)
                if (type != Character.NON_SPACING_MARK.toInt() &&
                    type != Character.COMBINING_SPACING_MARK.toInt() &&
                    type != Character.ENCLOSING_MARK.toInt()) break
            }
            i
        }
        replacePreviousText(before.substring(start), "")
    }

    private fun undo() {
        val ic = currentInputConnection ?: return
        if (undoHistory.isEmpty() || !ic.getSelectedText(0).isNullOrEmpty()) return
        val (deleted, inserted) = undoHistory.last()
        if (inserted.isNotEmpty() &&
            ic.getTextBeforeCursor(inserted.length, 0)?.toString() != inserted) {
            clearEditHistory()
            return
        }
        ic.beginBatchEdit()
        try {
            if (inserted.isNotEmpty() && !ic.deleteSurroundingText(inserted.length, 0)) return
            if (deleted.isNotEmpty() && !ic.commitText(deleted, 1)) {
                if (inserted.isNotEmpty()) ic.commitText(inserted, 1)
                return
            }
            undoHistory.removeAt(undoHistory.lastIndex)
        } finally {
            ic.endBatchEdit()
        }
        redoHistory.add(RedoEdit(deleted, inserted, cursorSignature()))
    }

    private fun redo() {
        val ic = currentInputConnection ?: return
        if (hideClipboardPreview()) return
        // Redo takes priority. With no pending redo, repeat the latest
        // nonempty text insertion in the current editor (never a deletion).
        if (redoHistory.isEmpty()) {
            lastTypedText?.let { insertText(it) }
            return
        }
        if (!ic.getSelectedText(0).isNullOrEmpty()) return
        val entry = redoHistory.last()
        val signature = cursorSignature()
        if ((entry.signature != null && signature != null && signature != entry.signature) ||
            (entry.previous.isNotEmpty() &&
                ic.getTextBeforeCursor(entry.previous.length, 0)?.toString() != entry.previous)
        ) {
            clearEditHistory()
            return
        }
        ic.beginBatchEdit()
        try {
            if (entry.previous.isNotEmpty() &&
                !ic.deleteSurroundingText(entry.previous.length, 0)) return
            if (entry.replacement.isNotEmpty() && !ic.commitText(entry.replacement, 1)) {
                if (entry.previous.isNotEmpty()) ic.commitText(entry.previous, 1)
                return
            }
            redoHistory.removeAt(redoHistory.lastIndex)
            undoHistory.add(entry.previous to entry.replacement)
            if (entry.replacement.isNotEmpty()) lastTypedText = entry.replacement
            if (undoHistory.size > 100) undoHistory.removeAt(0)
        } finally {
            ic.endBatchEdit()
        }
    }

    private fun handleKey(label: String, direction: String) {
        if (label == "☺︎記" && !emojiMode) {
            emojiMode = true
            setInputView(onCreateInputView())
            return
        }

        if (emojiMode) {
            when (label) {
                "RETURN" -> {
                    emojiMode = false
                    setInputView(onCreateInputView())
                }
                "SPACE" -> insertText(" ")
                "⌫" -> deletePreviousCharacter()
                else -> insertText(label)
            }
            return
        }
        val ic = currentInputConnection ?: return

        when (label) {
            "MODE" -> {
                // Three persistent script modes: あ → ア → A → あ.
                when {
                    latinMode -> {
                        latinMode = false
                        katakanaMode = false
                    }
                    katakanaMode -> {
                        katakanaMode = false
                        latinMode = true
                    }
                    else -> katakanaMode = true
                }
                setInputView(onCreateInputView())
            }

            "SPACE" -> insertText(if (!latinMode) "\u2002" else " ")

            "," -> insertText(",")

            "." -> insertText(".")

            "⇧" -> {
                if (latinMode) {
                    val now = android.os.SystemClock.uptimeMillis()

                    if (capsLock) {
                        capsLock = false
                        latinShift = false
                        lastShiftTapTime = 0L
                    } else if (latinShift) {
                        if (
                            lastShiftTapTime != 0L &&
                            now - lastShiftTapTime < 400
                        ) {
                            capsLock = true
                            latinShift = false
                            lastShiftTapTime = 0L
                        } else {
                            latinShift = false
                            lastShiftTapTime = 0L
                        }
                    } else if (
                        lastShiftTapTime != 0L &&
                        now - lastShiftTapTime < 400
                    ) {
                        capsLock = true
                        latinShift = false
                        lastShiftTapTime = 0L
                    } else {
                        latinShift = true
                        lastShiftTapTime = now
                    }
                }
            }

            "↵" -> {
                clearEditHistory()
                sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
            }

            "⌫" -> deletePreviousCharacter()

            "◂" -> moveCursor(KeyEvent.KEYCODE_DPAD_LEFT)

            "▸" -> moveCursor(KeyEvent.KEYCODE_DPAD_RIGHT)

            "UNDO" -> undo()

            "PUNCTUATION" -> insertText(punctuationChoices[flickIndex(direction)])

            "DIACRITICS" -> {
                when (direction) {
                    "left" -> transformPrevious("dakuten")
                    "right" -> transformPrevious("handakuten")
                    "up" -> transformPrevious("small")
                    "down" -> transformPrevious("chon")
                    else -> cyclePrevious()
                }
            }

            else -> {
                if (latinMode) {
                    if (label.length == 1 && label[0].isLetter()) {
                        val output = if (latinShift || capsLock) {
                            label.uppercase()
                        } else {
                            label.lowercase()
                        }

                        insertText(output)

                        if (!capsLock) {
                            latinShift = false
                            lastShiftTapTime = 0L
                        }
                    }
                } else {
                    val chars = kanaMap[label] ?: listOf(label)
                    val index = flickIndex(direction)
                    val output = chars.getOrElse(index) { chars[0] }

                    insertText(if (katakanaMode) toKatakana(output) else output)
                }
            }
        }
    }

    
    private fun modifierContext(): String? {
        val ic = currentInputConnection ?: return null
        if (!ic.getSelectedText(0).isNullOrEmpty()) return null
        return ic.getTextBeforeCursor(8, 0)?.toString()
    }

    private fun transformEdit(before: String, kind: String): Pair<String, String>? {
        val mapping = when (kind) {
            "dakuten" -> voicedKana
            "handakuten" -> semiVoicedKana
            "small" -> smallKana
            "chon" -> chonKana
            else -> return null
        }
        val bothScripts = mapping + mapping.entries.associate {
            toKatakana(it.key) to toKatakana(it.value)
        }
        val previous = bothScripts.keys.sortedByDescending { it.length }
            .firstOrNull { before.endsWith(it) } ?: return null
        val replacement = bothScripts[previous] ?: return null
        return previous to replacement
    }

    private fun cycleEdit(before: String): Pair<String, String>? {
        val bothScripts = diacriticCycles + diacriticCycles.map { cycle ->
            cycle.map { toKatakana(it) }
        }
        val candidates = bothScripts.flatten().distinct().sortedByDescending { it.length }
        val previous = candidates.firstOrNull { before.endsWith(it) } ?: return null
        val cycle = bothScripts.firstOrNull { previous in it } ?: return null
        val index = cycle.indexOf(previous)
        return previous to cycle[(index + 1) % cycle.size]
    }

    private fun transformPrevious(kind: String) {
        val before = modifierContext() ?: return
        val (previous, replacement) = transformEdit(before, kind) ?: return
        replacePreviousText(previous, replacement)
    }

    private fun cyclePrevious() {
        val before = modifierContext() ?: return
        val (previous, replacement) = cycleEdit(before) ?: return
        replacePreviousText(previous, replacement)
    }

    // Each row is tap, left, up, right, down.
    private val kanaMap = mapOf(
        "あ" to listOf("あ", "い", "う", "え", "お"),
        "か" to listOf("か", "き", "く", "け", "こ"),
        "さ" to listOf("さ", "し", "す", "せ", "そ"),
        "た" to listOf("た", "ち", "つ", "て", "と"),
        "な" to listOf("な", "に", "ぬ", "ね", "の"),
        "は" to listOf("は", "ひ", "ふ", "へ", "ほ"),
        "ま" to listOf("ま", "み", "む", "め", "も"),
        "や" to listOf("や", "ー", "ゆ", "𛀁", "よ"),
        "ら" to listOf("ら", "り", "る", "れ", "ろ"),
        "わ" to listOf("わ", "ゐ", "ん", "ゑ", "を")
    )

    // Experimental encoding used by Uchinaa Sans: kana + U+0313.
    private val chonMark = "\u0313"
    private val glottalizableKana = listOf(
        "か", "き", "く", "け", "こ", "た", "ち", "て", "と", "め", "も",
        "や", "ゆ", "よ", "わ", "ゐ", "ゑ", "ん", "𛀁"
    )

    private val chonKana: Map<String, String> = buildMap {
        for (kana in glottalizableKana) {
            put(kana, kana + chonMark)
            put(kana + chonMark, kana)
        }
        // Support adding or removing chon AFTER typing an entire supported digraph.
        // If a mark is needed, it belongs on the full-sized initial kana.
        val digraphs = listOf(
            "く" to "ゎ", "く" to "ぃ", "く" to "ぇ",
            "て" to "ぃ", "と" to "ぅ",
            "ち" to "ゃ", "ち" to "ゅ", "ち" to "ぇ", "ち" to "ょ"
        )
        for ((base, tail) in digraphs) {
            val plain = base + tail
            val marked = base + chonMark + tail
            put(plain, marked)
            put(marked, plain)
        }
    }

    private fun bidirectional(pairs: List<Pair<String, String>>): Map<String, String> = buildMap {
        for ((plain, modified) in pairs) {
            put(plain, modified)
            put(modified, plain)
        }
    }

    private val voicedPairs = listOf(
        "か" to "が", "き" to "ぎ", "く" to "ぐ", "け" to "げ", "こ" to "ご",
        "さ" to "ざ", "し" to "じ", "す" to "ず", "せ" to "ぜ", "そ" to "ぞ",
        "た" to "だ", "ち" to "ぢ", "つ" to "づ", "て" to "で", "と" to "ど",
        "は" to "ば", "ひ" to "び", "ふ" to "ぶ", "へ" to "べ", "ほ" to "ぼ"
    )
    private val semiVoicedPairs = listOf(
        "は" to "ぱ", "ひ" to "ぴ", "ふ" to "ぷ", "へ" to "ぺ", "ほ" to "ぽ",
        // /N̥/ is a hiragana N followed by COMBINING KATAKANA-HIRAGANA SEMI-VOICED SOUND MARK.
        "ん" to "ん\u309A"
    )
    private val smallPairs = listOf(
        "あ" to "ぁ", "い" to "ぃ", "う" to "ぅ", "え" to "ぇ", "お" to "ぉ",
        "や" to "ゃ", "ゆ" to "ゅ", "よ" to "ょ", "つ" to "っ", "わ" to "ゎ"
    )

    private val voicedKana = bidirectional(voicedPairs) + mapOf(
        "ぱ" to "ば", "ぴ" to "び", "ぷ" to "ぶ", "ぺ" to "べ", "ぽ" to "ぼ"
    )
    private val semiVoicedKana = bidirectional(semiVoicedPairs) + mapOf(
        "ば" to "ぱ", "び" to "ぴ", "ぶ" to "ぷ", "べ" to "ぺ", "ぼ" to "ぽ"
    )
    private val smallKana = bidirectional(smallPairs)

    // Tapping the modifier key cycles the variants of the preceding full-sized kana.
    // Directional flicks select the corresponding transformation directly.
    private val diacriticCycles: List<List<String>> = kanaMap.values
        .flatten().distinct().map { base ->
            if (base == "ん") {
                listOf("ん", "ん\u0313", "ん\u309A")
            } else {
                listOfNotNull(
                    base,
                    smallPairs.firstOrNull { it.first == base }?.second,
                    voicedPairs.firstOrNull { it.first == base }?.second,
                    semiVoicedPairs.firstOrNull { it.first == base }?.second,
                    if (base in glottalizableKana) base + chonMark else null
                )
            }
        }.filter { it.size > 1 }
}
