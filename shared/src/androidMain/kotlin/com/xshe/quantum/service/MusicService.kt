package com.xshe.quantum.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.xshe.quantum.ApplicationContextHolder
import kotlinx.coroutines.*

class MusicService : Service() {
    private val binder = MusicBinder()
    private var mediaPlayer: MediaPlayer? = null
    private var mediaSession: MediaSession? = null
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var currentTrack: String = ""
    private var isPlaying: Boolean = false
    private var hostName: String = ""
    private var roomName: String = ""

    private val NOTIFICATION_ID = 1
    private val CHANNEL_ID = "music_channel"

    inner class MusicBinder : Binder() {
        fun getService(): MusicService = this@MusicService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        initMediaPlayer()
        initMediaSession()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "音乐播放",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "音乐播放控制"
        }
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.createNotificationChannel(channel)
    }

    private fun initMediaPlayer() {
        mediaPlayer = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build()
            )
            setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)

            setOnPreparedListener {
                start()
                this@MusicService.isPlaying = true
                updateNotification()
                updatePlaybackState()
            }

            setOnCompletionListener {
                this@MusicService.isPlaying = false
                updatePlaybackState()
            }

            setOnErrorListener { _, _, _ ->
                this@MusicService.isPlaying = false
                updatePlaybackState()
                true
            }
        }
    }

    private fun initMediaSession() {
        mediaSession = MediaSession(this, "QuantumMusicSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    togglePlayPause()
                }

                override fun onPause() {
                    togglePlayPause()
                }

                override fun onSkipToNext() {
                    // Handled by the ViewModel
                }

                override fun onSkipToPrevious() {
                    // Handled by the ViewModel
                }

                override fun onStop() {
                    stopPlayback()
                }
            })
            isActive = true
        }
    }

    fun setHostInfo(host: String, room: String) {
        hostName = host
        roomName = room
    }

    fun getHostName(): String = hostName
    fun getRoomName(): String = roomName

    fun play(url: String, trackName: String) {
        currentTrack = trackName
        mediaPlayer?.apply {
            reset()
            try {
                setDataSource(url)
                prepareAsync()
            } catch (_: Exception) {
                // Handle error
            }
        }
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    fun togglePlayPause() {
        mediaPlayer?.let {
            if (it.isPlaying) {
                it.pause()
                isPlaying = false
            } else {
                it.start()
                isPlaying = true
            }
            updateNotification()
            updatePlaybackState()
        }
    }

    fun stopPlayback() {
        mediaPlayer?.apply {
            if (isPlaying) {
                stop()
            }
            reset()
        }
        isPlaying = false
        currentTrack = ""
        updatePlaybackState()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    fun seekTo(positionMs: Int) {
        mediaPlayer?.seekTo(positionMs)
        updatePlaybackState()
    }

    fun getCurrentPosition(): Int = mediaPlayer?.currentPosition ?: 0
    fun getDuration(): Int = mediaPlayer?.duration ?: 0
    fun isPlaying(): Boolean = isPlaying

    private fun buildNotification(): Notification {
        val intent = packageManager.getLaunchIntentForPackage(packageName)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(currentTrack)
            .setContentText(if (isPlaying) "正在播放" else "已暂停")
            .setContentIntent(pendingIntent)
            .setOngoing(isPlaying)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        return builder.build()
    }

    private fun updateNotification() {
        val notification = buildNotification()
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    private fun updatePlaybackState() {
        val state = if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val position = mediaPlayer?.currentPosition?.toLong() ?: 0L
        mediaSession?.setPlaybackState(
            PlaybackState.Builder()
                .setState(state, position, 1f)
                .setActions(
                    PlaybackState.ACTION_PLAY or
                            PlaybackState.ACTION_PAUSE or
                            PlaybackState.ACTION_SKIP_TO_NEXT or
                            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                            PlaybackState.ACTION_SEEK_TO
                )
                .build()
        )
    }

    override fun onDestroy() {
        serviceScope.cancel()
        mediaPlayer?.release()
        mediaPlayer = null
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    companion object {
        private var instance: MusicService? = null

        fun getInstance(): MusicService? = instance

        fun start(context: Context, host: String, room: String) {
            val intent = Intent(context, MusicService::class.java).apply {
                putExtra("host", host)
                putExtra("room", room)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        intent?.let {
            hostName = it.getStringExtra("host") ?: ""
            roomName = it.getStringExtra("room") ?: ""
        }
        return START_STICKY
    }
}
