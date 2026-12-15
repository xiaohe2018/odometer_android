package com.nsc.odometer.location

/** 当前速度数值的来源。 */
enum class SpeedSource {
    /** 还没有速度数据。 */
    NONE,

    /** 来自 GNSS / 网络定位。 */
    GPS,

    /** GPS 断流后由 IMU 惯性推算得到（地铁、隧道等无信号场景）。 */
    INERTIAL,

    /** GPS 断流且惯性推算也不可用，速度数字已过期。 */
    STALE,
}
