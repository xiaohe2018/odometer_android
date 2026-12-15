package com.nsc.odometer.inertial

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * 惯性速度估计器（纯计算，无 Android 依赖，便于单元测试）。
 *
 * ## 输入
 * 世界坐标系（东-北-天）下的**线性加速度**（重力已由调用方剔除），单位 m/s²；
 * 以及设备角速度模长（rad/s，用来识别「手机被拿起 / 晃动」）。
 *
 * ## 输出
 * 水平速度模长（m/s）、置信度（0..1）、是否处于「停站锚点」状态。
 *
 * ## 算法
 * 1. 对水平加速度做一次积分得到水平速度矢量 v。
 *    二维矢量积分会自然包含转弯时的向心加速度；而对外只取速度模长，
 *    所以水平面的航向误差（陀螺仪漂移 / 磁场干扰）不影响结果。
 * 2. 用「停站」作为零速锚点（ZUPT）：持续静止且估计速度较小 → 判定停站，
 *    速度清零，并在停站期间在线估计加速度零偏 bias（消费级 IMU 的主要误差来源）。
 * 3. 置信度随「距离上次锚点的时间」线性衰减（默认 3 分钟衰减到 0），
 *    提醒调用方长时间纯惯性积分不可信。
 *
 * 仅适用于「手机固定在车上」的情况（桌板 / 座位 / 支架）；手持或放在口袋里不可用。
 */
