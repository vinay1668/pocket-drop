package org.pocketdrop.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import javax.net.ssl.X509KeyManager
import java.security.PrivateKey
import java.security.Principal
import java.security.cert.X509Certificate
import java.net.Socket
import android.util.Log
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

// One persistent, encrypted inbox per phone. No remote can read another peer's queue.
internal class PhoneHost private constructor(private val context: Context) {
    private val prefs = context.getSharedPreferences("phone-host", Context.MODE_PRIVATE)
    private val directory = File(context.filesDir, "phone-drops").apply { mkdirs() }
    private val random = SecureRandom()
    private var invite = ""
    private var expires = 0L
    @Volatile var address: String? = null
        private set
    @Volatile var error: String? = null
        private set
    @Volatile private var listener: SSLServerSocket? = null
    private val workers = Executors.newFixedThreadPool(4)
    private val slots = Semaphore(4)
    private var fingerprint = ""

    private fun secret(bytes: Int = 32): String = android.util.Base64.encodeToString(
        ByteArray(bytes).also(random::nextBytes), android.util.Base64.URL_SAFE or
            android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)

    private fun peers(): JSONObject = JSONObject(prefs.getString("peers", "{}") ?: "{}")
    @Synchronized fun devices(): List<Pair<String, String>> {
        val peers = peers()
        return peers.keys().asSequence().map { it to peers.getJSONObject(it).getString("label") }.toList()
    }
    @Synchronized fun forget(id: String) {
        val next = peers().apply { remove(id) }
        check(prefs.edit().putString("peers", next.toString()).commit())
    }

    @Synchronized fun qr(): String {
        val host = address ?: error(error ?: "Start receiving first.")
        if (invite.isEmpty() || SystemClock.elapsedRealtime() >= expires) {
            invite = secret()
            expires = SystemClock.elapsedRealtime() + 300_000
        }
        return "pocketdrop://pair?host=$host&port=48733&pin=$fingerprint&code=$invite&name=" + URLEncoder.encode(android.os.Build.MODEL, "UTF-8")
    }

