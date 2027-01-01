package org.ainu.keyboard

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class OkinawanEditorActivity : Activity() {

    private lateinit var editor: EditText
    private val drafts by lazy {
        getSharedPreferences("okinawan_editor", Context.MODE_PRIVATE)
    }
    private val handler = Handler(Looper.getMainLooper())
    private val saveTask = Runnable { saveDraft() }
    private val ink = Color.rgb(35, 43, 55)
    private val background = Color.rgb(237, 241, 245)
    private val accent = Color.rgb(204, 223, 239)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        )
        window.statusBarColor = background
        window.navigationBarColor = background
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            window.decorView.systemUiVisibility =
                window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(this@OkinawanEditorActivity.background)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val title = TextView(this).apply {
            text = "うちなーぐち"
            setTextColor(ink)
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
        }
        header.addView(title, LinearLayout.LayoutParams(0, dp(52), 1f))
        title.gravity = Gravity.CENTER_VERTICAL

        val keyboardButton = actionButton("キーボード") {
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showInputMethodPicker()
        }
        header.addView(keyboardButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)))
        root.addView(header, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val customFont = runCatching {
            Typeface.createFromAsset(assets, "fonts/UchinaaSans-Regular.otf")
        }.getOrNull()

        editor = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            gravity = Gravity.TOP or Gravity.START
            setTextColor(ink)
            setHintTextColor(Color.rgb(104, 119, 130))
            textSize = 24f
            hint = "ここに入力…"
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = rounded(Color.WHITE, 12, Color.rgb(204, 213, 221))
            setHorizontallyScrolling(false)
            setSingleLine(false)
            if (customFont != null) typeface = customFont
            setText(drafts.getString("draft", "").orEmpty())
            setSelection(drafts.getInt("cursor", text.length).coerceIn(0, text.length))
        }
        root.addView(editor, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        })

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val buttons = listOf(
            actionButton("コピー") { copyText() },
            actionButton("共有") { shareText() },
            actionButton("消去") { confirmClear() }
        )
        buttons.forEachIndexed { index, button ->
            actions.addView(button, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                if (index != 0) marginStart = dp(8)
            })
        }
        root.addView(actions)
        setContentView(root)
        editor.requestFocus()

        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                handler.removeCallbacks(saveTask)
                handler.postDelayed(saveTask, 400L)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        if (customFont == null) {
            Toast.makeText(this, "Uchinaa Sans を読み込めませんでした。", Toast.LENGTH_LONG).show()
        }
    }

    private fun saveDraft() {
        if (!::editor.isInitialized) return
        drafts.edit()
            .putString("draft", editor.text.toString())
            .putInt("cursor", editor.selectionEnd.coerceAtLeast(0))
            .apply()
    }

    private fun copyText() {
        val text = editor.text.toString()
        if (text.isEmpty()) return
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
            .setPrimaryClip(ClipData.newPlainText("うちなーぐち", text))
        if (android.os.Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, "コピーしました", Toast.LENGTH_SHORT).show()
        }
    }

    private fun shareText() {
        val text = editor.text.toString()
        if (text.isEmpty()) return
        saveDraft()
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "共有"))
    }

    private fun confirmClear() {
        if (editor.text.isEmpty()) return
        AlertDialog.Builder(this)
            .setMessage("すべての文章を消去しますか？")
            .setNegativeButton("キャンセル", null)
            .setPositiveButton("消去") { _, _ ->
                editor.text.clear()
                saveDraft()
            }
            .show()
    }

    private fun actionButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setTextColor(ink)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), 0, dp(8), 0)
            background = rounded(accent, 10)
            setOnClickListener { onClick() }
        }

    private fun rounded(color: Int, radius: Int, stroke: Int? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density + 0.5f).toInt()

    override fun onPause() {
        handler.removeCallbacks(saveTask)
        saveDraft()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(saveTask)
        super.onDestroy()
    }
}
