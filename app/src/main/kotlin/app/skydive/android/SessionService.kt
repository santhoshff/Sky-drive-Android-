package app.skydive.android

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.service.quicksettings.TileService
import app.skydive.core.Note
import app.skydive.core.NoteKind
import kotlinx.coroutines.*

private const val ONGOING = "session"
private const val REPLIES = "replies"

/** Keeps the microphone alive across apps. Its notification stands in for the Live Activity. */
class SessionService : Service() {
    companion object {
        const val START = "start"
        const val PAUSE = "pause"
        const val RESUME = "resume"
        const val STOP = "stop"

        fun send(context: Context, action: String) {
            val intent = Intent(context, SessionService::class.java).setAction(action)
            if (action == START) context.startForegroundService(intent) else context.startService(intent)
        }

        private fun channels(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(ONGOING, "Session status", NotificationManager.IMPORTANCE_LOW),
            )
            manager.createNotificationChannel(
                NotificationChannel(REPLIES, "Replies", NotificationManager.IMPORTANCE_HIGH),
            )
        }

        private fun openApp(context: Context) = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )

        fun notifyReply(context: Context, note: Note) {
            channels(context)
            val hidden = Prefs.hidePreviews(context)
            val title = when {
                hidden -> "Skydive replied"
                note.kind == NoteKind.HELP -> "Skydive needs help"
                else -> "Skydive"
            }
            val text = if (hidden) "Open Skydive to read the reply." else note.text
            val notification = Notification.Builder(context, REPLIES)
                .setSmallIcon(R.drawable.ic_status)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .setTimeoutAfter(24_000)
                .build()
            context.getSystemService(NotificationManager::class.java).notify(2, notification)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var session: LiveSession? = null

    // Never share a locked screen.
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { session?.pause() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        channels(this)
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        scope.launch {
            LiveSession.state.collect { state ->
                if (session != null && state.phase != Phase.IDLE) {
                    getSystemService(NotificationManager::class.java).notify(1, ongoing(state.phase))
                }
            }
        }
    }

    private fun action(label: String, name: String): Notification.Action {
        val pending = PendingIntent.getService(
            this, name.hashCode(), Intent(this, SessionService::class.java).setAction(name),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Action.Builder(null, label, pending).build()
    }

    private fun ongoing(phase: Phase): Notification {
        val title = when (phase) {
            Phase.LISTENING -> "Listening and sharing your screen"
            Phase.PAUSED -> "Paused"
            else -> "Connecting…"
        }
        val builder = Notification.Builder(this, ONGOING)
            .setSmallIcon(R.drawable.ic_status)
            .setContentTitle(title)
            .setOngoing(true)
            .setContentIntent(openApp(this))
        if (phase == Phase.LISTENING) builder.addAction(action("Pause", PAUSE))
        if (phase == Phase.PAUSED) builder.addAction(action("Resume", RESUME))
        builder.addAction(action("Stop session", STOP))
        return builder.build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> if (session == null) {
                startForeground(1, ongoing(Phase.CONNECTING), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                session = LiveSession(applicationContext, Account.get(this)) {
                    session = null
                    getSystemService(NotificationManager::class.java).cancel(2)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }.also { it.start() }
            }
            PAUSE -> session?.pause()
            RESUME -> session?.resume()
            STOP -> session?.stop("") ?: stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        session?.stop("Session ended.")
        unregisterReceiver(screenOff)
        scope.cancel()
        super.onDestroy()
    }
}

/** Quick Settings tile, in place of the iPhone Action Button shortcut. */
class StartTile : TileService() {
    override fun onClick() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("start", true)
        val open = {
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 1, intent, PendingIntent.FLAG_IMMUTABLE))
            } else {
                @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
                startActivityAndCollapse(intent)
            }
        }
        if (isLocked) unlockAndRun { open() } else open()
    }
}
