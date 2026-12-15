package com.nsc.odometer.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nsc.odometer.BuildConfig
import com.nsc.odometer.location.LocationHelper
import com.nsc.odometer.location.SatelliteGroup
import com.nsc.odometer.location.SpeedMode
import com.nsc.odometer.location.SpeedMonitor
import com.nsc.odometer.location.SpeedSource
import com.nsc.odometer.location.SpeedState
import com.nsc.odometer.service.SpeedService
import com.nsc.odometer.ui.theme.AppAccent
import com.nsc.odometer.ui.theme.AppBackground
import com.nsc.odometer.ui.theme.AppTextSecondary
import java.util.Locale

/** 串联权限申请、系统定位开关与测速引擎的入口。 */
@Composable
fun SpeedRoute() {
    val context = LocalContext.current
    val state by SpeedMonitor.state.collectAsStateWithLifecycle()

    var hasPermission by remember { mutableStateOf(LocationHelper.hasAnyPermission(context)) }
    var locationEnabled by remember { mutableStateOf(LocationHelper.isLocationEnabled(context)) }

    LaunchedEffect(Unit) {
        SpeedMonitor.loadMode(context)
    }

    // 从系统设置页返回后刷新权限 / 开关状态
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasPermission = LocationHelper.hasAnyPermission(context)
                locationEnabled = LocationHelper.isLocationEnabled(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasPermission = LocationHelper.hasAnyPermission(context)
        locationEnabled = LocationHelper.isLocationEnabled(context)
        if (hasPermission && locationEnabled) SpeedService.start(context)
    }

    SpeedScreen(
        state = state,
        hasPermission = hasPermission,
        locationEnabled = locationEnabled,
        onPrimaryAction = {
            when {
                !hasPermission -> permissionLauncher.launch(requiredPermissions())
                !locationEnabled && !state.demo -> openLocationSettings(context)
                state.demo -> SpeedMonitor.reset()
                state.running -> SpeedService.stop(context)
                else -> SpeedService.start(context)
            }
        },
        onReset = {
            SpeedMonitor.reset()
            SpeedService.stop(context)
        },
        onSelectMode = { SpeedMonitor.setSpeedMode(context, it) },
        onStartDemo = { SpeedMonitor.startDemo() },
    )
}

@Composable
private fun SpeedScreen(
    state: SpeedState,
    hasPermission: Boolean,
    locationEnabled: Boolean,
    onPrimaryAction: () -> Unit,
    onReset: () -> Unit,
    onSelectMode: (SpeedMode) -> Unit,
    onStartDemo: () -> Unit,
) {
    var showSatellites by remember { mutableStateOf(false) }

    val primaryLabel = when {
        !hasPermission -> "授予定位权限"
        !locationEnabled && !state.demo -> "打开系统定位"
        state.demo -> "停止演示"
        state.running -> "暂停"
        else -> "开始测速"
    }
    val primaryColor = when {
        state.demo -> Color(0xFF334155)
        state.running -> Color(0xFFDC2626)
        else -> AppAccent
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF060C16), AppBackground, Color(0xFF0F1B2D))
                )
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.systemBars)
                .padding(horizontal = 24.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            StatusRow(state, onSatelliteClick = { showSatellites = true })

            Spacer(Modifier.height(16.dp))

            ModeSelector(mode = state.mode, onSelect = onSelectMode)

            Spacer(Modifier.weight(0.6f))

            SpeedDial(speedKmh = state.speedKmh, modifier = Modifier.fillMaxWidth(0.86f))

            Spacer(Modifier.height(28.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                StatItem("里程", String.format(Locale.US, "%.2f", state.distanceKm), "km")
                StatItem("最高", String.format(Locale.US, "%.0f", state.maxSpeedKmh), "km/h")
                StatItem("平均", String.format(Locale.US, "%.0f", state.avgSpeedKmh), "km/h")
                StatItem("用时", formatDuration(state.elapsedMillis), "")
            }

            if (state.message != null) {
                Spacer(Modifier.height(16.dp))
                Text(
                    text = state.message,
                    color = Color(0xFFFCA5A5),
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(Modifier.weight(1f))

            Button(
                onClick = onPrimaryAction,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(58.dp),
                shape = RoundedCornerShape(18.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = primaryColor,
                    contentColor = Color(0xFF06281A),
                ),
            ) {
                Text(primaryLabel, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onReset) {
                    Text("重置", color = AppTextSecondary, fontSize = 14.sp)
                }
                if (BuildConfig.DEBUG) {
                    TextButton(onClick = onStartDemo) {
                        Text("演示数据", color = Color(0xFF64748B), fontSize = 14.sp)
                    }
                }
            }
        }
    }

    if (showSatellites) {
        SatelliteDialog(state = state, onDismiss = { showSatellites = false })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusRow(state: SpeedState, onSatelliteClick: () -> Unit) {
    // accuracyMeters 只有在收到一次有效定位后才会 >= 0
    val hasFix = state.accuracyMeters > 0f
    val inertial = state.running && state.speedSource == SpeedSource.INERTIAL
    val stale = state.running && state.speedSource == SpeedSource.STALE
    val statusText = when {
        !state.running -> "未开始"
        inertial -> "惯性推算 ${(state.inertialConfidence * 100).toInt()}%"
        stale -> "无信号"
        !hasFix -> "搜星中…"
        else -> state.providerLabel
    }
    val statusDot = when {
        !state.running -> Color(0xFF64748B)
        inertial -> Color(0xFFFBBF24)
        stale -> Color(0xFFFCA5A5)
        !hasFix -> Color(0xFFFBBF24)
        else -> AppAccent
    }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Pill(text = statusText, dotColor = statusDot)
        if (state.inertialEnabled) {
            Pill(
                text = "惯性",
                dotColor = if (inertial) Color(0xFFFBBF24) else Color(0xFF60A5FA),
            )
        }
        if (state.accuracyMeters > 0f) {
            Pill(text = "精度 ±${"%.0f".format(Locale.US, state.accuracyMeters)} m")
        }
        if (state.satellitesVisible > 0) {
            Pill(
                text = "卫星 ${state.satellitesUsed}/${state.satellitesVisible}",
                modifier = Modifier.clickable { onSatelliteClick() },
            )
        }
    }
}

@Composable
private fun Pill(text: String, dotColor: Color? = null, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0xFF16233A))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (dotColor != null) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(dotColor)
                    .width(7.dp)
                    .height(7.dp)
            )
            Spacer(Modifier.width(6.dp))
        }
        Text(text = text, color = AppTextSecondary, fontSize = 12.sp)
    }
}

