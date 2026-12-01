package com.example.screenshareipcam

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_AUTO_START = "EXTRA_AUTO_START"
    }

    private data class ResolutionOption(val label: String, val width: Int, val height: Int) {
        override fun toString(): String = label
    }

    private data class FpsOption(val label: String, val fps: Int) {
        override fun toString(): String = label
    }

    private data class BitrateOption(val label: String, val bitrate: Int) {
        override fun toString(): String = label
    }

    private val resolutions = listOf(
        ResolutionOption("1280 x 720 (720p Landscape)", 1280, 720),
        ResolutionOption("720 x 1280 (720p Portrait)", 720, 1280),
        ResolutionOption("1920 x 1080 (1080p Landscape)", 1920, 1080),
        ResolutionOption("1080 x 1920 (1080p Portrait)", 1080, 1920),
        ResolutionOption("854 x 480 (480p Landscape)", 854, 480)
    )

    private val frameRates = listOf(
        FpsOption("15 FPS (Low Bandwidth)", 15),
        FpsOption("25 FPS (Standard NVR)", 25),
        FpsOption("30 FPS (Smooth)", 30)
    )

    private val bitrates = listOf(
        BitrateOption("1 Mbps", 1_000_000),
        BitrateOption("2 Mbps (Recommended)", 2_000_000),
        BitrateOption("4 Mbps (High Quality)", 4_000_000),
        BitrateOption("6 Mbps (Ultra)", 6_000_000)
    )

    private lateinit var statusText: TextView
    private lateinit var viewerCountText: TextView
    private lateinit var urlText: TextView
    private lateinit var userInput: EditText
    private lateinit var passInput: EditText
    private lateinit var resolutionSpinner: Spinner
    private lateinit var fpsSpinner: Spinner
    private lateinit var bitrateSpinner: Spinner
    private lateinit var keepAwakeSwitch: SwitchCompat
    private lateinit var audioRadioGroup: RadioGroup
    private lateinit var internalAudioRadio: RadioButton
    private lateinit var micAudioRadio: RadioButton
    private lateinit var noAudioRadio: RadioButton
    private lateinit var toggleButton: Button

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { checkAudioPermissionAndLaunch() }

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchScreenCapturePrompt()
        } else {
            Toast.makeText(
                this,
                "Audio permission denied - falling back to Video Only",
                Toast.LENGTH_SHORT
            ).show()
            noAudioRadio.isChecked = true
            saveSettings()
            launchScreenCapturePrompt()
        }
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            saveSettings()

            val user = userInput.text.toString().trim()
            val pass = passInput.text.toString().trim()
            val selectedAudio = getSelectedAudioMode()
            val selectedRes = resolutions[resolutionSpinner.selectedItemPosition]
            val selectedFps = frameRates[fpsSpinner.selectedItemPosition]
            val selectedBitrate = bitrates[bitrateSpinner.selectedItemPosition]

            val serviceIntent = Intent(this, ScreenRtspService::class.java).apply {
                action = ScreenRtspService.ACTION_START
                putExtra(ScreenRtspService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenRtspService.EXTRA_DATA, result.data)
                putExtra(ScreenRtspService.EXTRA_USERNAME, user)
                putExtra(ScreenRtspService.EXTRA_PASSWORD, pass)
                putExtra(ScreenRtspService.EXTRA_AUDIO_MODE, selectedAudio.name)
                putExtra(ScreenRtspService.EXTRA_WIDTH, selectedRes.width)
                putExtra(ScreenRtspService.EXTRA_HEIGHT, selectedRes.height)
                putExtra(ScreenRtspService.EXTRA_FPS, selectedFps.fps)
                putExtra(ScreenRtspService.EXTRA_BITRATE, selectedBitrate.bitrate)
                putExtra(ScreenRtspService.EXTRA_KEEP_SCREEN_AWAKE, keepAwakeSwitch.isChecked)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            updateUi(streaming = true)

            moveTaskToBack(true)
        } else {
            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scrollView = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(48, 56, 48, 56)
        }

        statusText = TextView(this).apply {
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 8)
        }

        viewerCountText = TextView(this).apply {
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 20)
        }

        userInput = EditText(this).apply {
            hint = "RTSP Username (leave blank for none)"
        }

        passInput = EditText(this).apply {
            hint = "RTSP Password"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }

        val resHeader = makeSectionLabel("Video Resolution:")
        resolutionSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, resolutions)
        }

        val fpsHeader = makeSectionLabel("Frame Rate (FPS):")
        fpsSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, frameRates)
        }

        val bitrateHeader = makeSectionLabel("Target Bitrate:")
        bitrateSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, bitrates)
        }

        keepAwakeSwitch = SwitchCompat(this).apply {
            text = "Keep Screen Awake (Prevent NVR Disconnect)"
            setPadding(0, 24, 0, 8)
        }

        val audioHeader = makeSectionLabel("Audio Source:")
        internalAudioRadio = RadioButton(this).apply {
            text = "Internal Device Audio (Android 10+)"
            isEnabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        }
        micAudioRadio = RadioButton(this).apply {
            text = "Microphone Audio"
        }
        noAudioRadio = RadioButton(this).apply {
            text = "No Audio (Video Only)"
        }

        audioRadioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            addView(internalAudioRadio)
            addView(micAudioRadio)
            addView(noAudioRadio)
        }

        urlText = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 24, 0, 28)
            setTextIsSelectable(true)
        }

        toggleButton = Button(this).apply {
            setOnClickListener {
                if (ScreenRtspService.isRunning) {
                    stopStreaming()
                } else {
                    saveSettings()
                    requestPermissionsAndStart()
                }
            }
        }

        layout.addView(statusText)
        layout.addView(viewerCountText)
        layout.addView(userInput)
        layout.addView(passInput)
        layout.addView(resHeader)
        layout.addView(resolutionSpinner)
        layout.addView(fpsHeader)
        layout.addView(fpsSpinner)
        layout.addView(bitrateHeader)
        layout.addView(bitrateSpinner)
        layout.addView(keepAwakeSwitch)
        layout.addView(audioHeader)
        layout.addView(audioRadioGroup)
        layout.addView(urlText)
        layout.addView(toggleButton)

        scrollView.addView(layout)
        setContentView(scrollView)

        restoreSettings()
        updateUi(ScreenRtspService.isRunning)
        handleAutoStartIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        ScreenRtspService.clientCountListener = { count ->
            updateViewerCountUi(count, ScreenRtspService.isRunning)
        }
        updateUi(ScreenRtspService.isRunning)
    }

    override fun onResume() {
        super.onResume()
        updateUi(ScreenRtspService.isRunning)
    }

    override fun onStop() {
        ScreenRtspService.clientCountListener = null
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAutoStartIntent(intent)
    }

    override fun onPause() {
        saveSettings()
        super.onPause()
    }

    private fun handleAutoStartIntent(incomingIntent: Intent?) {
        if (incomingIntent?.getBooleanExtra(EXTRA_AUTO_START, false) == true) {
            incomingIntent.removeExtra(EXTRA_AUTO_START)
            if (!ScreenRtspService.isRunning) {
                restoreSettings()
                requestPermissionsAndStart()
            }
        }
    }

    private fun restoreSettings() {
        val saved = StreamPrefs.load(this)
        userInput.setText(saved.username)
        passInput.setText(saved.password)
        resolutionSpinner.setSelection(saved.resolutionIndex.coerceIn(0, resolutions.lastIndex))
        fpsSpinner.setSelection(saved.fpsIndex.coerceIn(0, frameRates.lastIndex))
        bitrateSpinner.setSelection(saved.bitrateIndex.coerceIn(0, bitrates.lastIndex))
        keepAwakeSwitch.isChecked = saved.keepAwake

        when (saved.audioMode) {
            AudioMode.INTERNAL -> internalAudioRadio.isChecked = true
            AudioMode.MICROPHONE -> micAudioRadio.isChecked = true
            AudioMode.NONE -> noAudioRadio.isChecked = true
        }
    }

    private fun saveSettings() {
        val config = StreamConfig(
            username = userInput.text.toString().trim(),
            password = passInput.text.toString().trim(),
            resolutionIndex = resolutionSpinner.selectedItemPosition,
            fpsIndex = fpsSpinner.selectedItemPosition,
            bitrateIndex = bitrateSpinner.selectedItemPosition,
            keepAwake = keepAwakeSwitch.isChecked,
            audioMode = getSelectedAudioMode()
        )
        StreamPrefs.save(this, config)
    }

    private fun makeSectionLabel(title: String): TextView {
        return TextView(this).apply {
            text = title
            textSize = 14f
            setPadding(0, 20, 0, 4)
        }
    }

    private fun getSelectedAudioMode(): AudioMode {
        return when {
            internalAudioRadio.isChecked -> AudioMode.INTERNAL
            micAudioRadio.isChecked -> AudioMode.MICROPHONE
            else -> AudioMode.NONE
        }
    }

    private fun requestPermissionsAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            checkAudioPermissionAndLaunch()
        }
    }

    private fun checkAudioPermissionAndLaunch() {
        val needsAudioPermission = getSelectedAudioMode() != AudioMode.NONE
        if (needsAudioPermission &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            launchScreenCapturePrompt()
        }
    }

    private fun launchScreenCapturePrompt() {
        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    private fun stopStreaming() {
        val stopIntent = Intent(this, ScreenRtspService::class.java).apply {
            action = ScreenRtspService.ACTION_STOP
        }
        startService(stopIntent)
        updateUi(streaming = false)
    }

    private fun updateViewerCountUi(count: Int, streaming: Boolean) {
        if (streaming) {
            viewerCountText.text = if (count == 1) {
                "Active NVR Viewers: 1 connected"
            } else {
                "Active NVR Viewers: $count connected"
            }
        } else {
            viewerCountText.text = "Active NVR Viewers: 0"
        }
    }

    private fun updateUi(streaming: Boolean) {
        val ip = getLocalIpAddress() ?: "192.168.1.X"
        val user = userInput.text.toString().trim()
        val pass = passInput.text.toString().trim()
        val authPrefix = if (user.isNotEmpty() && pass.isNotEmpty()) "$user:$pass@" else ""

        if (streaming && keepAwakeSwitch.isChecked) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        userInput.isEnabled = !streaming
        passInput.isEnabled = !streaming
        resolutionSpinner.isEnabled = !streaming
        fpsSpinner.isEnabled = !streaming
        bitrateSpinner.isEnabled = !streaming
        keepAwakeSwitch.isEnabled = !streaming
        internalAudioRadio.isEnabled = !streaming && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        micAudioRadio.isEnabled = !streaming
        noAudioRadio.isEnabled = !streaming

        updateViewerCountUi(ScreenRtspService.connectedClientsCount, streaming)

        if (streaming) {
            val selectedRes = resolutions[resolutionSpinner.selectedItemPosition]
            val selectedFps = frameRates[fpsSpinner.selectedItemPosition]
            val selectedBitrate = bitrates[bitrateSpinner.selectedItemPosition]
            val summary = ScreenRtspService.activeSpecsSummary.ifEmpty {
                "${selectedRes.width}x${selectedRes.height} @ ${selectedFps.fps}fps (${selectedBitrate.label})"
            }

            statusText.text = "Status: Broadcasting ONVIF + RTSP"
            urlText.text = buildString {
                append("$summary\n")
                append("Wake-Lock: ${if (keepAwakeSwitch.isChecked) "Screen + Wi-Fi Active" else "CPU + Wi-Fi Only"}\n\n")
                append("ONVIF Port: ${ScreenRtspService.ONVIF_PORT}\n")
                append("Direct RTSP URL:\n")
                append("rtsp://$authPrefix$ip:${ScreenRtspService.RTSP_PORT}/live\n\n")
                append("HTTP JPEG Snapshot URL:\n")
                append("http://$ip:${ScreenRtspService.ONVIF_PORT}/snapshot.jpg")
            }
            toggleButton.text = "Stop Screen Stream"
        } else {
            statusText.text = "Status: Stopped"
            urlText.text = "Device IP: $ip\nONVIF Port: ${ScreenRtspService.ONVIF_PORT} | RTSP Port: ${ScreenRtspService.RTSP_PORT}"
            toggleButton.text = "Start Screen IP Camera"
        }
    }

    private fun getLocalIpAddress(): String? {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (intf in interfaces) {
            for (addr in intf.inetAddresses) {
                if (!addr.isLoopbackAddress && addr is Inet4Address) {
                    return addr.hostAddress
                }
            }
        }
        return null
    }
}
