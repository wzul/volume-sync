package dev.wzul.volumesync

import android.content.Context
import android.database.ContentObserver
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Enjin penyegerakan volume.
 *
 * Aliran:
 *  1. Volume peranti berubah (butang fizikal / slider) -> ContentObserver
 *  2. Hantar {"type":"volume","pct":N} ke relay melalui WebSocket
 *  3. Relay siarkan kepada peranti lain dalam bilik yang sama
 *  4. Terima -> set volume media setempat (dengan "suppress" supaya
 *     perubahan itu tidak dihantar semula = tiada gelung)
 */
object SyncEngine {

    private const val TAG = "SyncEngine"
    private const val SUPPRESS_MS = 900L
    private const val RECONNECT_MIN_MS = 1_000L
    private const val RECONNECT_MAX_MS = 30_000L

    data class State(
        val connected: Boolean = false,
        val status: String = "Tidak disambung",
        val peers: Int = 0,
        val room: String = "",
        val server: String = "",
        val lastEvent: String = "",
    )

    fun interface StateListener {
        fun onState(state: State)
    }

    fun interface VolumeListener {
        fun onVolume(level: Int, max: Int)
    }

    private lateinit var appContext: Context
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateListeners = CopyOnWriteArraySet<StateListener>()
    private val volumeListeners = CopyOnWriteArraySet<VolumeListener>()

    @Volatile private var state = State()
    @Volatile private var wantConnected = false
    @Volatile private var suppressUntil = 0L
    private var reconnectAttempt = 0
    private val generation = AtomicInteger(0)

