package com.nsc.odometer.location

import android.location.Location
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** 地理距离计算。 */
object GeoMath {

    /**
     * 两点距离（米），直接用 [Location.distanceTo]：
     * AOSP 内部是 WGS-84 椭球上的 Vincenty 反解，比球面 Haversine 更精确。
     */
    fun distanceMeters(from: Location, to: Location): Double =
        from.distanceTo(to).toDouble()

    /**
     * 从 [from] 指向 [to] 的初始方位角（弧度）：正北为 0、顺时针为正。
     * 球面近似，对几百米内的行进方向足够精确；用于 GPS 速度锚点。
     * 两点重合时返回 0。
     */
    fun bearingRadians(from: Location, to: Location): Double {
        val lat1 = Math.toRadians(from.latitude)
        val lat2 = Math.toRadians(to.latitude)
        val dLon = Math.toRadians(to.longitude - from.longitude)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        return (atan2(y, x) + 2 * Math.PI) % (2 * Math.PI)
    }
}
