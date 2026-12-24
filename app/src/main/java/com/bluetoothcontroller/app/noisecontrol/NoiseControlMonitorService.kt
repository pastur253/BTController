package com.bluetoothcontroller.app.noisecontrol

import android.app.ForegroundServiceStartNotAllowedException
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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.bluetoothcontroller.app.R
import com.bluetoothcontroller.app.bluetooth.BluetoothController
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlError
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlState
import com.bluetoothcontroller.app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class NoiseControlMonitorService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var observerJob: Job? = null
    private var lastSnapshot: NotificationSnapshot? = null

    private data class NotificationSnapshot(
        val title: String,
        val text: String,
        val keepRunning: Boolean
    )

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val noiseManager = NoiseControlManager.getInstance(applicationContext)
        val initialSnapshot = computeSnapshot(
            states = noiseManager.states.value,
            backgroundEnabled = noiseManager.backgroundMonitoringEnabled.value
        )

        try {
            startForegroundCompat(buildNotification(initialSnapshot.title, initialSnapshot.text))
            lastSnapshot = initialSnapshot
        } catch (se: SecurityException) {
            Log.w(TAG, "Missing permission for foreground service: ${se.message}")
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_STOP) {
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        if (observerJob == null || observerJob?.isActive != true) {
            observerJob = serviceScope.launch {
                if (noiseManager.states.value.isEmpty()) {
                    noiseManager.refreshDevices(syncConnected = false).join()
                }
                noiseManager.reconcileMonitoring()

                combine(
                    noiseManager.states,
                    noiseManager.backgroundMonitoringEnabled
                ) { states, bgEnabled ->
                    computeSnapshot(states, bgEnabled)
                }.collect { snapshot ->
                    if (!snapshot.keepRunning) {
                        stopSelfCleanly()
                        return@collect
                    }
                    if (snapshot != lastSnapshot) {
                        lastSnapshot = snapshot
                        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                        manager?.notify(
                            NOTIFICATION_ID,
                            buildNotification(snapshot.title, snapshot.text)
                        )
                    }
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        serviceScope.cancel()
        observerJob = null
        lastSnapshot = null
        isRunning = false
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopSelfCleanly() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun computeSnapshot(
        states: Map<String, NoiseControlState>,
        backgroundEnabled: Boolean
    ): NotificationSnapshot {
        val eligible = states.values.filter { state ->
            state.isConnected && state.model != null && (state.isMonitoring || !isNonRetryableError(state.error))
        }

        if (!backgroundEnabled || eligible.isEmpty()) {
            return NotificationSnapshot(
                title = "BT Controller",
                text = "Подключение к наушникам...",
                keepRunning = false
            )
        }

        return if (eligible.size == 1) {
            val state = eligible.first()
            val modeText = state.currentMode?.labelRu ?: "ожидание..."
            val batteryText = state.battery?.formatShort()
            val text = buildString {
                append("Режим: ")
                append(modeText)
                if (!batteryText.isNullOrBlank()) {
                    append(" · ")
                    append(batteryText)
                }
            }
            NotificationSnapshot(
                title = state.deviceName,
                text = text,
                keepRunning = true
            )
        } else {
            val summary = eligible.joinToString(" · ") { state ->
                val mode = state.currentMode?.shortLabelRu ?: "—"
                "${state.deviceName}: $mode"
            }
            NotificationSnapshot(
                title = "Мониторинг наушников (${eligible.size})",
                text = summary,
                keepRunning = true
            )
        }
    }

    private fun isNonRetryableError(error: NoiseControlError): Boolean {
        return error == NoiseControlError.L2CAP_BLOCKED_BY_OS ||
            error == NoiseControlError.UNSUPPORTED_DEVICE ||
            error == NoiseControlError.PERMISSION_DENIED
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.noise_monitor_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.noise_monitor_channel_desc)
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_headphones)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(pendingIntent)
            .build()
    }

    companion object {
        private const val TAG = "NoiseControlMonitorSvc"
        const val CHANNEL_ID = "noise_control_monitor"
        const val NOTIFICATION_ID = 4101
        const val ACTION_START = "com.bluetoothcontroller.app.ACTION_START_NOISE_MONITOR"
        const val ACTION_STOP = "com.bluetoothcontroller.app.ACTION_STOP_NOISE_MONITOR"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun startIfAllowed(context: Context): Boolean {
            if (isRunning) return true
            if (!BluetoothController.getInstance(context).hasPermissions()) {
                return false
            }
            val intent = Intent(context, NoiseControlMonitorService::class.java).apply {
                action = ACTION_START
            }
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (t: Throwable) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && t is ForegroundServiceStartNotAllowedException) {
                    Log.w(TAG, "Foreground service start not allowed from background: ${t.message}")
                } else if (t is SecurityException || t is IllegalStateException) {
                    Log.w(TAG, "Unable to start foreground monitor service: ${t.message}")
                } else {
                    Log.w(TAG, "Unexpected error starting monitor service: ${t.javaClass.simpleName}: ${t.message}")
                }
                false
            }
        }

        fun stop(context: Context) {
            if (!isRunning) return
            try {
                context.stopService(Intent(context, NoiseControlMonitorService::class.java))
            } catch (t: Throwable) {
                Log.w(TAG, "Unable to stop monitor service: ${t.message}")
            }
        }
    }
}