    private var webSocket: WebSocket? = null
    private var relayUrl = ""
    private var room = ""
    private var deviceName = ""
    private var observer: ContentObserver? = null
    private var lastKnownLevel = -1

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            // 0 = tiada had baca; keepalive dikendalikan oleh ping relay.
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
    }

    fun currentState(): State = state

    fun isRunning(): Boolean = wantConnected

    fun addStateListener(listener: StateListener) {
        stateListeners.add(listener)
        listener.onState(state)
    }

    fun removeStateListener(listener: StateListener) {
        stateListeners.remove(listener)
    }

    fun addVolumeListener(listener: VolumeListener) {
        volumeListeners.add(listener)
        val am = audio() ?: return
        listener.onVolume(
            am.getStreamVolume(AudioManager.STREAM_MUSIC),
            am.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
        )
    }

    fun removeVolumeListener(listener: VolumeListener) {
        volumeListeners.remove(listener)
    }

    fun connect(url: String, roomCode: String, name: String) {
        init(appContext)

        val normalized = normalizeUrl(url)
        if (normalized == null) {
            update(state.copy(connected = false, status = "Alamat relay tidak sah"))
            return
        }

        stopSocket()
        relayUrl = normalized
        room = roomCode.trim().uppercase()
        deviceName = name.trim().ifEmpty { "Android" }
        wantConnected = true
        reconnectAttempt = 0
        startObserver()
        update(
            state.copy(
                connected = false,
                peers = 0,
                room = room,
                server = normalized,
                status = "Menyambung…",
                lastEvent = "",
            ),
        )
        openSocket()
    }

    fun disconnect() {
        wantConnected = false
        stopSocket()
        stopObserver()
        update(State(status = "Tidak disambung", server = relayUrl))
    }

    // ---------- WebSocket ----------

    private fun openSocket() {
        if (!wantConnected) return

        val request = try {
            Request.Builder().url(relayUrl).build()
        } catch (e: IllegalArgumentException) {
            wantConnected = false
            update(state.copy(status = "Alamat relay tidak sah"))
            return
        }

        val myGeneration = generation.incrementAndGet()
        update(
            state.copy(
                connected = false,
                status = if (reconnectAttempt == 0) "Menyambung…" else "Cuba semula…",
            ),
        )

        webSocket = httpClient.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (myGeneration != generation.get()) return
                    reconnectAttempt = 0
                    webSocket.send(
                        JSONObject()
                            .put("type", "join")
                            .put("room", room)
                            .put("name", deviceName)
                            .toString(),
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (myGeneration != generation.get()) return
                    handleMessage(text)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (myGeneration != generation.get()) return
                    scheduleReconnect("ditutup ($code)")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (myGeneration != generation.get()) return
                    Log.w(TAG, "WebSocket gagal: ${t.message}")
                    scheduleReconnect(t.message ?: t.javaClass.simpleName)
                }
            },
        )
    }

    private fun scheduleReconnect(reason: String) {
        if (!wantConnected) return
        reconnectAttempt = (reconnectAttempt + 1).coerceAtMost(6)
        val delay = (RECONNECT_MIN_MS shl (reconnectAttempt - 1))
            .coerceAtMost(RECONNECT_MAX_MS)
        update(
            state.copy(
                connected = false,
                peers = 0,
                status = "Terputus — cuba semula dalam ${delay / 1000}s",
                lastEvent = reason,
            ),
        )
        mainHandler.postDelayed(
            {
                if (wantConnected) openSocket()
            },
            delay,
        )
    }

    private fun stopSocket() {
        generation.incrementAndGet()
        webSocket?.close(1000, "berhenti")
        webSocket = null
    }

    private fun handleMessage(text: String) {
        val message = try {
            JSONObject(text)
        } catch (e: Exception) {
            return
        }

        when (message.optString("type")) {
            "joined" -> update(
                state.copy(
                    connected = true,
                    peers = message.optInt("peers", 1),
                    room = message.optString("room", room),
                    status = "Bersambung",
                    lastEvent = "Sertai bilik ${message.optString("room", room)}",
                ),
            )

            "peers" -> update(state.copy(peers = message.optInt("count", 0)))

            "volume" -> {
                val pct = message.optInt("pct", -1)
                if (pct in 0..100) {
                    applyRemoteVolume(pct)
                    update(
                        state.copy(
                            lastEvent = "${message.optString("from", "peranti lain")} → $pct%",
                        ),
                    )
                }
            }

            "error" -> update(
                state.copy(status = "Ralat: ${message.optString("message", "tidak diketahui")}"),
            )
        }
    }

    // ---------- volume ----------

    private fun applyRemoteVolume(pct: Int) {
        val am = audio() ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max <= 0) return

        val level = (pct / 100f * max).roundToInt().coerceIn(0, max)
        lastKnownLevel = level
        suppressUntil = SystemClock.uptimeMillis() + SUPPRESS_MS
        try {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
        } catch (e: SecurityException) {
            Log.w(TAG, "Tidak dibenarkan ubah volume: ${e.message}")
            update(state.copy(status = "Tidak dapat ubah volume (Jangan Ganggu?)"))
        }
        notifyVolume(level, max)
    }

    private fun startObserver() {
        if (observer != null) return
        val am = audio() ?: return
        lastKnownLevel = am.getStreamVolume(AudioManager.STREAM_MUSIC)

        val contentObserver = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) = handleVolumeMaybeChanged()
            override fun onChange(selfChange: Boolean) = handleVolumeMaybeChanged()
        }
        // Semua perubahan Settings.System; kita tapis dengan membandingkan tahap
        // volume, jadi tidak bergantung pada kunci tersembunyi seperti
        // VOLUME_SETTINGS (tidak tersedia dalam SDK awam).
        appContext.contentResolver.registerContentObserver(
            Settings.System.CONTENT_URI,
            true,
            contentObserver,
        )
        observer = contentObserver
    }

    private fun handleVolumeMaybeChanged() {
        val am = audio() ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val level = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (level == lastKnownLevel) return
        lastKnownLevel = level

        notifyVolume(level, max)

        if (!state.connected) return
        if (SystemClock.uptimeMillis() < suppressUntil) return

        val pct = if (max > 0) (level * 100f / max).roundToInt() else 0
        webSocket?.send(JSONObject().put("type", "volume").put("pct", pct).toString())
        update(state.copy(lastEvent = "Dihantar ke bilik: $pct%"))
    }

    private fun stopObserver() {
        observer?.let {
            try {
                appContext.contentResolver.unregisterContentObserver(it)
            } catch (_: Exception) {
                // sudah tidak berdaftar
            }
        }
        observer = null
    }

    private fun notifyVolume(level: Int, max: Int) {
        mainHandler.post {
            volumeListeners.forEach { it.onVolume(level, max) }
        }
    }

    // ---------- util ----------

    private fun audio(): AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private fun update(newState: State) {
        state = newState
        mainHandler.post {
            stateListeners.forEach { it.onState(newState) }
        }
    }

    /** Terima wss://, https://, ws://, http:// atau host sahaja. */
    fun normalizeUrl(raw: String): String? {
        var value = raw.trim()
        if (value.isEmpty()) return null
        value = when {
            value.startsWith("https://", ignoreCase = true) ->
                "wss://" + value.substring(8)
            value.startsWith("http://", ignoreCase = true) ->
                "ws://" + value.substring(7)
            value.startsWith("wss://", ignoreCase = true) ||
                value.startsWith("ws://", ignoreCase = true) -> value
            "://" in value -> return null
            else -> "wss://$value"
        }
        if (!value.contains('.')) return null
        return value
    }
}
