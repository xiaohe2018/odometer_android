package com.nsc.odometer.location

import android.content.Context

/**
 * 速度计算模式。
 *
 * - [AUTO] 通用速度模式：系统 `Location.speed` 优先，为 0 / 缺失时退回坐标差分推算
 * - [SYSTEM] 系统速度模式：`Location.getSpeed()` 返回什么就是什么，不做任何加工
 * - [COORDINATE] 坐标差分模式：只用相邻两帧坐标的距离（Location.distanceTo）算速度
 */
enum class SpeedMode(val key: String, val label: String) {
    AUTO("auto", "通用速度"),
    SYSTEM("system", "系统速度"),
    COORDINATE("coordinate", "坐标差分"),
    ;

    companion object {
        fun fromKey(key: String?): SpeedMode =
            entries.firstOrNull { it.key == key } ?: AUTO
    }
}

/** 记住用户选的速度模式。 */
object SpeedModePrefs {

    private const val PREFS_NAME = "speed_settings"
    private const val KEY_MODE = "speed_mode"

    fun load(context: Context): SpeedMode {
        val prefs = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return SpeedMode.fromKey(prefs.getString(KEY_MODE, null))
    }

    fun save(context: Context, mode: SpeedMode) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, mode.key)
            .apply()
    }
}
