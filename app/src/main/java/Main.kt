package com.clip.lite

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject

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

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("clips", MODE_PRIVATE) }
    private val clipboard by lazy { getSystemService(CLIPBOARD_SERVICE) as ClipboardManager }
    private val clips = mutableListOf<Clip>()
    private var shown = listOf<Clip>()
    private var query = ""

    private val adapter = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(i: Int) = shown[i]
        override fun getItemId(i: Int) = i.toLong()

        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val v = old ?: layoutInflater.inflate(R.layout.item, parent, false)
            val clip = shown[i]
            v.findViewById<TextView>(R.id.text).text = clip.text.take(300)
            v.findViewById<Button>(R.id.pin).apply {
                text = if (clip.pinned) "Unpin" else "Pin"
                setOnClickListener {
                    clip.pinned = !clip.pinned
                    clips.remove(clip)
                    clips.add(0, clip)
                    save()
                }
            }
            v.findViewById<Button>(R.id.delete).setOnClickListener {
                clips.remove(clip)
                save()
            }
            v.setOnClickListener { copy(clip) }
            return v
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.overlay)
        load()
        findViewById<ListView>(R.id.list).apply {
            adapter = this@MainActivity.adapter
            emptyView = findViewById(R.id.empty)
        }
        findViewById<View>(R.id.outside).setOnClickListener { finish() }
        findViewById<Button>(R.id.clear).setOnClickListener {
            clipboard.clearPrimaryClip()
            prefs.edit().remove("last").apply()
            Toast.makeText(this, "Clipboard cleared", Toast.LENGTH_SHORT).show()
        }
        findViewById<EditText>(R.id.search).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s.toString()
                refresh()
            }
        })
        refresh()
    }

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
        finish()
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
