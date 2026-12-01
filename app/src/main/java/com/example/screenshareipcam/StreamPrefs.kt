package com.example.screenshareipcam

import android.content.Context
import android.os.Build

data class StreamConfig(
    val username: String,
    val password: String,
    val resolutionIndex: Int,
    val fpsIndex: Int,
    val bitrateIndex: Int,
    val keepAwake: Boolean,
    val audioMode: AudioMode
)

object StreamPrefs {
    private const val PREFS_NAME = "screen_ipcam_prefs"
    private const val KEY_USERNAME = "username"
    private const val KEY_PASSWORD = "password"
    private const val KEY_RES_INDEX = "resolution_index"
    private const val KEY_FPS_INDEX = "fps_index"
    private const val KEY_BITRATE_INDEX = "bitrate_index"
    private const val KEY_KEEP_AWAKE = "keep_awake"
    private const val KEY_AUDIO_MODE = "audio_mode"

    fun save(context: Context, config: StreamConfig) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_USERNAME, config.username)
            .putString(KEY_PASSWORD, config.password)
            .putInt(KEY_RES_INDEX, config.resolutionIndex)
            .putInt(KEY_FPS_INDEX, config.fpsIndex)
            .putInt(KEY_BITRATE_INDEX, config.bitrateIndex)
            .putBoolean(KEY_KEEP_AWAKE, config.keepAwake)
            .putString(KEY_AUDIO_MODE, config.audioMode.name)
            .apply()
    }

    fun load(context: Context): StreamConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val defaultAudio = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            AudioMode.INTERNAL
        } else {
            AudioMode.MICROPHONE
        }

        val savedAudioName = prefs.getString(KEY_AUDIO_MODE, defaultAudio.name)
        val parsedAudio = runCatching { AudioMode.valueOf(savedAudioName.orEmpty()) }
            .getOrDefault(defaultAudio)
        val effectiveAudio = if (
            parsedAudio == AudioMode.INTERNAL && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
        ) {
            AudioMode.MICROPHONE
        } else {
            parsedAudio
        }

        return StreamConfig(
            username = prefs.getString(KEY_USERNAME, "admin") ?: "admin",
            password = prefs.getString(KEY_PASSWORD, "123456") ?: "123456",
            resolutionIndex = prefs.getInt(KEY_RES_INDEX, 0),
            fpsIndex = prefs.getInt(KEY_FPS_INDEX, 1),
            bitrateIndex = prefs.getInt(KEY_BITRATE_INDEX, 1),
            keepAwake = prefs.getBoolean(KEY_KEEP_AWAKE, true),
            audioMode = effectiveAudio
        )
    }
}
