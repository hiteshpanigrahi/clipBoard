package com.clip.lite

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject

private val SURFACE = Color.parseColor("#000000")
private val CARD = Color.parseColor("#17181C")
private val PINNED = Color.parseColor("#1B2A45")
private val ACCENT = Color.parseColor("#A8C7FA")
private val TEXT = Color.parseColor("#E3E3E8")
private val MUTED = Color.parseColor("#8E9099")

class ClipTile : TileService() {
    override fun onStartListening() {
        qsTile?.apply { state = Tile.STATE_INACTIVE; updateTile() }
    }

    override fun onClick() {
        val open = Runnable {
            startActivityAndCollapse(
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        if (isLocked) unlockAndRun(open) else open.run()
    }
}

data class Clip(val text: String, var pinned: Boolean)

private class Holder(val card: View, val text: TextView, val pin: TextView, val delete: TextView)

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("clips", MODE_PRIVATE) }
    private val clipboard by lazy { getSystemService(CLIPBOARD_SERVICE) as ClipboardManager }
    private val clips = mutableListOf<Clip>()
    private var shown = listOf<Clip>()
    private var query = ""
    private lateinit var sheet: LinearLayout

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun shape(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun ripple(color: Int, radius: Int) = RippleDrawable(
        ColorStateList.valueOf(Color.parseColor("#33FFFFFF")),
        shape(color, radius), shape(Color.WHITE, radius)
    )

    private fun label(value: String, size: Float, color: Int) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
    }

    private fun chip(value: String) = label(value, 13f, ACCENT).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        minHeight = dp(40)
        minWidth = dp(72)
        setPadding(dp(16), 0, dp(16), 0)
        background = ripple(Color.parseColor("#22252D"), 20)
    }

    private fun wide(height: Int = -2) = LinearLayout.LayoutParams(-1, height)

    private val adapter = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(i: Int) = shown[i]
        override fun getItemId(i: Int) = i.toLong()

        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val h = old?.tag as? Holder ?: newCard()
            val clip = shown[i]
            h.text.text = clip.text.take(300)
            h.card.background = ripple(if (clip.pinned) PINNED else CARD, 20)
            h.pin.text = if (clip.pinned) "Unpin" else "Pin"
            h.pin.setOnClickListener {
                clip.pinned = !clip.pinned
                clips.remove(clip)
                clips.add(0, clip)
                save()
            }
            h.delete.setOnClickListener {
                clips.remove(clip)
                save()
            }
            h.card.setOnClickListener { copy(clip) }
            return h.card
        }
    }

    private fun newCard(): Holder {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(12), dp(10))
        }
        val text = label("", 15f, TEXT).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        val actions = LinearLayout(this).apply { gravity = Gravity.END }
        val pin = chip("Pin")
        val delete = chip("Delete")
        actions.addView(pin)
        actions.addView(delete, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) })
        card.addView(text, wide())
        card.addView(actions, wide().apply { topMargin = dp(10) })
        return Holder(card, text, pin, delete).also { card.tag = it }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        overridePendingTransition(0, 0)
        load()
        buildUi()
        refresh()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val outside = View(this).apply { setOnClickListener { close() } }
        root.addView(outside, LinearLayout.LayoutParams(-1, 0, 1f))

        sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), 0)
            val r = dp(28).toFloat()
            background = GradientDrawable().apply {
                setColor(SURFACE)
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setStroke(dp(1), Color.parseColor("#24262E"))
            }
        }
        root.addView(sheet, LinearLayout.LayoutParams(-1, 0, 2f))

        // Drag handle and title: swipe down here to close
        val header = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        header.addView(
            View(this).apply { background = shape(Color.parseColor("#44474F"), 2) },
            LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(12)
                bottomMargin = dp(8)
            }
        )
        val titleRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val title = label("Clipboard", 24f, TEXT).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        titleRow.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        titleRow.addView(chip("Clear Clipboard").apply {
            setOnClickListener {
                clipboard.clearPrimaryClip()
                prefs.edit().remove("last").apply()
                Toast.makeText(context, "Clipboard cleared", Toast.LENGTH_SHORT).show()
            }
        })
        header.addView(titleRow, wide())
        var startY = 0f
        header.setOnTouchListener { _, e ->
            val moved = (e.rawY - startY).coerceAtLeast(0f)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> startY = e.rawY
                MotionEvent.ACTION_MOVE -> sheet.translationY = moved
                MotionEvent.ACTION_UP ->
                    if (moved > dp(100)) close() else sheet.animate().translationY(0f)
                MotionEvent.ACTION_CANCEL -> sheet.animate().translationY(0f)
            }
            true
        }
        sheet.addView(header, wide())

        val search = EditText(this).apply {
            hint = "Search clips"
            textSize = 16f
            setSingleLine()
            setTextColor(TEXT)
            setHintTextColor(MUTED)
            setPadding(dp(20), 0, dp(20), 0)
            background = shape(CARD, 26)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    query = s.toString()
                    refresh()
                }
            })
        }
        sheet.addView(search, wide(dp(52)).apply { topMargin = dp(12); bottomMargin = dp(12) })

        val empty = label("Nothing here yet", 15f, MUTED).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(32), 0, 0)
        }
        val list = ListView(this).apply {
            divider = ColorDrawable(Color.TRANSPARENT)
            dividerHeight = dp(8)
            selector = ColorDrawable(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, 0, 0, dp(16))
        }
        list.adapter = adapter
        list.emptyView = empty
        sheet.addView(empty, wide())
        sheet.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))

        setContentView(root)

        // Slide up
        sheet.alpha = 0f
        sheet.post {
            sheet.translationY = sheet.height.toFloat()
            sheet.alpha = 1f
            sheet.animate().translationY(0f).setDuration(280)
                .setInterpolator(DecelerateInterpolator(2f))
        }
    }

    private fun close() {
        sheet.animate().translationY(sheet.height.toFloat()).setDuration(180).withEndAction {
            finish()
            overridePendingTransition(0, 0)
        }
    }

    override fun onBackPressed() = close()

    // Android 10 only lets the focused app (or keyboard) read the clipboard
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val text = clipboard.primaryClip?.getItemAt(0)?.text?.toString() ?: return
        // "last" stops a deleted clip from coming back on the next open
        if (text.isBlank() || text.length > 100_000 || text == prefs.getString("last", null)) return
        moveToTop(text)
    }

    override fun onStop() {
        super.onStop()
        finish()
    }

    private fun moveToTop(text: String) {
        val pinned = clips.any { it.text == text && it.pinned }
        clips.removeAll { it.text == text }
        clips.add(0, Clip(text, pinned))
        prefs.edit().putString("last", text).apply()
        save()
    }

    private fun copy(clip: Clip) {
        clipboard.setPrimaryClip(ClipData.newPlainText("clip", clip.text))
        moveToTop(clip.text)
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
        close()
    }

    private fun load() {
        val array = JSONArray(prefs.getString("data", "[]"))
        for (i in 0 until array.length()) {
            val o = array.getJSONObject(i)
            clips.add(Clip(o.getString("t"), o.getBoolean("p")))
        }
    }

    private fun save() {
        var unpinned = 0
        clips.removeAll { !it.pinned && ++unpinned > 50 }
        val array = JSONArray()
        clips.forEach { array.put(JSONObject().put("t", it.text).put("p", it.pinned)) }
        prefs.edit().putString("data", array.toString()).apply()
        refresh()
    }

    private fun refresh() {
        shown = clips.filter { it.text.contains(query, ignoreCase = true) }
            .sortedByDescending { it.pinned }
        adapter.notifyDataSetChanged()
    }
}
