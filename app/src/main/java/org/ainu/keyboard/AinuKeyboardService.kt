package org.ainu.keyboard

import android.inputmethodservice.InputMethodService
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.widget.PopupWindow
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
import android.os.Build
import android.view.inputmethod.EditorInfo
import kotlin.math.abs

class AinuKeyboardService : InputMethodService() {

    private var latinMode = false
    private var latinShift = false
    private var capsLock = false
    private var lastShiftTapTime = 0L
    private var numberMode = false
    private var emojiMode = false
    private var returnToLatin = false
    private val undoHistory = mutableListOf<Pair<String, String>>()
    private var activeKeyboard: KeyboardView? = null
    private var keyboardVisible = false

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        // Never undo text entered into a different input field.
        undoHistory.clear()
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

    // Four-row modes share the same height; emoji has more rows.
    // Keep the 54 dp toolbar permanently below the keys for full-size flick previews.
    private fun keyAreaHeight(): Int = dp((if (emojiMode) 300 else 250) + 4)
    private fun toolbarHeight(): Int = dp(54)
    private fun keyboardHeight(): Int = keyAreaHeight() + toolbarHeight()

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

    private fun pasteClipboard() {
        val ic = currentInputConnection ?: return
        // For ordinary plain text, use the same insertion/undo path as typing.
        // Never read/store the contents of flagged sensitive clips for preview or undo.
        if (!hideClipboardPreview()) {
            val manager = clipboardManager()
            val plainText = runCatching {
                val description = manager?.primaryClipDescription
                if (manager == null || description == null || isSensitiveClip(description)) {
                    null
                } else {
                    val clip = manager.primaryClip
                    if (clip != null && clip.itemCount == 1 && !isSensitiveClip(clip.description)) {
                        val item = clip.getItemAt(0)
                        if (item.htmlText == null && item.uri == null && item.intent == null) {
                            item.text?.toString()
                        } else null
                    } else null
                }
            }.getOrNull()
            if (plainText != null) {
                insertText(plainText)
                return
            }
        }
        // Let the editor handle private, rich, or inaccessible clipboard data itself.
        undoHistory.clear()
        ic.performContextMenuAction(android.R.id.paste)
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
        private var clipboardTextPreview: String? = null
        private var clipboardAvailable = false
        private var clipboardListening = false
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
            if (clipboardListening) {
                runCatching { clipboardManager()?.removePrimaryClipChangedListener(clipboardListener) }
            }
            clipboardListening = false
            clipboardTextPreview = null
            clipboardAvailable = false
            invalidate()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            activeKeyboard = this
            if (keyboardVisible) startClipboardUpdates()
        }

