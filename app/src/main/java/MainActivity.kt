package com.clip.lite

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.WindowManager
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.*
import java.io.File
import java.util.concurrent.Executors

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

class MainActivity : Activity() {
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val thumbs = object : LruCache<String, Bitmap>(8 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024
    }
    private val clipboard by lazy { getSystemService(CLIPBOARD_SERVICE) as ClipboardManager }
    private lateinit var store: ClipStore // used only on ioExecutor
    private lateinit var sheet: View
    private var clips = listOf<Clip>()
    private var shown = listOf<Clip>()
    private var query = ""
    private val adapter = ClipAdapter()

    private fun io(block: () -> Unit) {
        try {
            ioExecutor.execute { try { block() } catch (_: Throwable) { } }
        } catch (_: Throwable) {
        }
    }

    private fun ui(block: () -> Unit) {
        main.post {
            if (isFinishing || isDestroyed) return@post
            block()
        }
    }

    private fun change(block: () -> Unit = {}) = io {
        block()
        val latest = store.all()
        ui { clips = latest; filter() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        io { store = ClipStore(applicationContext) }

        sheet = findViewById(R.id.sheet)
        val density = resources.displayMetrics.density
        val r = 28 * density
        sheet.background = GradientDrawable().apply {
            setColor(getColor(R.color.sheet))
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setStroke(density.toInt(), getColor(R.color.stroke))
        }
        val list = findViewById<ListView>(R.id.list)
        list.adapter = adapter
        list.emptyView = findViewById(R.id.empty)
        findViewById<View>(R.id.outside).setOnClickListener { finish() }
        findViewById<View>(R.id.clear).setOnClickListener {
            clearSystemClipboardSafely()
            change { store.clearUnpinned() }
        }
        findViewById<EditText>(R.id.search).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString().orEmpty()
                filter()
            }
        })
        findViewById<View>(R.id.add).setOnClickListener { showAddDialog() }
        swipeToClose(findViewById(R.id.header))
        change()

        sheet.alpha = 0f
        sheet.post {
            sheet.translationY = sheet.height.toFloat()
            sheet.alpha = 1f
            sheet.animate().translationY(0f).setDuration(220)
                .setInterpolator(DecelerateInterpolator(2f))
        }
    }

    private fun swipeToClose(header: View) {
        var startY = 0f
        header.setOnTouchListener { _, e ->
            val moved = (e.rawY - startY).coerceAtLeast(0f)
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> startY = e.rawY
                MotionEvent.ACTION_MOVE -> sheet.translationY = moved
                MotionEvent.ACTION_UP ->
                    if (moved > 100 * resources.displayMetrics.density) finish()
                    else sheet.animate().translationY(0f)
                MotionEvent.ACTION_CANCEL -> sheet.animate().translationY(0f)
            }
            true
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.decorView.post { captureClipboardSafely() }
    }

    private fun clipKey(data: ClipData): String {
        val time = data.description.timestamp
        if (time > 0) return time.toString()
        val item = data.getItemAt(0)
        return "${item.text}|${item.uri}".hashCode().toString()
    }

    private fun captureClipboardSafely() {
        if (isFinishing || isDestroyed) return
        try {
            val data = clipboard.primaryClip ?: return
            if (data.itemCount == 0) return
            val key = clipKey(data)
            change { store.capture(data, key) }
        } catch (_: Throwable) {
        }
    }

    private fun clearSystemClipboardSafely() {
        try {
            clipboard.clearPrimaryClip()
        } catch (_: Throwable) {
            try {
                clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
            } catch (_: Throwable) {
            }
        }
    }

    private fun copy(clip: Clip, plain: Boolean = false) {
        try {
            val image = clip.image
            val data = if (image != null) {
                if (!File(File(filesDir, "clips"), image).isFile) return
                val uri = Uri.parse("content://${ClipStore.AUTHORITY}/$image")
                ClipData.newUri(contentResolver, "Image", uri)
            } else if (!plain && clip.html != null) {
                ClipData.newHtmlText("Clip", clip.text, clip.html)
            } else {
                ClipData.newPlainText("Clip", clip.text)
            }
            clipboard.setPrimaryClip(data)
            val key = try { clipboard.primaryClip?.let { clipKey(it) } } catch (_: Throwable) { null }
            io { store.markSeen(key); store.moveToTop(clip.id) }
            finish()
        } catch (_: Throwable) {
            Toast.makeText(this, "Couldn't copy", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showMenu(anchor: View, clip: Clip) {
        PopupMenu(this, anchor).apply {
            if (clip.image == null) menu.add(Menu.NONE, 1, 1, "Copy as plain text")
            menu.add(Menu.NONE, 2, 2, if (clip.pinned) "Unpin" else "Pin")
            menu.add(Menu.NONE, 3, 3, "Delete")
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> copy(clip, plain = true)
                    2 -> change { store.togglePin(clip.id) }
                    3 -> change { store.delete(clip.id) }
                }
                true
            }
            show()
        }
    }

    private fun showAddDialog() {
        val input = EditText(this).apply {
            hint = "Type or paste text"
            minLines = 3
            maxLines = 6
        }
        fun save(pinned: Boolean) {
            val value = input.text.toString()
            if (value.isNotBlank()) change { store.addText(value, pinned) }
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Add text")
            .setView(input)
            .setPositiveButton("Save") { _, _ -> save(false) }
            .setNeutralButton("Save & pin") { _, _ -> save(true) }
            .setNegativeButton("Cancel", null)
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        input.requestFocus()
    }

    private fun filter() {
        shown = clips.filter { query.isEmpty() || it.text.contains(query, ignoreCase = true) }
        adapter.notifyDataSetChanged()
    }

    private fun loadThumb(view: ImageView, name: String) {
        view.tag = name
        val cached = thumbs.get(name)
        view.setImageBitmap(cached)
        if (cached != null) return
        io {
            val file = File(File(filesDir, "clips"), name)
            val bitmap = decodeSampled(400) { file.inputStream() } ?: return@io
            ui {
                thumbs.put(name, bitmap)
                if (view.tag == name) view.setImageBitmap(bitmap)
            }
        }
    }

    private class ViewHolder(view: View) {
        val text: TextView = view.findViewById(R.id.text)
        val image: ImageView = view.findViewById(R.id.image)
        val pin: ImageView = view.findViewById(R.id.pin)
        val more: TextView = view.findViewById(R.id.more)
    }

    private inner class ClipAdapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: layoutInflater.inflate(R.layout.item_clip, parent, false)
                .also { it.tag = ViewHolder(it) }
            val holder = view.tag as ViewHolder
            val clip = shown[position]
            val image = clip.image
            holder.text.visibility = if (image == null) View.VISIBLE else View.GONE
            holder.image.visibility = if (image == null) View.GONE else View.VISIBLE
            holder.text.text = clip.text.take(500)
            if (image != null) loadThumb(holder.image, image) else {
                holder.image.tag = null
                holder.image.setImageDrawable(null)
            }
            holder.pin.setImageResource(if (clip.pinned) R.drawable.ic_pin else R.drawable.ic_pin_outline)
            holder.pin.imageTintList = ColorStateList.valueOf(
                getColor(if (clip.pinned) R.color.accent else R.color.muted)
            )
            holder.pin.contentDescription = if (clip.pinned) "Unpin" else "Pin"
            holder.pin.setOnClickListener { change { store.togglePin(clip.id) } }
            holder.more.setOnClickListener { showMenu(it, clip) }
            view.setOnClickListener { copy(clip) }
            return view
        }
    }

    override fun finish() {
        super.finish()
        overridePendingTransition(0, 0)
    }

    override fun onStop() {
        super.onStop()
        finish()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        ioExecutor.shutdown() // lets queued writes finish
        thumbs.evictAll()
        super.onDestroy()
    }
}
