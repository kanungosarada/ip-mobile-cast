package com.example.screenshareipcam

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.service.quicksettings.TileService
import android.util.Log
import androidx.core.app.NotificationCompat
import com.pedro.common.ConnectChecker
import com.pedro.rtspserver.RtspServerDisplay
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

enum class AudioMode {
    INTERNAL,
    MICROPHONE,
    NONE
}

class ScreenRtspService : Service(), ConnectChecker {

    companion object {
        const val ACTION_START = "ACTION_START_STREAM"
        const val ACTION_STOP = "ACTION_STOP_STREAM"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_DATA = "EXTRA_DATA"
        const val EXTRA_USERNAME = "EXTRA_USERNAME"
        const val EXTRA_PASSWORD = "EXTRA_PASSWORD"
        const val EXTRA_AUDIO_MODE = "EXTRA_AUDIO_MODE"
        const val EXTRA_WIDTH = "EXTRA_WIDTH"
        const val EXTRA_HEIGHT = "EXTRA_HEIGHT"
        const val EXTRA_FPS = "EXTRA_FPS"
        const val EXTRA_BITRATE = "EXTRA_BITRATE"
        const val EXTRA_KEEP_SCREEN_AWAKE = "EXTRA_KEEP_SCREEN_AWAKE"

        const val RTSP_PORT = 8554
        const val ONVIF_PORT = 8080

        private const val CHANNEL_ID = "screen_rtsp_channel"
        private const val NOTIFICATION_ID = 101
        private const val TAG = "ScreenRtspService"

        @Volatile
        var isRunning = false
            private set

        @Volatile
        var connectedClientsCount = 0
            private set

        @Volatile
        var activeSpecsSummary = ""
            private set

        var clientCountListener: ((Int) -> Unit)? = null
    }

    private var rtspServerDisplay: RtspServerDisplay? = null
    private var onvifServer: OnvifServer? = null
    private var screenWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var baseStreamSummary = ""

    private val mainHandler = Handler(Looper.getMainLooper())
    private val syncClientCountRunnable = Runnable { syncConnectedClients() }

    @Volatile
    private var lastSnapshotBytes: ByteArray? = null

    @Volatile
    private var lastSnapshotTimeMs: Long = 0L
    private val snapshotLock = Any()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val username = intent.getStringExtra(EXTRA_USERNAME)?.trim().orEmpty()
                val password = intent.getStringExtra(EXTRA_PASSWORD)?.trim().orEmpty()
                val audioModeName = intent.getStringExtra(EXTRA_AUDIO_MODE) ?: AudioMode.INTERNAL.name
                val audioMode = runCatching { AudioMode.valueOf(audioModeName) }.getOrDefault(AudioMode.NONE)

                val width = intent.getIntExtra(EXTRA_WIDTH, 1280)
                val height = intent.getIntExtra(EXTRA_HEIGHT, 720)
                val fps = intent.getIntExtra(EXTRA_FPS, 25)
                val bitrate = intent.getIntExtra(EXTRA_BITRATE, 2_000_000)
                val keepScreenAwake = intent.getBooleanExtra(EXTRA_KEEP_SCREEN_AWAKE, true)

