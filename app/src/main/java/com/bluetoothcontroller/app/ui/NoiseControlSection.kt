package com.bluetoothcontroller.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bluetoothcontroller.app.R
import com.bluetoothcontroller.app.data.BluetoothDeviceModel
import com.bluetoothcontroller.app.noisecontrol.model.HeadphoneModel
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlError
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlMode
import com.bluetoothcontroller.app.noisecontrol.model.NoiseControlState
import com.bluetoothcontroller.app.ui.theme.ErrorRed
import com.bluetoothcontroller.app.ui.theme.PrimaryBlue
import com.bluetoothcontroller.app.ui.theme.StatusConnected
import com.bluetoothcontroller.app.ui.theme.StatusConnecting
import com.bluetoothcontroller.app.ui.theme.StatusDisconnecting

@Composable
fun DeviceNoiseControlPanel(
    state: NoiseControlState,
    onSelectMode: (NoiseControlMode) -> Unit,
    onSync: () -> Unit,
    onOpenModelPicker: () -> Unit
) {
    val model = state.model ?: return
    val clipboard = LocalClipboardManager.current
    var showDiagnostic by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .padding(bottom = 10.dp)
    ) {
        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f),
            thickness = 1.dp,
            modifier = Modifier.padding(bottom = 8.dp)
        )

        // Header: detected model + battery + sync
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(PrimaryBlue.copy(alpha = 0.14f))
                    .clickable { onOpenModelPicker() }
                    .padding(horizontal = 8.dp, vertical = 3.dp)
            ) {
                Text(
                    text = "${model.displayName} ▾",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = PrimaryBlue,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (state.isMonitoring && state.error == NoiseControlError.NONE) {
                Spacer(modifier = Modifier.width(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(StatusConnected.copy(alpha = 0.14f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(StatusConnected)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "Авто",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = StatusConnected,
                        maxLines = 1
                    )
                }
            }

            state.battery?.formatShort()?.let { batteryText ->
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = batteryText,
                    fontSize = 11.sp,
                    color = StatusConnected,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            } ?: Spacer(modifier = Modifier.weight(1f))

            IconButton(
                onClick = onSync,
                enabled = !state.isBusy,
                modifier = Modifier.size(28.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_refresh),
                    contentDescription = "Обновить режим",
                    tint = if (state.isBusy) StatusConnecting else PrimaryBlue,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        // Adaptive 3 or 4 mode chips
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            model.supportedModes.forEach { mode ->
                val isPending = state.isBusy && state.pendingMode == mode
                val isActive = !state.isBusy && state.currentMode == mode
                val bgColor = when {
                    isPending -> StatusConnecting.copy(alpha = 0.2f)
                    isActive -> PrimaryBlue
                    else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
                }
                val borderColor = when {
                    isPending -> StatusConnecting
                    isActive -> PrimaryBlue
                    else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                }
                val contentColor = when {
                    isPending -> StatusConnecting
                    isActive -> Color.White
                    else -> MaterialTheme.colorScheme.onSurface
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(10.dp))
                        .background(bgColor)
                        .border(1.dp, borderColor, RoundedCornerShape(10.dp))
                        .clickable(enabled = !state.isBusy) { onSelectMode(mode) }
                        .padding(vertical = 8.dp, horizontal = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        painter = painterResource(modeIconRes(mode)),
                        contentDescription = mode.labelRu,
                        tint = contentColor,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = mode.shortLabelRu,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }

        // Diagnostic banner if L2CAP blocked or error occurred
        when (state.error) {
            NoiseControlError.L2CAP_BLOCKED_BY_OS -> {
                Spacer(modifier = Modifier.height(8.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(StatusDisconnecting.copy(alpha = 0.14f))
                        .border(1.dp, StatusDisconnecting.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                        .clickable { showDiagnostic = !showDiagnostic }
                        .padding(10.dp)
                ) {
                    Text(
                        text = "Bluetooth-стек этой прошивки блокирует L2CAP PSM 0x1001 без root.",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = StatusDisconnecting
                    )
                    Text(
                        text = "Нажмите, чтобы показать/скрыть диагностику для проверки на вашем устройстве.",
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (showDiagnostic && !state.errorDetail.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = state.errorDetail,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        TextButton(
                            onClick = { clipboard.setText(AnnotatedString(state.errorDetail)) },
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Text("Скопировать диагностику", fontSize = 11.sp, color = PrimaryBlue)
                        }
                    }
                }
            }
            NoiseControlError.CONNECTION_FAILED,
            NoiseControlError.TIMEOUT,
            NoiseControlError.PERMISSION_DENIED,
            NoiseControlError.UNSUPPORTED_DEVICE -> {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = state.errorDetail ?: "Не удалось связаться с наушниками",
                    fontSize = 11.sp,
                    color = ErrorRed
                )
            }
            else -> Unit
        }
    }
}

@Composable
fun NoiseControlWidgetConfigCard(
    allDevices: List<BluetoothDeviceModel>,
    states: Map<String, NoiseControlState>,
    targetAddress: String?,
    onSelectTarget: (String?) -> Unit,
    backgroundMonitoringEnabled: Boolean = true,
    onToggleBackgroundMonitoring: (Boolean) -> Unit = {}
) {
    var showTargetPicker by remember { mutableStateOf(false) }

    val supportedDevices = allDevices.filter { states[it.address]?.model != null }
    val selectedName = if (targetAddress == null) {
        "Авто (активные наушники)"
    } else {
        allDevices.firstOrNull { it.address == targetAddress }?.name
            ?: states[targetAddress]?.deviceName
            ?: targetAddress
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
        )
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showTargetPicker = true }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_mode_anc),
                    contentDescription = null,
                    tint = PrimaryBlue,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Виджет режимов наушников",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Цель: $selectedName · Моделей: ${supportedDevices.size}",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = "Изменить",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = PrimaryBlue
                )
            }

            HorizontalDivider(
                modifier = Modifier.padding(horizontal = 14.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                thickness = 1.dp
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleBackgroundMonitoring(!backgroundMonitoringEnabled) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text(
                        text = "Мониторинг с наушников в фоне",
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "Автоматически обновлять режим при переключении с наушников",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = backgroundMonitoringEnabled,
                    onCheckedChange = onToggleBackgroundMonitoring,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                        checkedTrackColor = PrimaryBlue
                    )
                )
            }
        }
    }

    if (showTargetPicker) {
        AlertDialog(
            onDismissRequest = { showTargetPicker = false },
            title = { Text("Устройство для виджета режимов") },
            text = {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    onSelectTarget(null)
                                    showTargetPicker = false
                                }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = targetAddress == null, onClick = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text("Авто", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                Text(
                                    "Первые подключенные поддерживаемые наушники",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    items(allDevices) { device ->
                        val model = states[device.address]?.model
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    onSelectTarget(device.address)
                                    showTargetPicker = false
                                }
                                .padding(vertical = 8.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = targetAddress == device.address, onClick = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text(device.name, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                                Text(
                                    model?.displayName ?: "Модель не задана (можно выбрать в карточке)",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTargetPicker = false }) {
                    Text("Закрыть")
                }
            }
        )
    }
}

@Composable
fun HeadphoneModelPickerDialog(
    deviceName: String,
    currentModel: HeadphoneModel?,
    onSelectModel: (HeadphoneModel?) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Модель: $deviceName", maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                onSelectModel(null)
                                onDismiss()
                            }
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = currentModel == null, onClick = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Автоопределение / выключено", fontSize = 14.sp)
                    }
                }
                items(HeadphoneModel.entries) { model ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                onSelectModel(model)
                                onDismiss()
                            }
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = currentModel == model, onClick = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(model.displayName, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            Text(
                                "${model.brand.displayName} · ${model.supportedModes.size} реж.",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Закрыть")
            }
        }
    )
}

private fun modeIconRes(mode: NoiseControlMode): Int = when (mode) {
    NoiseControlMode.OFF -> R.drawable.ic_mode_off
    NoiseControlMode.ANC -> R.drawable.ic_mode_anc
    NoiseControlMode.TRANSPARENCY -> R.drawable.ic_mode_transparency
    NoiseControlMode.ADAPTIVE -> R.drawable.ic_mode_adaptive
}
