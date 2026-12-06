package com.galleryorg.app.service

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
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.galleryorg.app.MainActivity
import com.galleryorg.app.R
import com.galleryorg.app.data.CategorizationMode
import com.galleryorg.app.data.OrganizerProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class OrganizerForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotifyMs: Long = 0L
    private var lastPercent: Int = -1
    private var lastPhaseTag: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                OrganizerSessionManager.getInstance(this).cancel()
                stopServiceCleanly()
                return START_NOT_STICKY
            }

            ACTION_START_LOCAL -> {
                val inputUri = intent.getStringExtra(EXTRA_INPUT_URI)?.let(Uri::parse)
                val outputUri = intent.getStringExtra(EXTRA_OUTPUT_URI)?.let(Uri::parse)
                val modeName = intent.getStringExtra(EXTRA_MODE) ?: CategorizationMode.AUTO.name
                val criteria = intent.getStringExtra(EXTRA_CRITERIA).orEmpty()
                val mode = CategorizationMode.entries.firstOrNull { it.name == modeName }
                    ?: CategorizationMode.AUTO

                if (inputUri == null || outputUri == null) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }

                promoteToForeground(
                    buildProgressNotification(
                        title = "Starting Fast Local AI...",
                        text = "Preparing photos",
                        percent = 0,
                        indeterminate = true
                    )
                )
                acquireWakeLock()
                startObservingProgress()
                OrganizerSessionManager.getInstance(this).startLocalFast(
                    inputTreeUri = inputUri,
                    outputTreeUri = outputUri,
                    mode = mode,
                    userCriteria = criteria
                )
            }

            ACTION_START_CLOUD -> {
                val apiKey = intent.getStringExtra(EXTRA_API_KEY).orEmpty()
                val model = intent.getStringExtra(EXTRA_MODEL).orEmpty()
                val inputUri = intent.getStringExtra(EXTRA_INPUT_URI)?.let(Uri::parse)
                val outputUri = intent.getStringExtra(EXTRA_OUTPUT_URI)?.let(Uri::parse)
                val modeName = intent.getStringExtra(EXTRA_MODE) ?: CategorizationMode.AUTO.name
                val criteria = intent.getStringExtra(EXTRA_CRITERIA).orEmpty()
                val batchSize = intent.getIntExtra(EXTRA_BATCH_SIZE, 10)
                val mode = CategorizationMode.entries.firstOrNull { it.name == modeName }
                    ?: CategorizationMode.AUTO

                if (inputUri == null || outputUri == null || apiKey.isBlank()) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }

                promoteToForeground(
                    buildProgressNotification(
                        title = "Starting Gemini Organizer...",
                        text = "Preparing photos",
                        percent = 0,
                        indeterminate = true
                    )
                )
                acquireWakeLock()
                startObservingProgress()
                OrganizerSessionManager.getInstance(this).startCloudGemini(
                    apiKey = apiKey,
                    preferredModel = model,
                    inputTreeUri = inputUri,
                    outputTreeUri = outputUri,
                    mode = mode,
                    userCriteria = criteria,
                    batchSize = batchSize
                )
            }

            else -> {
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        OrganizerSessionManager.getInstance(this).cancel()
        postResultNotification(
            title = "Organizing paused by system limit",
            text = "Android background time limit reached. Reopen the app to continue."
        )
        stopServiceCleanly()
    }

    override fun onDestroy() {
        observerJob?.cancel()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startObservingProgress() {
        observerJob?.cancel()
        lastNotifyMs = 0L
        lastPercent = -1
        lastPhaseTag = ""

        val session = OrganizerSessionManager.getInstance(this)
        observerJob = serviceScope.launch {
            session.progress.collect { progress ->
                when (progress) {
                    is OrganizerProgress.Scanning -> {
                        val text = if (progress.foundCount > 0) {
                            "Found ${progress.foundCount} photos"
                        } else {
                            "Scanning input directory..."
                        }
                        maybeUpdateProgressNotification(
                            phaseTag = "scan",
                            title = "Scanning Gallery...",
                            text = text,
                            percent = 0,
                            indeterminate = true,
                            force = lastPhaseTag != "scan"
                        )
                    }

                    is OrganizerProgress.Processing -> {
                        val pct = progress.percent
                        val title = "Organizing Gallery ($pct%)"
                        val text = "${progress.processedCount}/${progress.totalCount} • ${progress.statusMessage}"
                        maybeUpdateProgressNotification(
                            phaseTag = "proc",
                            title = title,
                            text = text,
                            percent = pct,
                            indeterminate = false,
                            force = (pct != lastPercent) || (lastPhaseTag != "proc")
                        )
                    }

                    is OrganizerProgress.ReadyForReview -> {
                        val s = progress.summary
                        postResultNotification(
                            title = "Gallery Organized (${s.succeeded}/${s.totalProcessed})",
                            text = "Tap to review categories and accept or reject changes."
                        )
                        stopServiceCleanly()
                    }

                    is OrganizerProgress.Error -> {
                        postResultNotification(
                            title = "Gallery Organizing Failed",
                            text = progress.message
                        )
                        stopServiceCleanly()
                    }

                    is OrganizerProgress.Finalizing -> {
                        maybeUpdateProgressNotification(
                            phaseTag = "fin",
                            title = "Finalizing...",
                            text = progress.message,
                            percent = 100,
                            indeterminate = true,
                            force = true
                        )
                    }

                    is OrganizerProgress.Completed -> {
                        postResultNotification(
                            title = "Gallery Organizer Done",
                            text = progress.message
                        )
                        stopServiceCleanly()
                    }

                    is OrganizerProgress.Idle -> {
                        // Do not auto-stop on initial Idle before startCollecting settles
                    }
                }
            }
        }
    }

    private fun maybeUpdateProgressNotification(
        phaseTag: String,
        title: String,
        text: String,
        percent: Int,
        indeterminate: Boolean,
        force: Boolean
    ) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotifyMs < NOTIFY_THROTTLE_MS) return
        if (now - lastNotifyMs < 200L && phaseTag == lastPhaseTag && percent == lastPercent) return

        lastNotifyMs = now
        lastPercent = percent
        lastPhaseTag = phaseTag

        if (!canPostNotifications()) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(
            PROGRESS_NOTIFICATION_ID,
            buildProgressNotification(title, text, percent, indeterminate)
        )
    }

    private fun postResultNotification(title: String, text: String) {
        if (!canPostNotifications()) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_COMPLETE_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()

        nm.notify(COMPLETE_NOTIFICATION_ID, notification)
    }

    private fun promoteToForeground(notification: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, PROGRESS_NOTIFICATION_ID, notification, fgsType)
    }

    private fun buildProgressNotification(
        title: String,
        text: String,
        percent: Int,
        indeterminate: Boolean
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OrganizerForegroundService::class.java).apply {
                action = ACTION_CANCEL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_PROGRESS_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(100, percent.coerceIn(0, 100), indeterminate)
            .setContentIntent(openIntent)
            .addAction(0, "Cancel", cancelIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun ensureNotificationChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val progressChannel = NotificationChannel(
            CHANNEL_PROGRESS_ID,
            "Organizing Progress",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows live progress while organizing photos in the background"
            setShowBadge(false)
        }
        val completeChannel = NotificationChannel(
            CHANNEL_COMPLETE_ID,
            "Organizing Results",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Alerts when background photo organizing finishes or encounters an error"
        }
        nm.createNotificationChannel(progressChannel)
        nm.createNotificationChannel(completeChannel)
    }

    private fun canPostNotifications(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "GalleryOrganizer::BackgroundOrganizeWakeLock"
        ).apply {
            setReferenceCounted(false)
            acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
    }

    private fun stopServiceCleanly() {
        observerJob?.cancel()
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val CHANNEL_PROGRESS_ID = "organizer_progress"
        private const val CHANNEL_COMPLETE_ID = "organizer_complete"
        private const val PROGRESS_NOTIFICATION_ID = 1001
        private const val COMPLETE_NOTIFICATION_ID = 1002
        private const val NOTIFY_THROTTLE_MS = 400L
        private const val WAKE_LOCK_TIMEOUT_MS = 60 * 60 * 1000L

        const val ACTION_START_LOCAL = "com.galleryorg.app.action.START_LOCAL"
        const val ACTION_START_CLOUD = "com.galleryorg.app.action.START_CLOUD"
        const val ACTION_CANCEL = "com.galleryorg.app.action.CANCEL"

        private const val EXTRA_API_KEY = "extra_api_key"
        private const val EXTRA_MODEL = "extra_model"
        private const val EXTRA_INPUT_URI = "extra_input_uri"
        private const val EXTRA_OUTPUT_URI = "extra_output_uri"
        private const val EXTRA_MODE = "extra_mode"
        private const val EXTRA_CRITERIA = "extra_criteria"
        private const val EXTRA_BATCH_SIZE = "extra_batch_size"

        fun startLocalFast(
            context: Context,
            inputTreeUri: Uri,
            outputTreeUri: Uri,
            mode: CategorizationMode,
            userCriteria: String
        ) {
            val intent = Intent(context, OrganizerForegroundService::class.java).apply {
                action = ACTION_START_LOCAL
                putExtra(EXTRA_INPUT_URI, inputTreeUri.toString())
                putExtra(EXTRA_OUTPUT_URI, outputTreeUri.toString())
                putExtra(EXTRA_MODE, mode.name)
                putExtra(EXTRA_CRITERIA, userCriteria)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun startCloudGemini(
            context: Context,
            apiKey: String,
            preferredModel: String,
            inputTreeUri: Uri,
            outputTreeUri: Uri,
            mode: CategorizationMode,
            userCriteria: String,
            batchSize: Int
        ) {
            val intent = Intent(context, OrganizerForegroundService::class.java).apply {
                action = ACTION_START_CLOUD
                putExtra(EXTRA_API_KEY, apiKey)
                putExtra(EXTRA_MODEL, preferredModel)
                putExtra(EXTRA_INPUT_URI, inputTreeUri.toString())
                putExtra(EXTRA_OUTPUT_URI, outputTreeUri.toString())
                putExtra(EXTRA_MODE, mode.name)
                putExtra(EXTRA_CRITERIA, userCriteria)
                putExtra(EXTRA_BATCH_SIZE, batchSize)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun cancel(context: Context) {
            val intent = Intent(context, OrganizerForegroundService::class.java).apply {
                action = ACTION_CANCEL
            }
            runCatching { context.startService(intent) }
        }
    }
}
