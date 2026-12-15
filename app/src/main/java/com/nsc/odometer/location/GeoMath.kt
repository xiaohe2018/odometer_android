package com.nsc.odometer.location

import android.location.Location

/** 地理距离计算。 */
object GeoMath {

    /**
     * 两点距离（米），直接用 [Location.distanceTo]：
     * AOSP 内部是 WGS-84 椭球上的 Vincenty 反解，比球面 Haversine 更精确。
     */
    fun distanceMeters(from: Location, to: Location): Double =
        from.distanceTo(to).toDouble()
}
