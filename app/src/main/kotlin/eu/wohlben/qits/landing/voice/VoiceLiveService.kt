package eu.wohlben.qits.landing.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import eu.wohlben.qits.landing.MainActivity
import eu.wohlben.qits.landing.QitsApp
import eu.wohlben.qits.landing.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Microphone foreground service keeping native Voice Live active across backgrounding and screen
 * off (qits-6084). Uses a silent `IMPORTANCE_LOW` notification channel so notifications never chime
 * into the open microphone.
 */
class VoiceLiveService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateCollector: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as? QitsApp
        when (intent?.action) {
            ACTION_STOP -> {
                app?.voice?.stop(sendStopCommand = true)
                stopAndRemove()
                return START_NOT_STICKY
            }

            ACTION_TOGGLE_MUTE -> {
                app?.voice?.toggleMute()
                val current = app?.voice?.state?.value
                if (current != null && current.isActive) {
                    updateNotification(buildNotification(current, null))
                }
                return START_NOT_STICKY
            }

            ACTION_START, null -> {
                ensureChannel()
                val fallbackTitle = intent?.getStringExtra(EXTRA_AGENT_TITLE)
                val initial = app?.voice?.state?.value ?: VoiceLiveState.Idle
                val notification = buildNotification(initial, fallbackTitle)
                try {
                    val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    } else {
                        0
                    }
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        notification,
                        serviceType,
                    )
                } catch (e: SecurityException) {
                    app?.voiceController?.onServiceStartFailed(
                        e.message ?: "Microphone permission is required for Voice Live.",
                    )
                    stopSelf()
                    return START_NOT_STICKY
                } catch (e: IllegalStateException) {
                    app?.voiceController?.onServiceStartFailed(
                        e.message ?: "Could not start microphone foreground service.",
                    )
                    stopSelf()
                    return START_NOT_STICKY
                }
                observeState(app, fallbackTitle)
                return START_NOT_STICKY
            }

            else -> return START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        stateCollector?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun observeState(app: QitsApp?, fallbackTitle: String?) {
        if (app == null) return
        if (stateCollector != null) return
        stateCollector = serviceScope.launch {
            app.voice.state.collect { state ->
                if (state.isActive) {
                    updateNotification(buildNotification(state, fallbackTitle))
                } else {
                    stopAndRemove()
                }
            }
        }
    }

    private fun stopAndRemove() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.voice_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun updateNotification(notification: Notification) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun buildNotification(state: VoiceLiveState, fallbackTitle: String?): Notification {
        val agentTitle = when (state) {
            is VoiceLiveState.Connecting -> state.agent.title
            is VoiceLiveState.Live -> state.agent.title
            is VoiceLiveState.Error -> state.agent?.title
            VoiceLiveState.Idle -> null
        } ?: fallbackTitle ?: getString(R.string.tab_agents)

        val contentText = when (state) {
            is VoiceLiveState.Connecting -> getString(R.string.voice_status_connecting)
            is VoiceLiveState.Live -> if (state.muted) {
                getString(R.string.voice_status_muted)
            } else {
                getString(R.string.voice_status_live)
            }
            else -> getString(R.string.voice_status_live)
        }

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPending = PendingIntent.getActivity(
            this,
            REQ_OPEN,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopPending = PendingIntent.getService(
            this,
            REQ_STOP,
            Intent(this, VoiceLiveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(getString(R.string.voice_notification_title, agentTitle))
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(contentPending)

        if (state is VoiceLiveState.Live) {
            val muteLabel = getString(if (state.muted) R.string.voice_unmute else R.string.voice_mute)
            val mutePending = PendingIntent.getService(
                this,
                REQ_MUTE,
                Intent(this, VoiceLiveService::class.java).setAction(ACTION_TOGGLE_MUTE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, muteLabel, mutePending)
        }
        builder.addAction(0, getString(R.string.voice_stop), stopPending)

        return builder.build()
    }

    companion object {
        const val CHANNEL_ID = "voice_live"
        const val NOTIFICATION_ID = 6084
        const val ACTION_START = "eu.wohlben.qits.landing.voice.START"
        const val ACTION_TOGGLE_MUTE = "eu.wohlben.qits.landing.voice.TOGGLE_MUTE"
        const val ACTION_STOP = "eu.wohlben.qits.landing.voice.STOP"
        const val EXTRA_AGENT_TITLE = "agent_title"

        private const val REQ_OPEN = 1
        private const val REQ_MUTE = 2
        private const val REQ_STOP = 3

        fun startIntent(context: Context, agentTitle: String): Intent =
            Intent(context, VoiceLiveService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_AGENT_TITLE, agentTitle)
    }
}
