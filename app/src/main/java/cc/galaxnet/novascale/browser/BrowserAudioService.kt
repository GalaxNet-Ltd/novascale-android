// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import cc.galaxnet.novascale.MainActivity
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R

/** The renderer owns audio playback and audio focus. This service owns only its controls. */
internal class BrowserAudioService : Service() {
    private val owner get() = (application as NovaScaleApplication).browserAudio
    private var media: MediaSession? = null
    private var generation: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_ID)
        if (intent?.action == null) {
            generation = id
            if (!owner.connect(this, id)) stopSelfResult(startId)
        } else if (media == null) {
            stopSelfResult(startId)
        } else if (id == generation) {
            owner.control(this, intent.action)
        }
        return START_NOT_STICKY
    }

    fun promote(paused: Boolean): Boolean = try {
        release()
        val label = getString(R.string.browser_audio_notification)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, label, NotificationManager.IMPORTANCE_LOW))
        media = MediaSession(this, CHANNEL).apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPause() = owner.control(this@BrowserAudioService, PAUSE)
                override fun onPlay() = owner.control(this@BrowserAudioService, PLAY)
                override fun onStop() = owner.control(this@BrowserAudioService, STOP)
                override fun onCustomAction(action: String, extras: Bundle?) {
                    if (action == STOP) onStop()
                }
            })
            setMetadata(MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, label)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, getString(R.string.app_name)).build())
            isActive = true
        }
        showControls(paused)
        true
    } catch (_: RuntimeException) {
        release()
        false
    }

    fun showControls(paused: Boolean) {
        val session = media ?: return
        val action = if (paused) PLAY else PAUSE
        val state = PlaybackState.Builder()
            .setState(if (paused) PlaybackState.STATE_PAUSED else PlaybackState.STATE_PLAYING,
                PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (paused) 0f else 1f)
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP)
        // Android 13+ builds the player buttons from the session's playback state.
        if (Build.VERSION.SDK_INT >= 33) state.addCustomAction(STOP, getString(R.string.action_stop), R.drawable.ic_media_stop)
        session.setPlaybackState(state.build())
        val open = PendingIntent.getActivity(this, ID, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE)
        session.setSessionActivity(open)
        fun button(command: String, icon: Int, text: Int): Notification.Action {
            val pending = PendingIntent.getService(this, ID, Intent(this, javaClass)
                .setAction(command).putExtra(EXTRA_ID, generation),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            return Notification.Action.Builder(Icon.createWithResource(this, icon),
                getString(text), pending).build()
        }
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.browser_audio_notification))
            .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(!paused)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1))
            .addAction(button(action, if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause,
                if (paused) R.string.cd_play else R.string.cd_pause))
            .addAction(button(STOP, R.drawable.ic_media_stop, R.string.action_stop))
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        else startForeground(ID, notification)
    }

    fun dismiss() {
        release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        release()
        owner.disconnected(this)
        super.onDestroy()
    }

    private fun release() {
        media?.release()
        media = null
    }

    companion object {
        private const val ID = 1845
        private const val CHANNEL = "browser_audio"
        private const val EXTRA_ID = "generation"
        const val PAUSE = "pause"
        const val PLAY = "play"
        const val STOP = "stop"

        fun start(app: Application, generation: String) {
            app.startForegroundService(Intent(app, BrowserAudioService::class.java).putExtra(EXTRA_ID, generation))
        }
    }
}
