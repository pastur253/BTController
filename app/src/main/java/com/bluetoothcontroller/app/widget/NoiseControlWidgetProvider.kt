package com.bluetoothcontroller.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.view.View
import android.widget.RemoteViews
import com.bluetoothcontroller.app.R
import com.bluetoothcontroller.app.noisecontrol.NoiseControlManager
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlError
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import com.bluetoothcontroller.app.ui.MainActivity

class NoiseControlWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (appWidgetId in appWidgetIds) {
            updateAppWidget(context, appWidgetManager, appWidgetId)
        }
        super.onUpdate(context, appWidgetManager, appWidgetIds)
    }

    companion object {
        const val ACTION_SET_NOISE_MODE = "com.bluetoothcontroller.app.ACTION_SET_NOISE_MODE"
        const val ACTION_REFRESH_NOISE_WIDGET = "com.bluetoothcontroller.app.ACTION_REFRESH_NOISE_WIDGET"
        const val ACTION_CONNECT_NOISE_DEVICE = "com.bluetoothcontroller.app.ACTION_CONNECT_NOISE_DEVICE"
        const val EXTRA_DEVICE_ADDRESS = "extra_noise_device_address"
        const val EXTRA_NOISE_MODE = "extra_noise_mode"

        private const val REQ_SETTINGS = 200
        private const val REQ_REFRESH = 201
        private const val REQ_CONNECT = 202
        private const val REQ_MODE_OFF = 203
        private const val REQ_MODE_ANC = 204
        private const val REQ_MODE_TRANSPARENCY = 205
        private const val REQ_MODE_ADAPTIVE = 206

        private data class ModeButtonBinding(
            val mode: NoiseControlMode,
            val containerId: Int,
            val labelId: Int,
            val requestCode: Int
        )

        private val MODE_BUTTONS = listOf(
            ModeButtonBinding(NoiseControlMode.OFF, R.id.noise_btn_off, R.id.noise_btn_off_label, REQ_MODE_OFF),
            ModeButtonBinding(NoiseControlMode.ANC, R.id.noise_btn_anc, R.id.noise_btn_anc_label, REQ_MODE_ANC),
            ModeButtonBinding(NoiseControlMode.TRANSPARENCY, R.id.noise_btn_transparency, R.id.noise_btn_transparency_label, REQ_MODE_TRANSPARENCY),
            ModeButtonBinding(NoiseControlMode.ADAPTIVE, R.id.noise_btn_adaptive, R.id.noise_btn_adaptive_label, REQ_MODE_ADAPTIVE)
        )

        fun updateAppWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val views = RemoteViews(context.packageName, R.layout.widget_noise_control_layout)
            val state = NoiseControlManager.getInstance(context).resolveWidgetState()

            // Settings / open app intent
            val settingsIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val settingsPendingIntent = PendingIntent.getActivity(
                context,
                REQ_SETTINGS,
                settingsIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.noise_widget_btn_settings, settingsPendingIntent)

            // Refresh intent
            val refreshIntent = Intent(context, NoiseControlWidgetActionReceiver::class.java).apply {
                action = ACTION_REFRESH_NOISE_WIDGET
                state?.address?.let { putExtra(EXTRA_DEVICE_ADDRESS, it) }
            }
            val refreshPendingIntent = PendingIntent.getBroadcast(
                context,
                REQ_REFRESH,
                refreshIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.noise_widget_btn_refresh, refreshPendingIntent)

            if (state == null || state.model == null) {
                views.setTextViewText(R.id.noise_widget_device_name, context.getString(R.string.noise_widget_name))
                views.setTextViewText(R.id.noise_widget_subtitle, "Не выбраны наушники")
                views.setTextColor(R.id.noise_widget_subtitle, Color.parseColor("#9DA8B9"))
                views.setViewVisibility(R.id.noise_widget_buttons_row, View.GONE)
                views.setViewVisibility(R.id.noise_widget_status_row, View.VISIBLE)
                views.setTextViewText(R.id.noise_widget_status_text, context.getString(R.string.noise_widget_no_device))
                views.setTextColor(R.id.noise_widget_status_text, Color.parseColor("#9DA8B9"))
                views.setViewVisibility(R.id.noise_widget_btn_connect, View.GONE)
                views.setOnClickPendingIntent(R.id.noise_widget_status_row, settingsPendingIntent)
                appWidgetManager.updateAppWidget(appWidgetId, views)
                return
            }

            val model = state.model
            views.setTextViewText(R.id.noise_widget_device_name, state.deviceName)

            val batteryShort = state.battery?.formatShort()
            val subtitleText = buildString {
                append(model.displayName)
                if (!batteryShort.isNullOrBlank()) {
                    append(" · ")
                    append(batteryShort)
                } else if (state.isBusy) {
                    append(" · Переключение...")
                } else if (!state.isConnected) {
                    append(" · Отключено")
                }
            }
            views.setTextViewText(R.id.noise_widget_subtitle, subtitleText)
            val subtitleColor = when {
                state.isBusy -> Color.parseColor("#FBBF24")
                state.isConnected -> Color.parseColor("#4ADE80")
                else -> Color.parseColor("#9DA8B9")
            }
            views.setTextColor(R.id.noise_widget_subtitle, subtitleColor)

            if (!state.isConnected) {
                views.setViewVisibility(R.id.noise_widget_buttons_row, View.GONE)
                views.setViewVisibility(R.id.noise_widget_status_row, View.VISIBLE)
                views.setTextViewText(R.id.noise_widget_status_text, context.getString(R.string.noise_widget_disconnected))
                views.setTextColor(R.id.noise_widget_status_text, Color.parseColor("#9DA8B9"))
                views.setViewVisibility(R.id.noise_widget_btn_connect, View.VISIBLE)

                val connectIntent = Intent(context, NoiseControlWidgetActionReceiver::class.java).apply {
                    action = ACTION_CONNECT_NOISE_DEVICE
                    putExtra(EXTRA_DEVICE_ADDRESS, state.address)
                }
                val connectPendingIntent = PendingIntent.getBroadcast(
                    context,
                    REQ_CONNECT,
                    connectIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                views.setOnClickPendingIntent(R.id.noise_widget_btn_connect, connectPendingIntent)
                appWidgetManager.updateAppWidget(appWidgetId, views)
                return
            }

            // Connected: show adaptive 3 or 4 buttons
            views.setViewVisibility(R.id.noise_widget_buttons_row, View.VISIBLE)
            val supported = model.supportedModes

            for (binding in MODE_BUTTONS) {
                if (!supported.contains(binding.mode)) {
                    views.setViewVisibility(binding.containerId, View.GONE)
                    continue
                }
                views.setViewVisibility(binding.containerId, View.VISIBLE)

                val isPending = state.isBusy && state.pendingMode == binding.mode
                val isActive = !state.isBusy && state.currentMode == binding.mode

                val bgRes = when {
                    isPending -> R.drawable.widget_mode_btn_pending_bg
                    isActive -> R.drawable.widget_mode_btn_active_bg
                    else -> R.drawable.widget_mode_btn_inactive_bg
                }
                views.setInt(binding.containerId, "setBackgroundResource", bgRes)

                val textColor = when {
                    isPending -> Color.parseColor("#FBBF24")
                    isActive -> Color.parseColor("#FFFFFF")
                    else -> Color.parseColor("#CBD5E1")
                }
                views.setTextColor(binding.labelId, textColor)

                val modeIntent = Intent(context, NoiseControlWidgetActionReceiver::class.java).apply {
                    action = ACTION_SET_NOISE_MODE
                    putExtra(EXTRA_DEVICE_ADDRESS, state.address)
                    putExtra(EXTRA_NOISE_MODE, binding.mode.id)
                }
                val modePendingIntent = PendingIntent.getBroadcast(
                    context,
                    binding.requestCode,
                    modeIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                views.setOnClickPendingIntent(binding.containerId, modePendingIntent)
            }

            // Show compact diagnostic/error line beneath buttons if needed
            when (state.error) {
                NoiseControlError.L2CAP_BLOCKED_BY_OS -> {
                    views.setViewVisibility(R.id.noise_widget_status_row, View.VISIBLE)
                    views.setViewVisibility(R.id.noise_widget_btn_connect, View.GONE)
                    views.setTextViewText(R.id.noise_widget_status_text, context.getString(R.string.noise_widget_l2cap_blocked))
                    views.setTextColor(R.id.noise_widget_status_text, Color.parseColor("#FB923C"))
                    views.setOnClickPendingIntent(R.id.noise_widget_status_row, settingsPendingIntent)
                }
                NoiseControlError.CONNECTION_FAILED,
                NoiseControlError.TIMEOUT,
                NoiseControlError.PERMISSION_DENIED,
                NoiseControlError.UNSUPPORTED_DEVICE -> {
                    views.setViewVisibility(R.id.noise_widget_status_row, View.VISIBLE)
                    views.setViewVisibility(R.id.noise_widget_btn_connect, View.GONE)
                    val message = state.errorDetail?.take(70) ?: "Не удалось переключить режим"
                    views.setTextViewText(R.id.noise_widget_status_text, message)
                    views.setTextColor(R.id.noise_widget_status_text, Color.parseColor("#EF4444"))
                    views.setOnClickPendingIntent(R.id.noise_widget_status_row, settingsPendingIntent)
                }
                else -> {
                    views.setViewVisibility(R.id.noise_widget_status_row, View.GONE)
                }
            }

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }

        fun updateAllWidgets(context: Context) {
            val appWidgetManager = AppWidgetManager.getInstance(context)
            val widgetIds = appWidgetManager.getAppWidgetIds(
                ComponentName(context, NoiseControlWidgetProvider::class.java)
            )
            for (id in widgetIds) {
                updateAppWidget(context, appWidgetManager, id)
            }
        }
    }
}