@Composable
private fun SatelliteDialog(state: SpeedState, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF111C2E),
        title = {
            Text(
                text = "卫星详情",
                color = Color(0xFFE2E8F0),
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column {
                Text(
                    text = "参与定位 ${state.satellitesUsed} / 跟踪 ${state.satellitesVisible}",
                    color = AppTextSecondary,
                    fontSize = 12.sp,
                )
                Spacer(Modifier.height(12.dp))
                if (state.satelliteGroups.isEmpty()) {
                    Text("暂无卫星数据", color = AppTextSecondary, fontSize = 13.sp)
                } else {
                    state.satelliteGroups.forEach { group ->
                        SatelliteDetailRow(group)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("关闭", color = AppAccent)
            }
        },
    )
}

@Composable
private fun SatelliteDetailRow(group: SatelliteGroup) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = group.name,
            color = Color(0xFFE2E8F0),
            fontSize = 14.sp,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = "${group.used} / ${group.visible}",
            color = if (group.used > 0) AppAccent else AppTextSecondary,
            fontSize = 14.sp,
            style = TextStyle(fontFeatureSettings = "tnum"),
        )
    }
}

@Composable
private fun ModeSelector(mode: SpeedMode, onSelect: (SpeedMode) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF132036))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SpeedMode.entries.forEach { item ->
            val selected = item == mode
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (selected) Color(0xFF1E3A2F) else Color.Transparent)
                    .clickable { onSelect(item) }
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = item.label,
                    color = if (selected) AppAccent else AppTextSecondary,
                    fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
private fun SpeedDial(speedKmh: Double, modifier: Modifier = Modifier) {
    // 表盘满格刻度：覆盖高铁（350 km/h）/ 飞机等高速场景
    val maxKmh = 400.0
    val progress = (speedKmh / maxKmh).coerceIn(0.0, 1.0).toFloat()

    Box(modifier = modifier.aspectRatio(1f), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = size.minDimension * 0.052f
            val inset = stroke / 2f + size.minDimension * 0.02f
            val arcSize = Size(size.width - inset * 2f, size.height - inset * 2f)
            val topLeft = Offset(inset, inset)

            drawArc(
                color = Color(0xFF1E293B),
                startAngle = 140f,
                sweepAngle = 260f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            drawArc(
                color = AppAccent,
                startAngle = 140f,
                sweepAngle = 260f * progress,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = String.format(Locale.US, "%.0f", speedKmh),
                fontSize = 92.sp,
                fontWeight = FontWeight.Black,
                color = Color.White,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
            Text(text = "km/h", color = AppTextSecondary, fontSize = 15.sp, letterSpacing = 2.sp)
        }
    }
}

@Composable
private fun StatItem(label: String, value: String, unit: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, color = AppTextSecondary, fontSize = 12.sp)
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                text = value,
                color = Color(0xFFE2E8F0),
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold,
                style = TextStyle(fontFeatureSettings = "tnum"),
            )
            if (unit.isNotEmpty()) {
                Spacer(Modifier.width(2.dp))
                Text(
                    text = unit,
                    color = Color(0xFF64748B),
                    fontSize = 11.sp,
                    modifier = Modifier.padding(bottom = 3.dp),
                )
            }
        }
    }
}

private fun formatDuration(ms: Long): String {
    val totalSec = ms / 1000
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) {
        String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    } else {
        String.format(Locale.US, "%02d:%02d", m, s)
    }
}

private fun requiredPermissions(): Array<String> = buildList {
    add(Manifest.permission.ACCESS_FINE_LOCATION)
    add(Manifest.permission.ACCESS_COARSE_LOCATION)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.POST_NOTIFICATIONS)
    }
}.toTypedArray()

private fun openLocationSettings(context: Context) {
    runCatching {
        context.startActivity(
            Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
