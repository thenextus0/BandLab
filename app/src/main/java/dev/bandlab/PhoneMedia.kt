package dev.bandlab

import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.view.KeyEvent
import kotlin.math.roundToInt

/**
 * Telefonda çalan müzik. Düğmeler ve ses için izin gerekmez; şarkı adı için bildirim erişimi gerekir.
 */
class PhoneMedia(private val context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val sessions = context.getSystemService(MediaSessionManager::class.java)

    private fun volume(): Int {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return (audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max).roundToInt()
    }

    private fun activeController(): MediaController? {
        if (!PhoneNotifications.hasAccess(context)) return null
        val active = runCatching { sessions.getActiveSessions(PhoneNotifications.component(context)) }
            .getOrNull().orEmpty()
        return active.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: active.firstOrNull()
    }

    fun state(): MusicState {
        val controller = activeController()
        val metadata = controller?.metadata
        val playback = controller?.playbackState
        val track = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE)
        if (controller == null || track == null) {
            // Şarkı bilgisi okunamıyor: bileklikte düğmeler yine görünsün diye genel bir ad gönderilir.
            return MusicState(if (audio.isMusicActive) PLAYING else PAUSED, volume(), "Telefon müziği", "BandLab", 0, 0)
        }
        val playing = playback?.state == PlaybackState.STATE_PLAYING
        var position = playback?.position ?: 0L
        if (playing) {
            position += ((SystemClock.elapsedRealtime() - playback.lastPositionUpdateTime) * playback.playbackSpeed).toLong()
        }
        return MusicState(
            state = if (playing) PLAYING else PAUSED,
            volume = volume(),
            track = track.clip(60),
            artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty().clip(40),
            position = (position / 1000).toInt().coerceAtLeast(0),
            duration = (metadata.getLong(MediaMetadata.METADATA_KEY_DURATION) / 1000).toInt().coerceAtLeast(0),
        )
    }

    fun press(button: MusicButton, requestedVolume: Int) {
        val key = when (button) {
            MusicButton.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
            MusicButton.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
            MusicButton.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            MusicButton.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            MusicButton.VOLUME -> {
                // Bileklik 100 (artır) ya da 0 (azalt) gibi bir hedef gönderiyor; bir adım oynatılır.
                val direction = if (requestedVolume > volume()) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
                return
            }
        }
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
    }

    private companion object {
        const val PLAYING = 1
        const val PAUSED = 2
    }
}
