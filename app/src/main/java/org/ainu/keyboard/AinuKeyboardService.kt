package org.ainu.keyboard

import android.inputmethodservice.InputMethodService
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.content.Context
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

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        // Never undo text entered into a different input field.
        undoHistory.clear()
    }

    override fun onCreateInputView(): View {
        return KeyboardView().apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp((if (emojiMode) 340 else if (latinMode || numberMode) 300 else 250) + 4)
            )
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private inner class KeyboardView : View(this@AinuKeyboardService) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val uchinaaTypeface = runCatching {
            Typeface.createFromAsset(
                this@AinuKeyboardService.assets,
                "fonts/UchinaaSansPrototype04-Regular.otf"
            )
        }.getOrDefault(Typeface.DEFAULT)
        private val previewPaint = Paint(Paint.ANTI_ALIAS_FLAG)

        private var startX = 0f
        private var startY = 0f
        private var activePointer = -1
        private var pressedKey: String? = null
        private var previewChoices: List<String?>? = null
        private var previewDirection = ""
        private var previewAnchorX = 0f
        private var previewAnchorY = 0f
        private var spaceLongPressed = false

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

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val desiredHeight = dp((if (emojiMode) 340 else if (latinMode || numberMode) 300 else 250) + 4)
            val measuredWidth = MeasureSpec.getSize(widthMeasureSpec)
            setMeasuredDimension(measuredWidth, desiredHeight)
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
            val rowH = (height.toFloat() - topPadding) / currentRows.size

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
            drawFlickPreview(canvas)
        }

        // The popup stays inside this Canvas so edge keys are never clipped by the IME window.
        private fun drawFlickPreview(canvas: Canvas) {
            val choices = previewChoices ?: return
            if (choices.size != 5) return
            val margin = dp(3).toFloat()
            val cell = minOf(
                dp(53).toFloat(), (width - 2 * margin) / 3f,
                (height - 2 * margin) / 3f
            )
            if (cell <= 0f) return
            val reach = cell * 1.5f
            val cx = previewAnchorX.coerceIn(margin + reach, width - margin - reach)
            val cy = previewAnchorY.coerceIn(margin + reach, height - margin - reach)
            // Tap, left, up, right, down; identical to the actual input mappings.
            val offsetsX = floatArrayOf(0f, -1f, 0f, 1f, 0f)
            val offsetsY = floatArrayOf(0f, 0f, -1f, 0f, 1f)
            val selectedIndex = flickIndex(previewDirection)

            for (i in choices.indices) {
                val x = cx + cell * offsetsX[i]
                val y = cy + cell * offsetsY[i]
                val half = cell / 2f - dp(1).toFloat()
                val rect = RectF(x - half, y - half, x + half, y + half)
                val available = choices[i] != null
                val selected = selectedIndex == i && available

                previewPaint.style = Paint.Style.FILL
                previewPaint.color = when {
                    selected -> Color.rgb(53, 100, 160)
                    available -> Color.WHITE
                    else -> Color.rgb(230, 233, 239)
                }
                canvas.drawRoundRect(rect, dp(9).toFloat(), dp(9).toFloat(), previewPaint)
                previewPaint.color = Color.rgb(110, 135, 165)
                previewPaint.style = Paint.Style.STROKE
                previewPaint.strokeWidth = dp(1).coerceAtLeast(1).toFloat()
                canvas.drawRoundRect(rect, dp(9).toFloat(), dp(9).toFloat(), previewPaint)
                previewPaint.style = Paint.Style.FILL

                val value = choices[i] ?: "—"
                previewPaint.typeface = if (available) uchinaaTypeface else Typeface.DEFAULT
                previewPaint.color = when {
                    selected -> Color.WHITE
                    available -> Color.rgb(35, 43, 55)
                    else -> Color.rgb(144, 151, 164)
                }
                previewPaint.textAlign = Paint.Align.CENTER
                previewPaint.textSize = minOf(dp(28).toFloat(), cell * 0.58f)
                val maxTextWidth = cell - dp(9)
                val measured = previewPaint.measureText(value)
                if (measured > maxTextWidth && maxTextWidth > 0) {
                    previewPaint.textSize *= maxTextWidth / measured
                }
                val baseline = y - (previewPaint.ascent() + previewPaint.descent()) / 2f
                canvas.drawText(value, x, baseline, previewPaint)
            }
        }

        private fun clearGesture() {
            removeCallbacks(spaceHold)
            activePointer = -1
            pressedKey = null
            previewChoices = null
            previewDirection = ""
            spaceLongPressed = false
        }

        override fun onDetachedFromWindow() {
            clearGesture()
            super.onDetachedFromWindow()
        }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val currentRows = rows()
        val latin = latinMode || numberMode
        val topPadding = dp(4).toFloat()
        val cellH = (height.toFloat() - topPadding) / currentRows.size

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
                    postDelayed(spaceHold, 500L)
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
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val label = pressedKey
                val wasLongPress = spaceLongPressed
                val direction = flickDirection(event.x - startX, event.y - startY)
                val correctPointer = event.getPointerId(event.actionIndex) == activePointer
                clearGesture()
                if (label != null && correctPointer && !wasLongPress) {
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
        "DIACRITICS" -> {
            val before = modifierContext().orEmpty()
            listOf(
                cycleEdit(before)?.second,
                transformEdit(before, "dakuten")?.second,
                transformEdit(before, "small")?.second,
                transformEdit(before, "handakuten")?.second,
                transformEdit(before, "chon")?.second
            )
        }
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
