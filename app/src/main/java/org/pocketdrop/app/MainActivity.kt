package org.pocketdrop.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.InputFilter
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.concurrent.Executors
import javax.net.ssl.SSLException

class MainActivity : Activity() {
    private val ink = 0xFF121725.toInt()
    private val panel = 0xFF1D2538.toInt()
    private val line = 0xFF333E58.toInt()
    private val white = 0xFFF4F6FF.toInt()
    private val muted = 0xFFAFB7D0.toInt()
    private val mint = 0xFFA7F2D3.toInt()
    private val lavender = 0xFFB5B9FD.toInt()
    private val handler = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("pocket-drop", MODE_PRIVATE) }
    private lateinit var root: LinearLayout
    private lateinit var inbox: LinearLayout
    private lateinit var status: TextView
    private lateinit var sendCard: LinearLayout
    private var pair: Pairing? = null
    private var shared = listOf<Uri>()
    private var sharedText: String? = null
    private var saveItem: DropItem? = null
    private var active = false
    private var busy = false
    private var checking = false
    private var shown = listOf<DropItem>()
    private var recipients = listOf<Pair<String, String>>()
    private var recipient = ""
    private var recipientName = "Choose a device"
    private var remoteName = "Saved device"
    private val host by lazy { PhoneHost.get(this) }
    private var localItems = listOf<DropItem>()
    private var page = 0
    private lateinit var connectCard: LinearLayout
    private lateinit var receiveCard: LinearLayout
    private lateinit var tabs: LinearLayout
    private lateinit var orbit: OrbitView
    private val feedback by lazy { Feedback(this) }
    private var inboxInitialized = false
    private var lastIncoming = emptySet<String>()
    private var connectedBefore = false
    private var unreadDrops = 0
    private var arrivingIds = emptySet<String>()
    private var receiptAnimator: android.animation.ValueAnimator? = null
    private val poll = Runnable { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pair = prefs.getString("pair", null)?.let { runCatching { Pairing.saved(it) }.getOrNull() }
        remoteName = if (pair != null) prefs.getString("remote-name", "Saved device").orEmpty() else "Saved device"
        recipientName = if (pair == null) "Choose a device" else remoteName
        if (pair != null && !prefs.contains("profiles")) {
            val saved = org.json.JSONArray().put(pair!!.json().put("name", remoteName))
            prefs.edit().putString("profiles", saved.toString()).apply()
        }
        saveItem = savedInstanceState?.getString("save-item")?.let { DropItem.parse(JSONObject(it)) }
        @Suppress("DEPRECATION")
        shared = savedInstanceState?.getParcelableArrayList<Uri>("shared") ?: emptyList()
        sharedText = savedInstanceState?.getString("shared-text")
        if (savedInstanceState == null) acceptShare(intent)
        if (shared.isNotEmpty() || sharedText != null) page = 1
        feedback
        screen()
        startForegroundService(Intent(this, ReceiveService::class.java))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!busy) {
            acceptShare(intent)
            if (shared.isNotEmpty() || sharedText != null) {
                page = 1
                applyPage()
            }
            renderSend()
        }
    }

    @Suppress("DEPRECATION")
    private fun acceptShare(intent: Intent) {
        shared = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else -> emptyList()
        }.filter { it.scheme == "content" }.distinct()
        sharedText = if (intent.action == Intent.ACTION_SEND && shared.isEmpty()) {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
        } else null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("save-item", saveItem?.json()?.toString())
        outState.putParcelableArrayList("shared", ArrayList(shared))
        outState.putString("shared-text", sharedText)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        active = true
        if (::orbit.isInitialized) orbit.motion(page == 0)
        refresh()
    }

    override fun onPause() {
        active = false
        receiptAnimator?.cancel()
        if (::tabs.isInitialized && tabs.childCount > 2) {
            tabs.getChildAt(2).scaleX = 1f
            tabs.getChildAt(2).scaleY = 1f
        }
        if (::orbit.isInitialized) orbit.motion(false)
        handler.removeCallbacks(poll)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        work.shutdown()
        feedback.close()
        super.onDestroy()
    }

    private fun screen() {
        val frame = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ink)
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(13), dp(18), dp(9))
        }
        header.addView(text("Pocket Drop", 28f, white, true).apply { letterSpacing = -.04f },
            LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(button("•••") { options() }, LinearLayout.LayoutParams(dp(48), dp(48)))
        frame.addView(header)
        val scroll = ScrollView(this).apply { isFillViewport = true; isVerticalScrollBarEnabled = false }
        root = column(13).apply { setPadding(dp(20), dp(8), dp(20), dp(20)) }
        scroll.addView(root)
        frame.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        tabs = LinearLayout(this).apply {
            setPadding(dp(14), dp(8), dp(14), dp(10))
            gravity = Gravity.CENTER_VERTICAL
        }
        frame.addView(tabs)
        setContentView(frame)

        connectCard = card()
        connectCard.addView(text("Your things.\nAcross devices.", 30f, white, true).apply { letterSpacing = -.025f })
        connectCard.addView(text("A little drop. A lot less hassle.", 14f, muted))
        orbit = OrbitView(this)
        connectCard.addView(orbit, LinearLayout.LayoutParams(-1, dp(165)))
        status = text(if (pair == null) "Ready to pair. Show your QR or scan another device."
            else "Checking $remoteName…", 14f, muted).apply { gravity = Gravity.CENTER }
        connectCard.addView(status)
        val actions = LinearLayout(this)
        actions.addView(button("My QR", mint) { showOwnQr() },
            LinearLayout.LayoutParams(0, dp(52), 1f))
        actions.addView(button("Scan QR", lavender) { scan() },
            LinearLayout.LayoutParams(0, dp(52), 1f).apply { marginStart = dp(9) })
        connectCard.addView(actions)
        connectCard.addView(button("Devices & connections  ›") { connections() })
        root.addView(connectCard)

        sendCard = card()
        renderSend()
        root.addView(sendCard)
        receiveCard = card()
        receiveCard.addView(text("Your inbox", 25f, white, true))
        receiveCard.addView(text("Files stay here until you save them. Text is one tap away.", 14f, muted))
        inbox = column(10)
        receiveCard.addView(inbox)
        root.addView(receiveCard)
        renderInbox(shown)
        applyPage(false)
    }

    private fun options() {
        val names = arrayOf("Paste pairing code", "Devices & connections",
            if (host.address == null) "Start receiving" else "Stop receiving",
            "Sound effects: " + if (feedback.enabled("effects")) "on" else "off",
            "Spoken feedback: " + if (feedback.enabled("voice")) "on" else "off")
        AlertDialog.Builder(this).setTitle("Pocket Drop").setItems(names) { _, which ->
            when (which) {
                0 -> pasteCode()
                1 -> connections()
                2 -> if (host.address == null) {
                    startForegroundService(Intent(this, ReceiveService::class.java))
                    status.text = "Starting receiving…"
                } else {
                    stopService(Intent(this, ReceiveService::class.java))
                    status.text = "Receiving is off."
                }
                3 -> feedback.toggle("effects")
                4 -> feedback.toggle("voice")
            }
        }.show()
    }

    private fun applyPage(animate: Boolean = true) {
        receiptAnimator?.cancel()
        if (page == 2) unreadDrops = 0
        connectCard.visibility = if (page == 0) android.view.View.VISIBLE else android.view.View.GONE
        sendCard.visibility = if (page == 1) android.view.View.VISIBLE else android.view.View.GONE
        receiveCard.visibility = if (page == 2) android.view.View.VISIBLE else android.view.View.GONE
        if (page == 2) renderInbox(shown)
        tabs.removeAllViews()
        for ((index, name) in listOf("Connect", "Send", "Inbox").withIndex()) {
            tabs.addView(button(name, if (page == index) mint else null) {
                page = index
                applyPage()
            }, LinearLayout.LayoutParams(0, dp(49), 1f).apply { marginStart = if (index == 0) 0 else dp(6) })
        }
        updateInboxBadge()
        orbit.motion(active && page == 0)
        if (animate && android.animation.ValueAnimator.areAnimatorsEnabled()) {
            val current = listOf(connectCard, sendCard, receiveCard)[page]
            current.alpha = .4f
            current.translationY = dp(9).toFloat()
            current.animate().alpha(1f).translationY(0f).setDuration(220).start()
        }
    }

    private fun renderSend() {
        sendCard.removeAllViews()
        sendCard.addView(text("Send something good.", 26f, white, true))
        sendCard.addView(text(if (busy) status.text.toString() else "Files, links, text. Straight to your device.", 14f, muted))
        if (busy) {
            sendCard.addView(android.widget.ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(mint)
            }, LinearLayout.LayoutParams(-1, dp(6)))
        }
        sendCard.addView(button("To: $recipientName", lavender) {
            val choices = (if (pair != null) listOf("" to remoteName) + recipients else emptyList()) +
                host.devices().map { "near:" + it.first to it.second }
            if (choices.isEmpty()) { status.text = "Scan a device, or show your QR so it can pair."; return@button }
            AlertDialog.Builder(this).setTitle("Send to")
                .setItems(choices.map { it.second }.toTypedArray()) { _, index ->
                    recipient = choices[index].first
                    recipientName = choices[index].second
                    renderSend()
                }.show()
        }.apply { isEnabled = !busy })
        when {
            shared.isNotEmpty() -> sendCard.addView(text(shared.joinToString("\n") { filename(it) }, 14f, lavender))
            sharedText != null -> {
                val contents = sharedText!!
                sendCard.addView(text(contents.take(600), 14f, lavender).apply {
                    maxLines = 5
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                if (contents.length > 600 || contents.count { it == '\n' } > 4) {
                    sendCard.addView(button("Show more") { compose() })
                }
            }
            else -> sendCard.addView(text("Choose a file, paste text, or pick Pocket Drop from Android’s Share menu.", 14f, muted))
        }
        if (shared.isNotEmpty() || sharedText != null) {
            sendCard.addView(button("Send to $recipientName", mint) { send() }.apply { isEnabled = !busy })
            sendCard.addView(button("Clear") {
                shared = emptyList()
                sharedText = null
                renderSend()
            }.apply { isEnabled = !busy })
        } else {
            sendCard.addView(button("Choose files", mint) {
                val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                startActivityForResult(picker, PICK)
            })
            sendCard.addView(button("Write or paste text") { compose() })
        }
    }

    private fun renderInbox(items: List<DropItem>) {
        if (page != 2) return
        inbox.removeAllViews()
        if (items.isEmpty()) {
            inbox.addView(text(if (pair == null) "Pair to see transfers." else "Nothing waiting yet.", 14f, muted))
            return
        }
        for (item in items) {
            val row = column(6).apply {
                background = shape(0xFF182030.toInt(), 13)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            if (item.kind == "text") {
                val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                header.addView(text(item.name, 12f, muted), LinearLayout.LayoutParams(0, -2, 1f))
                val copy = android.widget.ImageButton(this).apply {
                    setImageResource(R.drawable.ic_copy)
                    contentDescription = "Copy full text"
                    background = RippleDrawable(ColorStateList.valueOf(0x22FFFFFF),
                        shape(Color.TRANSPARENT, 10), shape(Color.WHITE, 10))
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                    setOnClickListener { copyText(item) }
                }
                header.addView(copy, LinearLayout.LayoutParams(dp(48), dp(48)))
                row.addView(header)
                val body = text("Loading…", 15f, white).apply {
                    maxLines = 5
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                row.addView(body)
                val more = button("Show more") { openText(item) }.apply {
                    visibility = android.view.View.GONE
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setTextColor(mint)
                    background = null
                }
                row.addView(more)
                bindText(item, body, more)
                row.setOnLongClickListener {
                    AlertDialog.Builder(this).setTitle("Remove this text?")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Remove") { _, _ ->
                            if (!busy) operation("Removing…", { acknowledge(pair, item) }) {
                                textCache(item).delete()
                                hideItem(item)
                            }
                        }.show()
                    true
                }
            } else {
                row.addView(text(item.name, 15f, white, true))
                row.addView(text(android.text.format.Formatter.formatFileSize(this, item.size), 13f, muted))
                row.addView(button("Save", lavender) { if (!busy) save(item) })
            }
            inbox.addView(row)
            if (active && page == 2 && item.id in arrivingIds &&
                android.animation.ValueAnimator.areAnimatorsEnabled()) {
                row.alpha = 0f
                row.translationY = dp(14).toFloat()
                row.animate().alpha(1f).translationY(0f).setDuration(300)
                    .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            }
        }
        arrivingIds = emptySet()
    }

    private fun compose() {
        inputDialog("Send text", "Paste a link or write a note", null, sharedText) { contents ->
            if (contents.isNotBlank()) {
                sharedText = contents
                shared = emptyList()
                renderSend()
            }
        }
    }

    private fun pasteCode() = inputDialog("Pair with a device", "Paste its pairing code", 1024, use = ::connect)

    private fun inputDialog(title: String, hint: String, limit: Int?, initial: String? = null, use: (String) -> Unit) {
        val editor = EditText(this).apply {
            this.hint = hint
            filters = if (limit == null) emptyArray() else arrayOf(InputFilter.LengthFilter(limit))
            maxLines = 7
            minLines = if (limit == null) 3 else 1
            isVerticalScrollBarEnabled = true
            if (initial != null) setText(initial)
            setTextColor(white)
            setHintTextColor(muted)
        }
        val container = column(0).apply { setPadding(dp(19), 0, dp(19), 0); addView(editor) }
        AlertDialog.Builder(this).setTitle(title).setView(container).setNegativeButton("Cancel", null)
            .setPositiveButton("Continue") { _, _ -> use(editor.text.toString()) }.show()
    }

    private fun scan() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startActivityForResult(Intent(this, ScanActivity::class.java), QR)
        } else requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == CAMERA && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) scan()
        else if (requestCode == CAMERA) status.text = "Camera access is optional. Use Paste pairing code."
    }

    private fun showOwnQr() {
        startForegroundService(Intent(this, ReceiveService::class.java))
        operation("Starting direct Wi-Fi receiving…", {
            val until = android.os.SystemClock.elapsedRealtime() + 7000
            while (host.address == null && android.os.SystemClock.elapsedRealtime() < until) {
                if (host.error != null) error(host.error!!)
                Thread.sleep(100)
            }
            host.qr()
        }) { code ->
            val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(code,
                com.google.zxing.BarcodeFormat.QR_CODE, 720, 720)
            val pixels = IntArray(720 * 720) { index ->
                if (matrix[index % 720, index / 720]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
            }
            val bitmap = android.graphics.Bitmap.createBitmap(pixels, 720, 720, android.graphics.Bitmap.Config.RGB_565)
            val image = android.widget.ImageView(this).apply {
                setImageBitmap(bitmap)
                adjustViewBounds = true
                setPadding(dp(12), dp(12), dp(12), dp(12))
                setBackgroundColor(android.graphics.Color.WHITE)
                contentDescription = "Pairing QR code for this phone"
            }
            val content = column(9).apply {
                setPadding(dp(14), dp(9), dp(14), dp(9))
                addView(image, LinearLayout.LayoutParams(-1, dp(270)))
                addView(text("Scan this from Pocket Drop on the other phone. Both devices need the same Wi-Fi or hotspot. QR valid for 5 minutes; pairing stays saved.", 14f, muted))
            }
            AlertDialog.Builder(this).setTitle("Pair with this phone").setView(content)
                .setPositiveButton("Done", null)
                .setNeutralButton("Copy code") { _, _ ->
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Pocket Drop pairing", code))
                }.show()
            status.text = "Available at ${host.address}. Direct receiving is active."
        }
    }

    private fun connections() {
        val profiles = org.json.JSONArray(prefs.getString("profiles", "[]"))
        val choices = (0 until profiles.length()).map { profiles.getJSONObject(it) }
        val local = host.devices()
        val names = choices.map { it.optString("name", "Device") + " · " + it.getString("host") } +
            local.map { it.second + " · paired to this phone" }
        if (names.isEmpty()) { status.text = "No saved devices. Scan a QR to connect."; return }
        AlertDialog.Builder(this).setTitle("Saved connections")
            .setItems(names.toTypedArray()) { _, index ->
                if (index < choices.size) {
                    val profile = choices[index]
                    AlertDialog.Builder(this).setTitle(profile.optString("name", "Device"))
                        .setPositiveButton("Use connection") { _, _ ->
                            pair = Pairing.saved(profile.toString())
                            remoteName = profile.optString("name", "Device")
                            recipient = ""
                            recipientName = remoteName
                            prefs.edit().putString("pair", pair!!.json().toString())
                                .putString("remote-name", remoteName).apply()
                            recipients = emptyList()
                            screen()
                            refresh()
                        }.setNeutralButton("Forget") { _, _ ->
                            val remaining = choices.filterNot { it.getString("pin") == profile.getString("pin") }
                            prefs.edit().putString("profiles", org.json.JSONArray(remaining).toString()).apply()
                            if (pair?.pin == profile.getString("pin")) {
                                pair = null
                                prefs.edit().remove("pair").apply()
                                shown = localItems
                                screen()
                            }
                        }.setNegativeButton("Cancel", null).show()
                } else {
                    val peer = local[index - choices.size]
                    AlertDialog.Builder(this).setTitle("Unpair ${peer.second}?")
                        .setPositiveButton("Unpair") { _, _ -> host.forget(peer.first) }
                        .setNegativeButton("Cancel", null).show()
                }
            }.setNegativeButton("Close", null).show()
    }

    private fun connect(code: String) {
        val name = Uri.parse(code).getQueryParameter("name")?.take(60) ?: "Device"
        operation("Pairing with $name…", {
            Transport(Pairing.parse(code)).pair()
        }) { connected ->
            val old = org.json.JSONArray(prefs.getString("profiles", "[]"))
            val profiles = (0 until old.length()).map { old.getJSONObject(it) }
                .filterNot { it.getString("pin") == connected.pin }.toMutableList()
            // Migrate an earlier Ubuntu connection before switching to a phone.
            pair?.let { previous ->
                if (previous.pin != connected.pin && profiles.none { it.getString("pin") == previous.pin }) {
                    profiles.add(previous.json().put("name", remoteName))
                }
            }
            profiles.add(connected.json().put("name", name))
            pair = connected
            feedback.event("connected", "Connected")
            connectedBefore = true
            orbit.celebrate()
            remoteName = name
            recipient = ""
            recipientName = name
            recipients = emptyList()
            prefs.edit().putString("pair", connected.json().toString())
                .putString("remote-name", name).putString("profiles", org.json.JSONArray(profiles).toString()).apply()
            screen()
        }
    }

    private fun refresh() {
        handler.removeCallbacks(poll)
        if (!active) return
        localItems = host.items()
        if (checking || busy) { handler.postDelayed(poll, 1500); return }
        val current = pair
        if (current == null) {
            observeIncoming(localItems)
            orbit.available = host.address != null
            if (host.error != null) status.text = "Receiver: " + host.error
            else if (status.text.startsWith("Starting")) status.text =
                if (host.address != null) "Ready on Wi-Fi. Show My QR to pair." else "Waiting for Wi-Fi…"
            if (shown != localItems) { shown = localItems; renderInbox(shown) }
            handler.postDelayed(poll, 1500)
            return
        }
        checking = true
        work.execute {
            val result = runCatching {
                val transport = Transport(current)
                val delivered = delivered(current)
                val list = transport.list()
                for (item in list.filter { it.id in delivered }) runCatching { transport.acknowledge(item) }
                list.filterNot { it.id in delivered } to transport.devices()
            }
            handler.post {
                checking = false
                if (!active || isDestroyed || pair != current) return@post
                if (!busy) {
                    val incoming = result.getOrNull()?.first.orEmpty() + host.items()
                    localItems = host.items()
                    observeIncoming(incoming)
                    orbit.available = host.address != null
                    result.onSuccess {
                        if (!connectedBefore) { feedback.event("connected", "Connected"); orbit.celebrate() }
                        connectedBefore = true
                        if (status.text.startsWith("Checking") || status.text.startsWith("Can’t reach")) {
                            status.text = "Connected to $remoteName"
                        }
                        val devices = it.second
                        if (devices != recipients) { recipients = devices; renderSend() }
                    }.onFailure {
                        connectedBefore = false
                        status.text = message(it) + if (host.address != null) " Direct receiving is still available." else ""
                    }
                    if (incoming != shown) { shown = incoming; renderInbox(shown) }
                }
                handler.postDelayed(poll, 2500)
            }
        }
    }

    private fun send() {
        val current = pair
        if (!recipient.startsWith("near:") && current == null) {
            status.text = "Scan a device or choose a paired phone under To."
            return
        }
        val destination = recipient
        val destinationName = recipientName
        val selected = shared
        val contents = sharedText
        if (contents != null) {
            operation("Sending text…", {
                staged { temporary ->
                    temporary.writer(Charsets.UTF_8).use { it.write(contents) }
                    sendFile(current, temporary, "Text from phone", "text", fileDigest(temporary), destination)
                }
            }) {
                sharedText = null
                feedback.event("sent", if (destination.startsWith("near:")) "Ready to send" else "Text sent")
                orbit.celebrate()
                android.widget.Toast.makeText(this, "Text sent to $destinationName", android.widget.Toast.LENGTH_SHORT).show()
                status.text = "Text sent to $destinationName."
            }
            return
        }
        operation("Sending ${selected.size} file(s)…", {
            val sent = mutableListOf<Uri>()
            var failure: String? = null
            for (uri in selected) {
                try {
                    val name = filename(uri)
                    staged { temporary ->
                        val digest = contentResolver.openInputStream(uri)?.use { input ->
                            temporary.outputStream().use { output -> streamTo(input, output, MAX_FILE) }
                        } ?: error("Android couldn’t open this file.")
                        sendFile(current, temporary, name, "file", digest, destination)
                    }
                    sent.add(uri)
                } catch (error: Exception) {
                    failure = "${filename(uri)}: ${message(error)}"
                    break
                }
            }
            sent to failure
        }) { (sent, failure) ->
            shared = shared.filterNot { it in sent }
            if (sent.isNotEmpty()) {
                feedback.event("sent", if (destination.startsWith("near:")) "Ready to send" else "Files sent")
                orbit.celebrate()
                android.widget.Toast.makeText(this, "${sent.size} file(s) sent", android.widget.Toast.LENGTH_SHORT).show()
            }
            status.text = "${sent.size} file(s) sent to $destinationName." + (failure?.let { " $it" } ?: "")
        }
    }

    private fun sendFile(current: Pairing?, file: File, name: String, kind: String, digest: String,
                         destination: String): String = if (destination.startsWith("near:")) {
        host.queue(file, name, kind, digest, destination.removePrefix("near:"))
    } else Transport(current ?: error("Choose a device.")).upload(file, name, kind, digest, destination)

    private fun readDrop(current: Pairing?, item: DropItem, output: java.io.OutputStream) {
        if (host.hasLocal(item)) host.readLocal(item, output)
        else Transport(current ?: error("Connect to the sender.")).download(item, output)
    }

    private fun acknowledge(current: Pairing?, item: DropItem) {
        if (host.hasLocal(item)) host.remove(item)
        else if (current != null) {
            delivered(current, item)
            work.execute { runCatching { Transport(current).acknowledge(item) } }
        }
    }

    private fun save(item: DropItem) {
        saveItem = item
        val type = item.mime.takeIf { MIME.matches(it) } ?: "application/octet-stream"
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(type).putExtra(Intent.EXTRA_TITLE, if (item.kind == "text") item.name + ".txt" else item.name), SAVE)
    }

    private fun saveTo(item: DropItem, uri: Uri) {
        val current = pair
        operation("Saving ${item.name}…", {
            staged { temporary ->
                temporary.outputStream().use { readDrop(current, item, it) }
                val output = contentResolver.openOutputStream(uri, "wt") ?: error("Android couldn’t open that destination.")
                output.use { out -> temporary.inputStream().use { it.copyTo(out) } }
            }
            acknowledge(current, item)
        }) {
            status.text = "Saved ${item.name}."
            hideItem(item)
        }
    }

    private fun textCache(item: DropItem): File =
        File(cacheDir, "text-${item.id}-${item.digest}.txt")

    private fun ensureText(item: DropItem, source: Pairing?): File {
        val target = textCache(item)
        if (target.isFile) return target
        val temporary = File.createTempFile("text-", ".part", cacheDir)
        try {
            temporary.outputStream().use { readDrop(source, item, it) }
            check(temporary.renameTo(target)) { "Couldn’t save the text preview." }
            return target
        } finally { temporary.delete() }
    }

    private fun prefix(file: File, count: Int): String = file.reader(Charsets.UTF_8).use { reader ->
        val chars = CharArray(count)
        var size = 0
        while (size < count) {
            val read = reader.read(chars, size, count - size)
            if (read < 0) break
            size += read
        }
        String(chars, 0, size)
    }

    private fun bindText(item: DropItem, body: TextView, more: TextView) {
        val source = pair
        work.execute {
            val result = runCatching { prefix(ensureText(item, source), 601) }
            handler.post {
                if (isDestroyed) return@post
                result.onSuccess { text ->
                    body.text = text.take(600) + if (text.length > 600) "…" else ""
                    more.visibility = if (text.length > 600 || text.count { it == '\n' } > 4)
                        android.view.View.VISIBLE else android.view.View.GONE
                }.onFailure {
                    body.text = "Couldn’t load text. Tap to retry."
                    body.setOnClickListener { bindText(item, body, more) }
                }
            }
        }
    }

    private fun copyText(item: DropItem) {
        val source = pair
        operation("Copying full text…", { ensureText(item, source).readText(Charsets.UTF_8) }) { contents ->
            try {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("Pocket Drop", contents))
                android.widget.Toast.makeText(this, "Copied", android.widget.Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                AlertDialog.Builder(this).setTitle("Too large for Android’s clipboard")
                    .setMessage("The complete text is available. Save it as a text file instead.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Save text") { _, _ -> save(item) }.show()
            }
        }
    }

    private fun openText(item: DropItem) {
        val source = pair
        operation("Opening text…", { ensureText(item, source) }) { file ->
            val content = column(8).apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
            val body = text("", 15f, white)
            val scroll = ScrollView(this).apply { addView(body) }
            content.addView(scroll, LinearLayout.LayoutParams(-1, dp(320)))
            var requested = 0
            val more = button("Show more") {}
            content.addView(more)
            val dialog = AlertDialog.Builder(this).setTitle(item.name).setView(content)
                .setPositiveButton("Close", null).setNeutralButton("Copy") { _, _ -> copyText(item) }
                .setNegativeButton("Save text") { _, _ -> save(item) }.create()
            fun load() {
                more.isEnabled = false
                work.execute {
                    val next = requested + 16384
                    val result = runCatching { prefix(file, next + 1) }
                    handler.post {
                        if (isDestroyed || !dialog.isShowing) return@post
                        result.onSuccess { value ->
                            body.append(value.substring(requested, minOf(value.length, next)))
                            requested = minOf(value.length, next)
                            more.visibility = if (value.length > requested)
                                android.view.View.VISIBLE else android.view.View.GONE
                            more.isEnabled = true
                        }.onFailure {
                            more.text = "Couldn’t read text"
                        }
                    }
                }
            }
            more.setOnClickListener { load() }
            dialog.show()
            load()
        }
    }

    private fun hideItem(item: DropItem) {
        shown = shown.filterNot { it.id == item.id }
        renderInbox(shown)
    }

    private fun delivered(current: Pairing): Set<String> =
        prefs.getStringSet("delivered-${current.pin}", emptySet()).orEmpty()

    private fun delivered(current: Pairing, item: DropItem) {
        val entries = (delivered(current).toList().takeLast(249) + item.id).toSet()
        prefs.edit().putStringSet("delivered-${current.pin}", entries).apply()
    }

    private fun <T> staged(use: (File) -> T): T {
        val file = File.createTempFile("drop-", ".part", cacheDir)
        return try { use(file) } finally { file.delete() }
    }

    private fun <T> operation(label: String, task: () -> T, success: (T) -> Unit) {
        if (busy) return
        busy = true
        status.text = label
        renderSend()
        work.execute {
            val result = runCatching(task)
            handler.post {
                if (isDestroyed) return@post
                busy = false
                result.onSuccess(success).onFailure {
                    val explanation = message(it)
                    status.text = explanation
                    feedback.event("error", "")
                    AlertDialog.Builder(this).setTitle("Let’s reconnect").setMessage(explanation)
                        .setPositiveButton("OK", null).show()
                }
                renderSend()
                refresh()
            }
        }
    }

    private fun observeIncoming(items: List<DropItem>) {
        val ids = items.map { it.id }.toSet()
        val newIds = ids - lastIncoming
        if (inboxInitialized && newIds.isNotEmpty()) {
            feedback.event("received", "")
            arrivingIds = newIds
            if (page != 2) unreadDrops += newIds.size
            updateInboxBadge()
            if (active && page != 2 && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                receiptAnimator?.cancel()
                val target = tabs.getChildAt(2)
                receiptAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 650
                    addUpdateListener {
                        val progress = it.animatedValue as Float
                        val scale = 1f + .10f * kotlin.math.sin(progress * Math.PI.toFloat() * 3f) * (1f - progress)
                        target.scaleX = scale
                        target.scaleY = scale
                    }
                    start()
                }
            }
        }
        lastIncoming = ids
        inboxInitialized = true
    }

    private fun updateInboxBadge() {
        if (!::tabs.isInitialized || tabs.childCount < 3) return
        val tab = tabs.getChildAt(2) as TextView
        tab.text = if (unreadDrops > 0) "Inbox · $unreadDrops" else "Inbox"
        if (page != 2 && unreadDrops > 0) {
            tab.background = RippleDrawable(ColorStateList.valueOf(0x29000000),
                shape(lavender, 12), shape(Color.WHITE, 12))
            tab.setTextColor(ink)
        }
    }

    private fun message(error: Throwable): String = when (error) {
        is SSLException -> "The secure connection failed. Show a fresh QR on the other device and scan it again. " +
            "Both phones need Pocket Drop 2.2 or later."
        is ConnectException, is SocketTimeoutException -> "The other device is unavailable. Open Pocket Drop there, " +
            "check that receiving is on, and connect both devices to the same Wi-Fi. If its Wi-Fi address changed, scan its QR again."
        else -> error.message ?: "The transfer couldn’t finish. Your selection is still here."
    }

    private fun filename(uri: Uri): String = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()?.take(180) ?: "Shared file"

    @Deprecated("Uses Android 10 activity result APIs.")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == SAVE) {
            val item = saveItem
            saveItem = null
            if (resultCode == RESULT_OK && item != null) data?.data?.let { saveTo(item, it) }
            return
        }
        if (resultCode != RESULT_OK || data == null) return
        when (requestCode) {
            QR -> data.getStringExtra("code")?.let(::connect)
            PICK -> {
                val clip = data.clipData
                shared = (if (clip == null) listOfNotNull(data.data) else
                    (0 until clip.itemCount).map { clip.getItemAt(it).uri }).filter { it.scheme == "content" }.distinct()
                sharedText = null
                renderSend()
            }
        }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()

    private fun column(spacing: Int) = object : LinearLayout(this) {
        override fun onViewAdded(child: android.view.View) {
            super.onViewAdded(child)
            if (childCount > 1 && spacing > 0) (child.layoutParams as LayoutParams).topMargin = dp(spacing)
        }
    }.apply { orientation = LinearLayout.VERTICAL }

    private fun card() = column(9).apply {
        background = shape(panel, 19, line)
        setPadding(dp(15), dp(14), dp(15), dp(14))
    }

    private fun shape(fill: Int, radius: Int, outline: Int? = null) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(fill)
        if (outline != null) setStroke(dp(1), outline)
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    private fun button(title: String, accent: Int? = null, action: () -> Unit) =
        text(title, 15f, if (accent == null) white else ink, true).apply {
            minHeight = dp(48)
            gravity = Gravity.CENTER
            isFocusable = true
            setPadding(dp(10), 0, dp(10), 0)
            background = RippleDrawable(ColorStateList.valueOf(0x29000000),
                shape(accent ?: 0xFF303C59.toInt(), 12), shape(Color.WHITE, 12))
            accessibilityDelegate = object : android.view.View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: android.view.View,
                        info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.widget.Button"
                }
            }
            setOnClickListener { action() }
        }

    companion object {
        private const val CAMERA = 20
        private const val QR = 21
        private const val PICK = 22
        private const val SAVE = 23
        private val MIME = Regex("[A-Za-z0-9.+_-]+/[A-Za-z0-9.+_-]+")
    }
}
