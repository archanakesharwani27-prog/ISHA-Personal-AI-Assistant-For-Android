package com.aura.assistant

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * ChatGPT-style background execution survival service (`dataSync`).
 *
 * Keeps in-flight AI streaming and multi-step tool chains alive when the user presses
 * HOME or locks the screen mid-turn, shows live tool/generation progress in the shade,
 * and posts a privacy-redacted "Response ready" alert if completion arrives while backgrounded.
 */
class IshaBackgroundWorkService : Service() {

    companion object {
        private const val TAG = "IshaBgWorkService"
        private const val PROGRESS_NOTIFICATION_ID = 4423
        private const val COMPLETION_NOTIFICATION_ID = 4424
        private const val CHANNEL_PROGRESS = "isha_background_work"
        private const val CHANNEL_RESPONSES = "isha_responses_ready"

        const val ACTION_START = "com.aura.assistant.BG_WORK_START"
        const val ACTION_UPDATE = "com.aura.assistant.BG_WORK_UPDATE"
        const val ACTION_FINISH = "com.aura.assistant.BG_WORK_FINISH"
        const val ACTION_CANCEL = "com.aura.assistant.BG_WORK_CANCEL"
        const val ACTION_STOP_FROM_NOTIF = "com.aura.assistant.STOP_GENERATION"

        private const val EXTRA_STATUS_TEXT = "extra_status_text"
        private const val EXTRA_PREVIEW_TEXT = "extra_preview_text"
        private const val EXTRA_NOTIFY_USER = "extra_notify_user"

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var hasUnseenBackgroundCompletion: Boolean = false
            private set

        fun markBackgroundCompletionCleared() {
            hasUnseenBackgroundCompletion = false
        }

        private val OTP_OR_PIN_REDACT = Regex(
            """(?i)\b(otp|one[\s-]*time[\s-]*password|verification\s*code|pin|mpin|upi\s*pin|cvv|password|api[\s_-]?key)\b[^0-9A-Za-z\r\n]{0,10}([0-9A-Za-z_-]{4,24})"""
        )

        fun redactForNotification(raw: String): String {
            if (raw.isBlank()) return ""
            return raw
                .replace(OTP_OR_PIN_REDACT) { m -> "${m.groupValues[1]}: [REDACTED]" }
                .replace(Regex("""\s+"""), " ")
                .trim()
                .take(140)
        }

        fun hasNotificationPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        }

        fun start(context: Context, statusText: String = "ISHA is working...") {
            try {
                val intent = Intent(context, IshaBackgroundWorkService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_STATUS_TEXT, statusText)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(context.applicationContext, intent)
                } else {
                    context.applicationContext.startService(intent)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to start background work FGS safely: ${e.message}")
            }
        }

        fun updateProgress(context: Context, statusText: String) {
            if (!isRunning) return
            try {
                val intent = Intent(context, IshaBackgroundWorkService::class.java).apply {
                    action = ACTION_UPDATE
                    putExtra(EXTRA_STATUS_TEXT, statusText)
                }
                context.applicationContext.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to update background work status: ${e.message}")
            }
        }

        fun finish(context: Context, previewText: String, notifyUser: Boolean) {
            if (!isRunning && !notifyUser) return
            if (notifyUser) {
                hasUnseenBackgroundCompletion = true
            }
            try {
                val appCtx = context.applicationContext
                val safePreview = redactForNotification(previewText)
                if (!isRunning) {
                    if (notifyUser && safePreview.isNotBlank() && hasNotificationPermission(appCtx)) {
                        postReadyNotificationStatic(appCtx, safePreview)
                    }
                    return
                }
                val intent = Intent(appCtx, IshaBackgroundWorkService::class.java).apply {
                    action = ACTION_FINISH
                    putExtra(EXTRA_PREVIEW_TEXT, safePreview)
                    putExtra(EXTRA_NOTIFY_USER, notifyUser)
                }
                appCtx.startService(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to finish background work FGS: ${e.message}")
            }
        }

        fun cancel(context: Context) {
            if (!isRunning) return
            try {
                val intent = Intent(context.applicationContext, IshaBackgroundWorkService::class.java).apply {
                    action = ACTION_CANCEL
                }
                context.applicationContext.startService(intent)
            } catch (_: Exception) {}
        }

        fun dismissCompletionAlert(context: Context) {
            try {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(COMPLETION_NOTIFICATION_ID)
            } catch (_: Exception) {}
        }

        private fun ensureChannels(nm: NotificationManager) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val progressChannel = NotificationChannel(
                    CHANNEL_PROGRESS,
                    "ISHA Background Tasks",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Keeps ISHA reasoning and multi-step tool execution running when you switch apps."
                    setShowBadge(false)
                }
                val responseChannel = NotificationChannel(
                    CHANNEL_RESPONSES,
                    "ISHA Responses Ready",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Alerts when a backgrounded ISHA response completes."
                    setShowBadge(true)
                }
                nm.createNotificationChannel(progressChannel)
                nm.createNotificationChannel(responseChannel)
            }
        }

        private fun postReadyNotificationStatic(context: Context, safePreview: String) {
            if (!hasNotificationPermission(context)) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            ensureChannels(nm)
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("keep_current_session", true)
            }
            val pendingOpen = PendingIntent.getActivity(
                context,
                4424,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_RESPONSES)
                .setSmallIcon(R.mipmap.ic_launcher_round)
                .setContentTitle("ISHA • Response ready")
                .setContentText(safePreview)
                .setStyle(NotificationCompat.BigTextStyle().bigText(safePreview))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(pendingOpen)
                .build()
            nm.notify(COMPLETION_NOTIFICATION_ID, notif)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        (getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.let(::ensureChannels)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START, ACTION_UPDATE -> {
                val statusText = intent.getStringExtra(EXTRA_STATUS_TEXT)?.takeIf { it.isNotBlank() }
                    ?: "ISHA is finishing your task..."
                promoteOrUpdateForeground(statusText)
            }
            ACTION_FINISH -> {
                val notifyUser = intent.getBooleanExtra(EXTRA_NOTIFY_USER, false)
                val preview = intent.getStringExtra(EXTRA_PREVIEW_TEXT).orEmpty()
                stopForegroundCompat()
                isRunning = false
                if (notifyUser && preview.isNotBlank()) {
                    postReadyNotificationStatic(applicationContext, preview)
                }
                stopSelf()
            }
            ACTION_CANCEL -> {
                stopForegroundCompat()
                isRunning = false
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    private fun promoteOrUpdateForeground(statusText: String) {
        try {
            val notif = buildProgressNotification(statusText)
            if (!isRunning) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        PROGRESS_NOTIFICATION_ID,
                        notif,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                } else {
                    startForeground(PROGRESS_NOTIFICATION_ID, notif)
                }
                isRunning = true
            } else {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.notify(PROGRESS_NOTIFICATION_ID, notif)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Foreground promotion skipped cleanly: ${e.message}")
            isRunning = false
            stopSelf()
        }
    }

    private fun buildProgressNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("keep_current_session", true)
        }
        val pendingOpen = PendingIntent.getActivity(
            this,
            PROGRESS_NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(ACTION_STOP_FROM_NOTIF).setPackage(packageName)
        val pendingStop = PendingIntent.getBroadcast(
            this,
            PROGRESS_NOTIFICATION_ID + 10,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.mipmap.ic_launcher_round)
            .setContentTitle("ISHA")
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentIntent(pendingOpen)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", pendingStop)
            .build()
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
    }
}