class InertialEstimator(
    /** 判定「静止」的水平加速度阈值（m/s²）。 */
    private val stillAccelMps2: Double = 0.12,
    /** 判定「静止」的角速度阈值（rad/s，约 8.6°/s）。 */
    private val stillAngularRad: Double = 0.15,
    /** 连续静止保持多久才认为「停站」（纳秒）。 */
    private val stillHoldNs: Long = 1_000_000_000L,
    /** 速度低于该值才允许触发停站锚点（m/s，2.5 ≈ 9 km/h）。 */
    private val stopSpeedMps: Double = 2.5,
    /** 单帧加速度限幅（m/s²），滤掉撞击 / 开关门等脉冲。 */
    private val maxAccelMps2: Double = 3.0,
    /** 速度上限（m/s），170 ≈ 612 km/h，覆盖高铁。 */
    private val maxSpeedMps: Double = 170.0,
    /** 置信度衰减时间（纳秒），距离上次锚点超过该时间置信度为 0。 */
    private val anchorDecayNs: Long = 180_000_000_000L,
    /** 停站期间估计零偏的时间常数（秒）。 */
    private val biasTauSec: Double = 1.0,
) {

    /** 单帧传感器采样（世界系线性加速度，重力已剔除）。 */
    data class Sample(
        val tNs: Long,
        /** x = 东（m/s²） */
        val ax: Double,
        /** y = 北（m/s²） */
        val ay: Double,
        /** z = 天（m/s²），当前版本未参与积分，保留给后续扩展 */
        val az: Double = 0.0,
        /** 设备角速度模长（rad/s） */
        val angularRateRad: Double = 0.0,
    )

    /** 估计结果。 */
    data class Output(
        val speedMps: Double,
        val confidence: Float,
        val stationary: Boolean,
        val valid: Boolean,
    )

    // ---- 内部状态 ----
    private var vx = 0.0
    private var vy = 0.0
    private var biasX = 0.0
    private var biasY = 0.0
    private var stationary = false
    private var hasAnchor = false
    private var lastTNs = 0L
    private var lastAnchorNs = 0L
    private var stillSinceNs = -1L

    /**
     * 处理一帧采样并返回最新估计。
     * 线程不安全：调用方需要保证串行调用（[InertialSpeedSource] 在专用传感器线程上调用）。
     */
    fun onSample(s: Sample): Output {
        if (lastTNs != 0L && s.tNs <= lastTNs) return output(s.tNs)
        val dtNs = if (lastTNs == 0L) 0L else s.tNs - lastTNs
        lastTNs = s.tNs
        if (dtNs <= 0L) return output(s.tNs)
        // 采样缺口（例如息屏/切后台）最多按 200 ms 积分，避免一次性吃掉一大段
        val dt = min(dtNs / 1e9, 0.2)

        // 零偏补偿
        var ax = s.ax - biasX
        var ay = s.ay - biasY
        val hRaw = hypot(ax, ay)
        if (hRaw > maxAccelMps2) {
            val k = maxAccelMps2 / hRaw
            ax *= k
            ay *= k
        }
        val h = min(hRaw, maxAccelMps2)

        // 静止判定：水平加速度小 + 设备基本没转动
        val stillNow = h < stillAccelMps2 && s.angularRateRad < stillAngularRad
        if (stillNow) {
            if (stillSinceNs < 0L) stillSinceNs = s.tNs
        } else {
            stillSinceNs = -1L
        }

        if (stationary) {
            if (!stillNow) {
                // 起步：离开停站状态，从这一帧开始积分
                stationary = false
                stillSinceNs = -1L
                vx += ax * dt
                vy += ay * dt
            } else {
                // 仍在停站：零速约束 + 学习零偏（此时真实加速度为 0，测到的就是零偏）
                vx = 0.0
                vy = 0.0
                val k = min(1.0, dt / biasTauSec)
                biasX += k * (s.ax - biasX)
                biasY += k * (s.ay - biasY)
            }
        } else {
            val speedNow = hypot(vx, vy)
            val heldStill = stillSinceNs > 0L && (s.tNs - stillSinceNs) >= stillHoldNs
            if (stillNow && speedNow < stopSpeedMps && heldStill) {
                // 停站锚点（ZUPT）：速度清零
                stationary = true
                vx = 0.0
                vy = 0.0
                hasAnchor = true
                lastAnchorNs = s.tNs
                val k = min(1.0, dt / biasTauSec)
                biasX += k * (s.ax - biasX)
                biasY += k * (s.ay - biasY)
            } else {
                // 正常积分
                vx += ax * dt
                vy += ay * dt
                val sp = hypot(vx, vy)
                if (sp > maxSpeedMps) {
                    val k = maxSpeedMps / sp
                    vx *= k
                    vy *= k
                }
            }
        }

        return output(s.tNs)
    }

    /**
     * 用外部速度锚点（例如 GPS）重置速度矢量。
     * @param speedMps 速度大小（m/s）
     * @param bearingRad 行进方向：正北为 0、顺时针为正（弧度）
     * @param tNs 时间戳（纳秒，与 [Sample.tNs] 同一时基）
     */
    fun anchor(speedMps: Double, bearingRad: Double, tNs: Long) {
        val v = speedMps.coerceIn(0.0, maxSpeedMps)
        vx = v * sin(bearingRad)
        vy = v * cos(bearingRad)
        hasAnchor = true
        lastAnchorNs = tNs
        if (v < stopSpeedMps) {
            stationary = true
            stillSinceNs = tNs
        } else {
            stationary = false
            stillSinceNs = -1L
        }
    }

    /** 重置全部状态（停止 / 重新开始测速时调用）。 */
    fun reset() {
        vx = 0.0
        vy = 0.0
        biasX = 0.0
        biasY = 0.0
        stationary = false
        hasAnchor = false
        lastTNs = 0L
        lastAnchorNs = 0L
        stillSinceNs = -1L
    }

    private fun output(tNs: Long): Output {
        val speed = hypot(vx, vy)
        val confidence = if (!hasAnchor) 0f else {
            val since = (tNs - lastAnchorNs).coerceAtLeast(0L)
            (1.0 - since.toDouble() / anchorDecayNs).coerceIn(0.0, 1.0).toFloat()
        }
        return Output(
            speedMps = speed,
            confidence = confidence,
            stationary = stationary,
            valid = hasAnchor && confidence >= MIN_VALID_CONFIDENCE,
        )
    }

    companion object {
        /** 低于该置信度视为不可用。 */
        const val MIN_VALID_CONFIDENCE = 0.15f
    }
}