                val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_DATA)
                }

                if (resultCode == Activity.RESULT_OK && data != null) {
                    baseStreamSummary = "${width}x${height} @ ${fps}fps | Audio: ${audioMode.name}"
                    promoteToForeground(audioMode)
                    startScreenRtspServer(
                        resultCode = resultCode,
                        data = data,
                        username = username,
                        password = password,
                        audioMode = audioMode,
                        width = width,
                        height = height,
                        fps = fps,
                        bitrate = bitrate,
                        keepScreenAwake = keepScreenAwake
                    )
                } else {
                    stopSelf()
                }
            }
            ACTION_STOP -> {
                stopScreenRtspServer()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun promoteToForeground(audioMode: AudioMode) {
        val notification = buildNotification(formatNotificationText(0))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val serviceTypes = if (audioMode == AudioMode.MICROPHONE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            startForeground(NOTIFICATION_ID, notification, serviceTypes)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startScreenRtspServer(
        resultCode: Int,
        data: Intent,
        username: String,
        password: String,
        audioMode: AudioMode,
        width: Int,
        height: Int,
        fps: Int,
        bitrate: Int,
        keepScreenAwake: Boolean
    ) {
        stopScreenRtspServer()
        acquireWakeLocks(keepScreenAwake)

        val server = RtspServerDisplay(baseContext, true, this, RTSP_PORT)
        if (username.isNotEmpty() && password.isNotEmpty()) {
            server.setAuthorization(username, password)
        }

        server.setIntentResult(resultCode, data)
        server.glInterface?.setForceRender(true)

        val videoReady = server.prepareVideo(
            width,
            height,
            fps,
            bitrate,
            0,
            resources.displayMetrics.densityDpi,
            2
        )

        val audioReady = when (audioMode) {
            AudioMode.MICROPHONE -> {
                server.prepareAudio(128_000, 44100, true, true, true)
            }
            AudioMode.INTERNAL -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    server.prepareInternalAudio(128_000, 44100, true, false, false)
                } else {
                    Log.w(TAG, "Internal audio requires Android 10+; continuing without audio")
                    true
                }
            }
            AudioMode.NONE -> true
        }

        if (videoReady && audioReady) {
            server.startStream()
            rtspServerDisplay = server

            val hasAudio = audioMode != AudioMode.NONE &&
                !(audioMode == AudioMode.INTERNAL && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q)

            onvifServer = OnvifServer(
                context = applicationContext,
                rtspPort = RTSP_PORT,
                onvifPort = ONVIF_PORT,
                audioEnabled = hasAudio,
                videoWidth = width,
                videoHeight = height,
                fps = fps,
                bitrateKbps = bitrate / 1000,
                snapshotProvider = { captureSnapshotJpeg() }
            ).also { it.start() }

            baseStreamSummary = "${width}x${height} @ ${fps}fps | Audio: ${audioMode.name}"
            activeSpecsSummary = "${width}x${height} @ ${fps}fps (${bitrate / 1_000_000} Mbps) | Audio: ${audioMode.name}"
            connectedClientsCount = 0
            isRunning = true

            updateNotification(0)
            notifyClientCountChanged(0)
            requestTileUpdate()
            Log.i(TAG, "RTSP + ONVIF + Snapshot Server started: $activeSpecsSummary")
        } else {
            Log.e(TAG, "Failed to prepare encoders (videoReady=$videoReady, audioReady=$audioReady)")
            releaseWakeLocks()
            stopSelf()
        }
    }

    private fun scheduleClientCountSync() {
        mainHandler.removeCallbacks(syncClientCountRunnable)
        mainHandler.postDelayed(syncClientCountRunnable, 150L)
    }

    private fun syncConnectedClients() {
        val count = if (isRunning) {
            (rtspServerDisplay?.numClients ?: 0).coerceAtLeast(0)
        } else {
            0
        }
        connectedClientsCount = count
        if (isRunning) {
            updateNotification(count)
        }
        notifyClientCountChanged(count)
    }

    private fun notifyClientCountChanged(count: Int) {
        mainHandler.post {
            clientCountListener?.invoke(count)
        }
    }

    private fun formatNotificationText(viewerCount: Int): String {
        val viewerLabel = if (viewerCount == 1) "1 NVR viewer" else "$viewerCount NVR viewers"
        return if (baseStreamSummary.isNotEmpty()) {
            "$viewerLabel | $baseStreamSummary"
        } else {
            viewerLabel
        }
    }

    private fun updateNotification(viewerCount: Int) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(formatNotificationText(viewerCount)))
    }

    private fun captureSnapshotJpeg(): ByteArray? {
        val now = System.currentTimeMillis()
        lastSnapshotBytes?.let { cached ->
            if (now - lastSnapshotTimeMs < 500L) return cached
        }

        synchronized(snapshotLock) {
            val recheckNow = System.currentTimeMillis()
            lastSnapshotBytes?.let { cached ->
                if (recheckNow - lastSnapshotTimeMs < 500L) return cached
            }

            val gl = rtspServerDisplay?.glInterface ?: return lastSnapshotBytes
            val latch = CountDownLatch(1)
            var capturedBytes: ByteArray? = null

            try {
                gl.takePhoto { bitmap ->
                    try {
                        val stream = ByteArrayOutputStream()
                        bitmap.compress(Bitmap.CompressFormat.JPEG, 80, stream)
                        capturedBytes = stream.toByteArray()
                    } catch (e: Exception) {
                        Log.e(TAG, "JPEG compression failed: ${e.message}")
                    } finally {
                        bitmap.recycle()
                        latch.countDown()
                    }
                }
                latch.await(1500, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                Log.e(TAG, "Snapshot capture error: ${e.message}")
            }

            if (capturedBytes != null) {
                lastSnapshotBytes = capturedBytes
                lastSnapshotTimeMs = System.currentTimeMillis()
            }
            return capturedBytes ?: lastSnapshotBytes
        }
    }

    private fun acquireWakeLocks(keepScreenAwake: Boolean) {
        releaseWakeLocks()

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        @Suppress("DEPRECATION")
        val wakeLevel = if (keepScreenAwake) {
            PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP
        } else {
            PowerManager.PARTIAL_WAKE_LOCK
        }
        screenWakeLock = powerManager.newWakeLock(wakeLevel, "$packageName:ScreenRtspWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }

        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wifiManager.createWifiLock(wifiMode, "$packageName:ScreenRtspWifiLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLocks() {
        try {
            if (screenWakeLock?.isHeld == true) screenWakeLock?.release()
        } catch (_: Exception) {}
        screenWakeLock = null

        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {}
        wifiLock = null
    }

    private fun requestTileUpdate() {
        try {
            TileService.requestListeningState(
                this,
                ComponentName(this, ScreenCastTileService::class.java)
            )
        } catch (_: Exception) {}
    }

    private fun stopScreenRtspServer() {
        mainHandler.removeCallbacks(syncClientCountRunnable)

        onvifServer?.stop()
        onvifServer = null

        rtspServerDisplay?.let {
            if (it.isStreaming) it.stopStream()
        }
        rtspServerDisplay = null
        lastSnapshotBytes = null
        lastSnapshotTimeMs = 0L
        releaseWakeLocks()

        isRunning = false
        connectedClientsCount = 0
        activeSpecsSummary = ""
        notifyClientCountChanged(0)
        requestTileUpdate()
    }

    override fun onDestroy() {
        stopScreenRtspServer()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Screen RTSP & ONVIF Stream",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            100,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ScreenRtspService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            102,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Screen IP Camera Active")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(contentPendingIntent)
            .addAction(
                android.R.drawable.ic_media_pause,
                "Stop",
                stopPendingIntent
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    override fun onConnectionStarted(url: String) {
        Log.d(TAG, "NVR client connecting: $url")
        scheduleClientCountSync()
    }

    override fun onConnectionSuccess() {
        Log.i(TAG, "NVR client connected")
        scheduleClientCountSync()
    }

    override fun onConnectionFailed(reason: String) {
        Log.e(TAG, "NVR connection failed: $reason")
        scheduleClientCountSync()
    }

    override fun onNewBitrate(bitrate: Long) {}

    override fun onDisconnect() {
        Log.i(TAG, "NVR client disconnected")
        scheduleClientCountSync()
    }

    override fun onAuthError() {
        Log.e(TAG, "RTSP authentication failed - check NVR username/password")
    }

    override fun onAuthSuccess() {
        Log.i(TAG, "RTSP authentication succeeded")
    }
}