        private fun refreshClipboard() {
            clipboardTextPreview = null
            clipboardAvailable = false
            if (!keyboardVisible || !isAttachedToWindow) {
                invalidate()
                return
            }
            val manager = clipboardManager()
            if (manager != null) runCatching {
                val description = manager.primaryClipDescription
                clipboardAvailable = description != null
                if (description != null && !hideClipboardPreview() && !isSensitiveClip(description)) {
                    val clip = manager.primaryClip
                    if (clip != null && clip.itemCount > 0 && !isSensitiveClip(clip.description)) {
                        val text = clip.getItemAt(0).text?.toString()
                        if (!text.isNullOrEmpty()) {
                            // Truncate only the displayed preview; pasting retrieves the entire clip.
                            val count = Character.codePointCount(text, 0, text.length)
                            val end = Character.offsetByCodePoints(text, 0, minOf(count, 64))
                            val snippet = text.substring(0, end).replace(Regex("[\\r\\n\\t]+"), " ").trim()
                            if (snippet.isNotEmpty()) clipboardTextPreview = snippet + if (end < text.length) "…" else ""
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
        private var floatingPreview: PopupWindow? = null
        private var floatingPreviewView: View? = null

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

        
        private val numberRows = listOf(
            listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
            listOf("@", "~", "¥", "_", "=", "-", "+", "(", ")", "/"),
            listOf("☺︎記", "*", "\"", "'", ":", ";", "!", "?", "⌫"),
            listOf("MODE", ",", "SPACE", ".", "↵")
        )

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
                numberMode -> numberRows
                latinMode -> latinRows
                else -> kanaRows
            }
        }

        private fun contentHeight(): Float = minOf(
            keyAreaHeight().toFloat(), (height - toolbarHeight()).coerceAtLeast(0).toFloat()
        )

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val measuredWidth = MeasureSpec.getSize(widthMeasureSpec)
            setMeasuredDimension(measuredWidth, keyboardHeight())
        }

        
        private fun drawModeSwitchKey(
            canvas: Canvas,
            rect: RectF
        ) {
            val chars = listOf("あ", "A", "1")
            val activeChar = when {
                numberMode -> "1"
                latinMode -> "A"
                else -> "あ"
            }

            val sizes = chars.map { char ->
                if (char == "あ") dp(17).toFloat() else dp(19).toFloat()
            }

            paint.textAlign = Paint.Align.CENTER
            paint.isFakeBoldText = false

            val widths = chars.indices.map { i ->
                paint.textSize = sizes[i]
                paint.measureText(chars[i])
            }

            var x = rect.centerX() - widths.sum() / 2f

            for (i in chars.indices) {
                val char = chars[i]
                paint.textSize = sizes[i]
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
            val latin = latinMode || numberMode
            val topPadding = dp(4).toFloat()
            val rowH = (contentHeight() - topPadding) / currentRows.size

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
                        "RETURN" -> if (returnToLatin) "ABC" else "あいう"
                        "MODE" -> "あA1"
                        "⇧" -> if (capsLock || latinShift) "⇪" else "⇧"
                        else -> if (latinMode && label.length == 1 && label[0].isLetter()) {
                            if (latinShift || capsLock) label.uppercase() else label.lowercase()
                        } else {
                            label
                        }
                    }

                    paint.color = when {
                        emojiMode && label in listOf(
                            "RETURN", "⌫"
                        ) -> Color.rgb(204, 222, 241)

                        numberMode && label in listOf(
                            "☺︎記", "⌫", "MODE", ",", ".", "↵"
                        ) -> Color.rgb(204, 222, 241)

                        latinMode && label in listOf(
                            "⇧", "⌫", "MODE", ",", ".", "↵"
                        ) -> Color.rgb(204, 222, 241)

                        !latinMode && !numberMode && !emojiMode && label in listOf(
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
            drawClipboardToolbar(canvas)
            drawFlickPreview(canvas)
        }

        private fun drawClipboardToolbar(canvas: Canvas) {
            clipboardBounds.setEmpty()
            val top = contentHeight()
            val availableHeight = height - top
            if (availableHeight <= 0f) return

            // The toolbar doubles as the permanent lower flick-preview clearance. Do
            // not draw a competing clipboard chip underneath an open bottom-row cross.
            if (previewChoices != null &&
                (pressedKey == "DIACRITICS" || pressedKey == "わ" || pressedKey == "PUNCTUATION")
            ) return

            val value = clipboardTextPreview ?: "Paste"
            val enabled = clipboardAvailable
            toolbarPaint.style = Paint.Style.FILL
            toolbarPaint.typeface = if (clipboardTextPreview != null) uchinaaTypeface else Typeface.DEFAULT
            toolbarPaint.textSize = dp(16).toFloat()
            toolbarPaint.textAlign = Paint.Align.LEFT
            val iconSide = dp(22).toFloat()
            val padding = dp(12).toFloat()
            val maxChipWidth = (width - 2 * dp(12)).coerceAtLeast(1).toFloat()
            val minChipWidth = minOf(dp(104).toFloat(), maxChipWidth)
            val chipWidth = (toolbarPaint.measureText(value) + iconSide + 3f * padding)
                .coerceIn(minChipWidth, maxChipWidth)
            val chipHeight = minOf(dp(44).toFloat(), availableHeight - dp(6)).coerceAtLeast(1f)
            val cy = top + availableHeight / 2f
            clipboardBounds.set(
                width / 2f - chipWidth / 2f, cy - chipHeight / 2f,
                width / 2f + chipWidth / 2f, cy + chipHeight / 2f
            )
            val active = pressedKey == "PASTE"
            toolbarPaint.color = when {
                active -> Color.rgb(204, 222, 241)
                enabled -> Color.WHITE
                else -> Color.rgb(239, 242, 247)
            }
            canvas.drawRoundRect(clipboardBounds, dp(13).toFloat(), dp(13).toFloat(), toolbarPaint)
            val ink = if (enabled) Color.rgb(35, 43, 55) else Color.rgb(116, 128, 143)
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

        private fun previewCellWidth(): Float {
            val margin = dp(3).toFloat()
            val horizontalRoom = minOf(previewAnchorX, width - previewAnchorX) - margin
            return minOf(dp(53).toFloat(), horizontalRoom / 1.5f).coerceAtLeast(0f)
        }

        // For the top row, a non-interactive floating window can extend above the IME.
        // If a device does not allow it, the centered compact Canvas preview is the fallback.
        private fun showFloatingTopPreview() {
            if (Build.VERSION.SDK_INT < 29 || previewChoices == null || windowToken == null) return
            val cell = previewCellWidth()
            val margin = dp(3).toFloat()
            if (cell <= 0f || previewAnchorY >= 1.5f * cell + margin) return
            val popupSize = (3f * cell + 2f * margin).toInt().coerceAtLeast(1)
            val content = object : View(this@AinuKeyboardService) {
                override fun onDraw(canvas: Canvas) {
                    super.onDraw(canvas)
                    renderFlickPreview(canvas, width / 2f, height / 2f, cell, cell, cell, cell)
                }
            }
            val popup = PopupWindow(content, popupSize, popupSize, false).apply {
                isTouchable = false
                isOutsideTouchable = false
                isClippingEnabled = false
                // Absolute screen coordinates, not coordinates clamped to the keyboard window.
                setIsLaidOutInScreen(true)
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
                animationStyle = 0
            }
            val location = IntArray(2)
            getLocationOnScreen(location)
            val x = (location[0] + previewAnchorX - popupSize / 2f).toInt()
            val y = (location[1] + previewAnchorY - popupSize / 2f).toInt()
            // Avoid trying to overlap the physical top of the display in landscape, etc.
            if (y < 0) return
            try {
                popup.showAtLocation(this, Gravity.TOP or Gravity.LEFT, x, y)
                floatingPreview = popup
                floatingPreviewView = content
            } catch (_: RuntimeException) {
                // The device or embedding window may disallow a floating preview.
                if (popup.isShowing) popup.dismiss()
                floatingPreview = null
                floatingPreviewView = null
            }
        }

        private fun drawFlickPreview(canvas: Canvas) {
            if (previewChoices == null || floatingPreview?.isShowing == true) return
            val cell = previewCellWidth()
            if (cell <= 0f) return
            val margin = dp(3).toFloat()
            val above = previewAnchorY - margin
            val below = height - previewAnchorY - margin
            // Keep the popup CENTER exactly on the pressed key. Unlike the previous
            // version, never move the center up or down to fit the window.
            // The arm(s) nearest an edge are compressed vertically when necessary.
            val centerH = minOf(cell, minOf(above, below) * 0.75f).coerceAtLeast(0f)
            val upperH = minOf(cell, above - centerH / 2f).coerceAtLeast(0f)
            val lowerH = minOf(cell, below - centerH / 2f).coerceAtLeast(0f)
            if (centerH <= 0f || upperH <= 0f || lowerH <= 0f) return
            renderFlickPreview(canvas, previewAnchorX, previewAnchorY, cell, centerH, upperH, lowerH)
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

        private fun clearGesture() {
            removeCallbacks(spaceHold)
            floatingPreview?.dismiss()
            floatingPreview = null
            floatingPreviewView = null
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
        val latin = latinMode || numberMode
        val topPadding = dp(4).toFloat()
        val cellH = (contentHeight() - topPadding) / currentRows.size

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
                if (startY < topPadding) return true
                if (startY >= contentHeight()) {
                    // The permanent strip is not part of the four-row keyboard grid.
                    if (clipboardBounds.contains(startX, startY)) {
                        activePointer = event.getPointerId(0)
                        pressedKey = "PASTE"
                        invalidate()
                    }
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
                    showFloatingTopPreview()
                }
                if (label == "SPACE") {
                    postDelayed(spaceHold, 350L)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val index = event.findPointerIndex(activePointer)
                if (index < 0 || pressedKey == null) return true
                val dx = event.getX(index) - startX
                val dy = event.getY(index) - startY
                if (pressedKey == "SPACE" && (abs(dx) > dp(12) || abs(dy) > dp(12))) {
                    removeCallbacks(spaceHold)
                }
                val direction = flickDirection(dx, dy)
                if (direction != previewDirection) {
                    previewDirection = direction
                    floatingPreviewView?.invalidate()
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val label = pressedKey
                val wasLongPress = spaceLongPressed
                val direction = flickDirection(event.x - startX, event.y - startY)
                val correctPointer = event.getPointerId(event.actionIndex) == activePointer
                val validPasteTap = label != "PASTE" || clipboardBounds.contains(event.x, event.y)
                clearGesture()
                if (label != null && correctPointer && !wasLongPress && validPasteTap) {
                    handleKey(label, direction)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == activePointer) {
                    clearGesture()
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                clearGesture()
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

    private fun choicesForKey(label: String): List<String?>? = when (label) {
        "DIACRITICS" -> listOf("", "゛", "小", "゜", "◌\u0313")
        "PUNCTUATION" -> punctuationChoices
        else -> kanaMap[label]
    }

    private fun insertText(text: String) {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)?.toString().orEmpty()
        if (ic.commitText(text, 1)) {
            rememberEdit(selected, text)
        }
    }

    private fun rememberEdit(previous: String, replacement: String) {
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
            undoHistory.clear()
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
    }


    private fun handleKey(label: String, direction: String) {
        if (label == "PASTE") {
            pasteClipboard()
            return
        }
        if (label == "☺︎記" && !emojiMode) {
            returnToLatin = latinMode || numberMode
            emojiMode = true
            setInputView(onCreateInputView())
            return
        }

        if (emojiMode) {
            when (label) {
                "RETURN" -> {
                    emojiMode = false
                    latinMode = returnToLatin
                    numberMode = false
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
                when {
                    !latinMode && !numberMode -> {
                        latinMode = true
                        numberMode = false
                    }
                    latinMode && !numberMode -> {
                        latinMode = false
                        numberMode = true
                    }
                    else -> {
                        latinMode = false
                        numberMode = false
                    }
                }
                setInputView(onCreateInputView())
            }

            "SPACE" -> insertText(if (!latinMode && !numberMode) "\u2002" else " ")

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
                undoHistory.clear()
                sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
            }

            "⌫" -> deletePreviousCharacter()

            "◂" -> {
                undoHistory.clear()
                sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_LEFT)
            }

            "▸" -> {
                undoHistory.clear()
                sendDownUpKeyEvents(KeyEvent.KEYCODE_DPAD_RIGHT)
            }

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

                    insertText(output)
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
        val previous = mapping.keys.sortedByDescending { it.length }
            .firstOrNull { before.endsWith(it) } ?: return null
        val replacement = mapping[previous] ?: return null
        return previous to replacement
    }

    private fun cycleEdit(before: String): Pair<String, String>? {
        val candidates = diacriticCycles.flatten().distinct().sortedByDescending { it.length }
        val previous = candidates.firstOrNull { before.endsWith(it) } ?: return null
        val cycle = diacriticCycles.firstOrNull { previous in it } ?: return null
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
