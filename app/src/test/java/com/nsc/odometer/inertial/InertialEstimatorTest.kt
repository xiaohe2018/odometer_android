package com.nsc.odometer.inertial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [InertialEstimator] 的合成数据测试。
 *
 * 模拟方式：固定 50 Hz（每 20 ms 一帧），传入「真实加速度 + 传感器零偏」的世界系线性加速度。
 */
class InertialEstimatorTest {

    private companion object {
        const val DT_NS = 20_000_000L // 50 Hz
        const val SAMPLES_PER_SEC = 50
    }

    /** 简化驱动：控制时间戳 + 批量喂数据。 */
    private class Sim(val est: InertialEstimator = InertialEstimator()) {
        var tNs = 0L
        var last: InertialEstimator.Output? = null

        fun step(ax: Double, ay: Double, gyro: Double = 0.0): InertialEstimator.Output {
            tNs += DT_NS
            val out = est.onSample(InertialEstimator.Sample(tNs, ax, ay, az = 0.0, angularRateRad = gyro))
            last = out
            return out
        }

        fun feed(ax: Double, ay: Double, seconds: Double, gyro: Double = 0.0) {
            repeat((seconds * SAMPLES_PER_SEC).toInt()) { step(ax, ay, gyro) }
        }
    }

    @Test
    fun `stationary learns bias then integrates acceleration`() {
        // 传感器零偏：静止时仍能读到 (0.05, -0.02) m/s²
        val bx = 0.05
        val by = -0.02
        val sim = Sim()

        // 1) 静止 6 秒：应自动建立停站锚点并学习零偏
        sim.feed(bx, by, seconds = 6.0)
        var out = sim.last!!
        assertTrue("静止一段时间后应有效", out.valid)
        assertTrue("应判定为停站", out.stationary)
        assertEquals(0.0, out.speedMps, 0.01)

        // 2) 以 1 m/s² 加速 10 秒 → 约 10 m/s（零偏被扣掉）
        sim.feed(bx + 1.0, by, seconds = 10.0)
        out = sim.last!!
        assertFalse(out.stationary)
        assertEquals(10.0, out.speedMps, 0.5)

        // 3) 匀速巡航 60 秒：不能误判停站把速度清零
        sim.feed(bx, by, seconds = 60.0)
        out = sim.last!!
        assertFalse("匀速巡航不应该触发停站锚点", out.stationary)
        assertEquals(10.0, out.speedMps, 1.0)

        // 4) 以 -1 m/s² 制动 10 秒后停稳 2 秒 → 速度归零
        sim.feed(bx - 1.0, by, seconds = 10.0)
        sim.feed(bx, by, seconds = 2.0)
        out = sim.last!!
        assertTrue("制动停稳后应重新建立停站锚点", out.stationary)
        assertEquals(0.0, out.speedMps, 0.05)
    }

    @Test
    fun `residual bias is removed while stationary`() {
        val bx = 0.04
        val by = -0.03
        val sim = Sim()
        sim.feed(bx, by, seconds = 5.0)
        // 继续静止：速度不应随时间漂走
        sim.feed(bx, by, seconds = 120.0)
        val out = sim.last!!
        assertEquals(0.0, out.speedMps, 0.001)
        assertTrue(out.stationary)
    }

    @Test
    fun `gps anchor sets velocity vector`() {
        val sim = Sim()
        sim.feed(0.0, 0.0, seconds = 0.5)
        assertFalse("没有锚点前应无效", sim.last!!.valid)

        // 向东 30 m/s（bearing = 90°）
        sim.est.anchor(30.0, Math.PI / 2, sim.tNs)
        sim.feed(0.0, 0.0, seconds = 1.0)
        var out = sim.last!!
        assertTrue(out.valid)
        assertFalse(out.stationary)
        assertEquals(30.0, out.speedMps, 0.02)

        // 再加速 0.5 m/s² × 10 s → +5 m/s
        sim.feed(0.5, 0.0, seconds = 10.0)
        out = sim.last!!
        assertEquals(35.0, out.speedMps, 0.3)
    }

    @Test
    fun `confidence decays linearly from last anchor`() {
        val sim = Sim()
        sim.feed(0.0, 0.0, seconds = 0.5)
        sim.est.anchor(10.0, 0.0, sim.tNs)
        sim.feed(0.0, 0.0, seconds = 60.0)
        val out = sim.last!!
        assertEquals(1.0 - 60.0 / 180.0, out.confidence.toDouble(), 0.02)
        assertTrue(out.valid)
    }

    @Test
    fun `speed is clamped to max`() {
        val sim = Sim()
        sim.est.anchor(0.0, 0.0, sim.tNs)
        sim.feed(3.0, 0.0, seconds = 60.0)
        var out = sim.last!!
        assertEquals(170.0, out.speedMps, 0.01)

        // 制动回来也不应该出现负速度
        sim.feed(-3.0, 0.0, seconds = 100.0)
        out = sim.last!!
        assertTrue(out.speedMps >= 0.0)
    }

    @Test
    fun `single impact spike is rejected by clamp`() {
        val sim = Sim()
        sim.feed(0.0, 0.0, seconds = 2.0) // 停站锚点
        sim.feed(50.0, 0.0, seconds = 0.02) // 一帧 50 m/s² 的冲击
        val out = sim.last!!
        assertTrue("单帧冲击不应把速度打到天上去", out.speedMps < 0.1)
    }

    @Test
    fun `stationary requires sustained stillness`() {
        val sim = Sim()
        sim.feed(0.0, 0.0, seconds = 0.5) // 静止不足 1 秒
        val out = sim.last!!
        assertFalse("静止不足 hold 时间不应建立停站锚点", out.valid)

        sim.feed(0.0, 0.0, seconds = 1.0)
        assertTrue(sim.last!!.valid)
        assertTrue(sim.last!!.stationary)
    }

    @Test
    fun `high angular rate prevents stationary detection`() {
        val sim = Sim()
        // 手机被拿着晃动：加速度很小但角速度很大
        sim.feed(0.0, 0.0, seconds = 2.0, gyro = 1.0)
        assertFalse("陀螺仪读数大时不应判定停站", sim.last!!.stationary)
        assertFalse(sim.last!!.valid)
    }
}
