package org.ed22.kiosk

import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import kotlin.math.roundToInt

/**
 * Brightness and media volume for remote commands and `status` reports. Brightness uses the kiosk
 * window override (same as `kiosk.setBrightness`); volume is the media stream (same as the /mobile panel).
 */
object DeviceControls {
    fun brightness(ctx: Context): Double {
        val activity = MainActivity.current
        if (activity != null && !activity.isDestroyed) {
            val own = activity.window.attributes.screenBrightness
            if (own >= 0) return own.toDouble().coerceIn(0.0, 1.0)
        }
        return Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255.0
    }

    /** Window brightness when the kiosk activity is alive. Returns the read-back level, or null if it could not apply. */
    fun setBrightness(level: Double): Double? {
        val activity = MainActivity.current ?: return null
        if (activity.isDestroyed) return null
        val attrs = activity.window.attributes
        attrs.screenBrightness = QuickSettingsPlan.brightnessLevel(level).toFloat()
        activity.window.attributes = attrs
        return brightness(activity)
    }

    fun volume(ctx: Context): Pair<Double, Boolean> {
        val am = ctx.getSystemService(AudioManager::class.java)
        val stream = AudioManager.STREAM_MUSIC
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        val level = (am.getStreamVolume(stream).toDouble() / max).coerceIn(0.0, 1.0)
        return level to am.isStreamMute(stream)
    }

    fun setVolume(ctx: Context, change: RemoteControl.VolumeChange): Pair<Double, Boolean> {
        val am = ctx.getSystemService(AudioManager::class.java)
        val stream = AudioManager.STREAM_MUSIC
        change.level?.let { level ->
            val max = am.getStreamMaxVolume(stream)
            am.setStreamVolume(stream, (level * max).roundToInt().coerceIn(0, max), 0)
        }
        change.muted?.let { muted ->
            am.adjustStreamVolume(stream, if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
        }
        return volume(ctx)
    }

    fun status(ctx: Context): Map<String, Any> {
        val (vol, muted) = volume(ctx)
        return RemoteControl.statusFields(brightness(ctx), vol, muted)
    }
}
