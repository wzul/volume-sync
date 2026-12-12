package dev.wzul.volumesync

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.color.MaterialColors
import dev.wzul.volumesync.databinding.ActivityMainBinding
import kotlin.math.roundToInt
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var audio: AudioManager
    private lateinit var prefs: SharedPreferences

    private val stateListener = SyncEngine.StateListener { state -> render(state) }
    private val volumeListener = SyncEngine.VolumeListener { level, max -> renderVolume(level, max) }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val uiObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean, uri: android.net.Uri?) = syncSliderFromDevice()
        override fun onChange(selfChange: Boolean) = syncSliderFromDevice()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        SyncEngine.init(applicationContext)
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        binding.etUrl.setText(
            prefs.getString("url", BuildConfig.DEFAULT_RELAY_URL) ?: BuildConfig.DEFAULT_RELAY_URL,
        )
        binding.etRoom.setText(prefs.getString("room", null) ?: randomRoomCode())
        binding.etName.setText(prefs.getString("name", null) ?: (Build.MODEL ?: "Android"))

        binding.sliderVolume.stepSize = 1f
        binding.sliderVolume.valueFrom = 0f
        binding.sliderVolume.valueTo = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).toFloat()
        syncSliderFromDevice()

        binding.sliderVolume.addOnChangeListener { _, value, fromUser ->
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val level = value.roundToInt()
            binding.tvVolume.text = percentLabel(level, max)
            if (fromUser) {
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
            }
        }

        binding.btnConnect.setOnClickListener {
            if (SyncEngine.isRunning()) stopSync() else startSync()
        }

        binding.tvServerInfo.text = getString(R.string.host_info, BuildConfig.DEFAULT_RELAY_URL)
    }

    override fun onStart() {
        super.onStart()
        SyncEngine.addStateListener(stateListener)
        SyncEngine.addVolumeListener(volumeListener)
        registerUiObserver()
        render(SyncEngine.currentState())
    }

    override fun onStop() {
        SyncEngine.removeStateListener(stateListener)
        SyncEngine.removeVolumeListener(volumeListener)
        unregisterUiObserver()
        super.onStop()
    }

    private fun startSync() {
        val url = binding.etUrl.text?.toString().orEmpty().trim()
        val room = binding.etRoom.text?.toString().orEmpty().trim().uppercase()
        val name = binding.etName.text?.toString().orEmpty().trim()

        if (SyncEngine.normalizeUrl(url) == null) {
            toast("Alamat relay tidak sah")
            return
        }
        if (!room.matches(Regex("[A-Z0-9]{1,16}"))) {
            toast("Kod bilik mesti A-Z / 0-9 (maks 16 aksara)")
            return
        }

        prefs.edit()
            .putString("url", url)
            .putString("room", room)
            .putString("name", name)
            .apply()

        SyncEngine.connect(url, room, name)
        ContextCompat.startForegroundService(this, Intent(this, SyncService::class.java))
        requestNotificationPermission()
    }

    private fun stopSync() {
        SyncEngine.disconnect()
        stopService(Intent(this, SyncService::class.java))
    }

    private fun render(state: SyncEngine.State) {
        binding.tvStatus.text = state.status
        binding.tvPeers.text = if (state.connected) {
            getString(R.string.peers_connected, state.room, state.peers)
        } else {
            getString(R.string.peers_idle, state.room.ifEmpty { "—" })
        }
        binding.tvLast.text = state.lastEvent.ifEmpty {
            state.server.ifEmpty { BuildConfig.DEFAULT_RELAY_URL }
        }

        val running = SyncEngine.isRunning()
        binding.btnConnect.text = if (running) getString(R.string.disconnect) else getString(R.string.connect)
        binding.etUrl.isEnabled = !running
        binding.etRoom.isEnabled = !running
        binding.etName.isEnabled = !running
        val bgAttr = if (state.connected) {
            com.google.android.material.R.attr.colorPrimaryContainer
        } else {
            com.google.android.material.R.attr.colorSurfaceVariant
        }
        val fgAttr = if (state.connected) {
            com.google.android.material.R.attr.colorOnPrimaryContainer
        } else {
            com.google.android.material.R.attr.colorOnSurfaceVariant
        }
        binding.cardStatus.setCardBackgroundColor(MaterialColors.getColor(binding.cardStatus, bgAttr))
        binding.tvStatus.setTextColor(MaterialColors.getColor(binding.tvStatus, fgAttr))
    }

    private fun renderVolume(level: Int, max: Int) {
        if (max <= 0) return
        val safeLevel = level.coerceIn(0, max)
        if (binding.sliderVolume.valueTo != max.toFloat()) {
            binding.sliderVolume.valueTo = max.toFloat()
        }
        if (binding.sliderVolume.value != safeLevel.toFloat()) {
            binding.sliderVolume.value = safeLevel.toFloat()
        }
        binding.tvVolume.text = percentLabel(safeLevel, max)
    }

    private fun percentLabel(level: Int, max: Int): String =
        if (max <= 0) "0%" else "${(level * 100f / max).roundToInt()}%"

    private fun registerUiObserver() {
        try {
            contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, uiObserver)
        } catch (_: Exception) {
            // abaikan
        }
    }

    private fun unregisterUiObserver() {
        try {
            contentResolver.unregisterContentObserver(uiObserver)
        } catch (_: Exception) {
            // abaikan
        }
    }

    private fun syncSliderFromDevice() {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        renderVolume(audio.getStreamVolume(AudioManager.STREAM_MUSIC), max)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun randomRoomCode(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return (1..4).map { alphabet[Random.nextInt(alphabet.length)] }.joinToString("")
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    companion object {
        private const val PREFS = "volume_sync"
    }
}