    @Synchronized fun start() {
        if (listener != null) return
        error = null
        try {
            val host = Collections.list(NetworkInterface.getNetworkInterfaces()).asSequence()
                .filter { it.isUp && !it.isLoopback && !it.name.startsWith("tun") &&
                    !it.name.startsWith("rmnet") && !it.name.startsWith("ccmni") }
                .sortedBy { if ("wlan" in it.name || "wifi" in it.name || it.name.startsWith("ap")) 0 else 1 }
                .flatMap { Collections.list(it.inetAddresses).asSequence() }
                .filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress }
                ?: error("Connect to Wi-Fi or a hotspot first.")
            val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!keys.containsAlias(KEY)) {
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                    initialize(KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        // Conscrypt signs an already-computed TLS digest through NONEwithECDSA.
                        .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                            KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512).build())
                    generateKeyPair()
                }
            }
            fingerprint = sha256(keys.getCertificate(KEY).encoded)
            val chain = keys.getCertificateChain(KEY).map { it as X509Certificate }.toTypedArray()
            val privateKey = keys.getKey(KEY, null) as PrivateKey
            val manager = object : X509KeyManager {
                override fun getCertificateChain(alias: String?) = if (alias == KEY) chain else null
                override fun getPrivateKey(alias: String?) = if (alias == KEY) privateKey else null
                override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = null
                override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
                override fun getServerAliases(type: String?, issuers: Array<out Principal>?) =
                    if (type == "EC" || type == "EC_EC") arrayOf(KEY) else null
                override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) =
                    if (type == "EC" || type == "EC_EC") KEY else null
            }
            val tls = SSLContext.getInstance("TLS").apply { init(arrayOf(manager), null, random) }
            val socket = tls.serverSocketFactory.createServerSocket(48733, 8, host) as SSLServerSocket
            socket.enabledProtocols = socket.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
            listener = socket
            address = host.hostAddress
            Thread({
                while (listener === socket && !socket.isClosed) {
                    try {
                        val client = socket.accept() as SSLSocket
                        if (!slots.tryAcquire()) { client.close(); continue }
                        workers.execute {
                            try { client.use(::serve) } catch (failure: Exception) {
                                Log.w("PocketDropHost", "Connection failed: ${failure.javaClass.simpleName}: ${failure.message}")
                            }
                            finally { slots.release() }
                        }
                    } catch (_: Exception) { if (!socket.isClosed) error = "Receiving stopped. Restart receiving." }
                }
            }, "PocketDropListener").start()
        } catch (failure: Exception) {
            Log.e("PocketDropHost", "Receiver startup failed", failure)
            error = failure.message ?: "Could not start receiving."
            stop()
        }
    }

    @Synchronized fun stop() {
        runCatching { listener?.close() }
        listener = null
        address = null
        invite = ""
        expires = 0
    }

    @Synchronized private fun authenticate(token: String): String? {
        val digest = sha256(token.toByteArray())
        val peers = peers()
        return peers.keys().asSequence().firstOrNull {
            MessageDigest.isEqual(digest.toByteArray(), peers.getJSONObject(it).getString("digest").toByteArray())
        }
    }

    @Synchronized private fun pair(token: String, name: String): String? {
        if (invite.isEmpty() || SystemClock.elapsedRealtime() >= expires ||
            !MessageDigest.isEqual(invite.toByteArray(), token.toByteArray())) return null
        val credential = secret()
        val next = peers().put(secret(16), JSONObject().put("label", name.take(60))
            .put("digest", sha256(credential.toByteArray())))
        check(prefs.edit().putString("peers", next.toString()).commit())
        invite = ""
        expires = 0
        return credential
    }

    @Synchronized fun items(owner: String = LOCAL): List<DropItem> =
        directory.listFiles().orEmpty().filter { it.extension == "json" }.mapNotNull { metadata ->
            runCatching {
                val json = JSONObject(metadata.readText())
                if (json.getString("owner") != owner) null else DropItem.parse(json)
            }.getOrNull()
        }

    @Synchronized fun hasLocal(item: DropItem): Boolean = items().any { it.id == item.id }

    fun readLocal(item: DropItem, output: OutputStream) {
        val input = synchronized(this) {
            check(hasLocal(item)) { "This drop is no longer available." }
            File(directory, item.id + ".bin").inputStream()
        }
        val digest = input.use { streamTo(it, output, item.size, item.size) }
        check(digest == item.digest) { "Checksum mismatch." }
    }

    @Synchronized fun remove(item: DropItem, owner: String = LOCAL) {
        if (items(owner).none { it.id == item.id }) return
        File(directory, item.id + ".json").delete()
        File(directory, item.id + ".bin").delete()
    }

    fun queue(file: File, name: String, kind: String, digest: String, owner: String): String =
        file.inputStream().use { receive(it, file.length(), name, kind, digest, owner) }

    private fun receive(input: InputStream, size: Long, name: String, kind: String,
                        expected: String, owner: String): String {
        check(kind == "text" || kind == "file") { "Unsupported transfer." }
        check(size in 0L..(if (kind == "text") MAX_TEXT else MAX_FILE)) { "Transfer is too large." }
        check(Regex("[a-f0-9]{64}").matches(expected)) { "Invalid checksum." }
        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        val temporary = File.createTempFile("receiving-", ".part", directory)
        try {
            val digest = temporary.outputStream().use { streamTo(LimitedInput(input, size), it, size, size) }
            check(digest == expected) { "Checksum mismatch." }
            val clean = name.replace('\\', '/').substringAfterLast('/').filter { !it.isISOControl() }
                .take(180).ifBlank { "Shared file" }
            val mime = when {
                kind == "text" -> "text/plain"
                clean.endsWith(".apk", true) -> "application/vnd.android.package-archive"
                else -> java.net.URLConnection.guessContentTypeFromName(clean) ?: "application/octet-stream"
            }
            val item = DropItem(id, clean, mime, size, kind, digest)
            synchronized(this) {
                check(owner == LOCAL || devices().any { it.first == owner }) { "Device was unpaired." }
                val payload = File(directory, "$id.bin")
                check(temporary.renameTo(payload)) { "Could not save the received file." }
                val metadata = File(directory, "$id.json")
                try {
                    val saved = android.util.AtomicFile(metadata)
                    val output = saved.startWrite()
                    try {
                        output.write(item.json().put("owner", owner).toString().toByteArray())
                        saved.finishWrite(output)
                    } catch (failure: Exception) { saved.failWrite(output); throw failure }
                } catch (failure: Exception) { payload.delete(); throw failure }
            }
            return clean
        } finally { temporary.delete() }
    }

    private fun serve(socket: SSLSocket) {
        socket.soTimeout = 25000
        socket.startHandshake()
        val input = BufferedInputStream(socket.inputStream)
        fun line(): String {
            val text = StringBuilder()
            while (true) {
                val byte = input.read()
                check(byte >= 0) { "Incomplete request." }
                if (byte == 10) return text.toString().removeSuffix("\r")
                check(text.length < 8192) { "Header is too long." }
                text.append(byte.toChar())
            }
        }
        val request = line().split(' ')
        check(request.size == 3)
        val headers = mutableMapOf<String, String>()
        var headerBytes = 0
        while (true) {
            val value = line()
            if (value.isEmpty()) break
            headerBytes += value.length
            check(headerBytes < 32768 && ':' in value)
            val key = value.substringBefore(':').lowercase(Locale.ROOT)
            check(key !in headers) { "Repeated header." }
            headers[key] = value.substringAfter(':').trim()
        }
        val output = socket.outputStream
        fun respond(code: Int, value: JSONObject) {
            val bytes = value.toString().toByteArray()
            output.write(("HTTP/1.1 $code Result\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
            output.write(bytes)
            output.flush()
        }
        val token = headers["authorization"].orEmpty().removePrefix("Bearer ")
        val method = request[0]
        val path = request[1]
        if (method == "POST" && path == "/v1/pair") {
            val credential = pair(token, URLDecoder.decode(headers["x-device"] ?: "Android phone", "UTF-8"))
            respond(if (credential == null) 403 else 200, if (credential == null)
                JSONObject().put("error", "Pairing code expired. Show a new QR.") else JSONObject().put("token", credential))
            return
        }
        val owner = authenticate(token)
        if (owner == null) { respond(401, JSONObject().put("error", "Pair this phone again.")); return }
        try {
            when {
                method == "DELETE" && path == "/v1/pair" -> {
                    forget(owner)
                    respond(200, JSONObject().put("ok", true))
                }
                method == "GET" && path == "/v1/devices" ->
                    respond(200, JSONObject().put("devices", JSONArray()))
                method == "GET" && path == "/v1/items" ->
                    respond(200, JSONObject().put("items", JSONArray(items(owner).map { it.json() })))
                method == "POST" && path == "/v1/upload" -> {
                    check("transfer-encoding" !in headers)
                    check(headers["x-recipient"].isNullOrEmpty()) { "Send directly to this device." }
                    val saved = receive(input, headers["content-length"]?.toLongOrNull() ?: -1,
                        URLDecoder.decode(headers["x-name"] ?: "Shared file", "UTF-8"),
                        headers["x-kind"].orEmpty(), headers["x-sha256"].orEmpty(), LOCAL)
                    respond(201, JSONObject().put("saved", saved))
                }
                path.startsWith("/v1/items/") && (method == "GET" || method == "DELETE") -> {
                    val id = path.removePrefix("/v1/items/")
                    val item = items(owner).firstOrNull { it.id == id }
                    if (item == null) { respond(404, JSONObject().put("error", "Transfer not found.")); return }
                    if (method == "DELETE") {
                        remove(item, owner)
                        respond(200, JSONObject().put("ok", true))
                    } else {
                        val source = synchronized(this) { File(directory, item.id + ".bin").inputStream() }
                        source.use {
                            output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
                                "Content-Length: ${item.size}\r\nConnection: close\r\n\r\n").toByteArray())
                            it.copyTo(output)
                            output.flush()
                        }
                    }
                }
                else -> respond(404, JSONObject().put("error", "Transfer not found."))
            }
        } catch (failure: IllegalStateException) {
            respond(400, JSONObject().put("error", failure.message ?: "Invalid transfer."))
        } catch (failure: IllegalArgumentException) {
            respond(400, JSONObject().put("error", failure.message ?: "Invalid request."))
        }
    }

    companion object {
        private const val KEY = "pocket-drop-tls-v2"
        private const val LOCAL = "local"
        @Volatile private var instance: PhoneHost? = null
        fun get(context: Context): PhoneHost = instance ?: synchronized(this) {
            instance ?: PhoneHost(context.applicationContext).also { instance = it }
        }
    }
}

// HTTP senders wait for the response instead of closing the connection.
// End the body at Content-Length so receiving never waits for socket EOF.
private class LimitedInput(private val input: InputStream, private var left: Long) : InputStream() {
    override fun read(): Int {
        if (left == 0L) return -1
        return input.read().also { if (it >= 0) left-- }
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (left == 0L) return -1
        val count = input.read(buffer, offset, minOf(left, length.toLong()).toInt())
        if (count > 0) left -= count
        return count
    }
}

class ReceiveService : Service() {
    @Volatile private var closed = false
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("receiving", "Wi-Fi receiving", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, ReceiveService::class.java).setAction("stop"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        startForeground(101, Notification.Builder(this, "receiving").setSmallIcon(R.drawable.pocket_icon)
            .setContentTitle("Pocket Drop is available").setContentText("Receiving directly over local Wi-Fi")
            .setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop receiving", stop).build()).build())
        if (intent?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        Thread {
            if (!closed) PhoneHost.get(this).start()
            if (closed) PhoneHost.get(this).stop()
            else if (PhoneHost.get(this).address == null) stopSelf()
        }.start()
        return START_NOT_STICKY
    }
    override fun onDestroy() { closed = true; PhoneHost.get(this).stop(); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null
}
