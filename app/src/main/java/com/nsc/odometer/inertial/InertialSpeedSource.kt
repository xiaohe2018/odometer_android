package com.nsc.odometer.inertial

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.sqrt

/** 惯性测速的一次对外快照。 */
data class InertialSnapshot(
    val speedMps: Double,
    val confidence: Float,
    val stationary: Boolean,
    val valid: Boolean,
)

/**
 * 惯性测速数据源：注册加速度计 + 旋转向量 + 陀螺仪，
 * 把设备系加速度换算到世界系（东-北-天）并剔除重力，再交给 [InertialEstimator]。
 *
 * 坐标系与 [SensorManager.getRotationMatrixFromVector] 一致：x = 东、y = 北、z = 天。
 *
 * 姿态优先使用 `TYPE_GAME_ROTATION_VECTOR`（陀螺仪 + 加速度计融合，**不含磁力计**），
 * 避免地铁 / 高铁车厢内牵引电机、扬声器、金属车体带来的磁场干扰；
 * 其航向是任意基准的，但本算法只取水平速度模长，不受影响。
 */
class InertialSpeedSource(context: Context) {

    private val sensorManager =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private val accelSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val rotationSensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val gyroSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val estimator = InertialEstimator()

    private var thread: HandlerThread? = null
    private var sensorHandler: Handler? = null
    private var outputHandler: Handler? = null
    private var callback: ((InertialSnapshot) -> Unit)? = null

    private val rotationMatrix = FloatArray(9)
    private var hasRotation = false
    private var gyroMagnitude = 0.0
    private var lastEmitNs = 0L

    /** 是否具备必要的传感器（加速度计 + 姿态）。 */
    val available: Boolean get() = accelSensor != null && rotationSensor != null

    /**
     * 开始采样。成功返回 true。
     * [onSnapshot] 会经 [outputHandler] 线程回调（约 10 Hz）。
     */
    fun start(outputHandler: Handler, onSnapshot: (InertialSnapshot) -> Unit): Boolean {
        val sm = sensorManager ?: return false
        val acc = accelSensor ?: return false
        val rot = rotationSensor ?: return false
        stop()

        this.outputHandler = outputHandler
        this.callback = onSnapshot

        val t = HandlerThread("odometer-imu").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        sensorHandler = h

        val okAccel = sm.registerListener(listener, acc, SensorManager.SENSOR_DELAY_GAME, h)
        val okRot = sm.registerListener(listener, rot, SensorManager.SENSOR_DELAY_GAME, h)
        gyroSensor?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME, h) }
        if (!okAccel || !okRot) {
            stop()
            return false
        }
        return true
    }

    /** 停止采样并释放监听器 / 线程。 */
    fun stop() {
        sensorManager?.let { sm -> runCatching { sm.unregisterListener(listener) } }
        thread?.quitSafely()
        thread = null
        sensorHandler = null
        outputHandler = null
        callback = null
        hasRotation = false
        gyroMagnitude = 0.0
        lastEmitNs = 0L
    }

    /**
     * 用 GPS 速度做锚点。
     * @param bearingRad 行进方向：正北为 0、顺时针为正（弧度）
     *
     * 投递到传感器线程执行，保证与采样回调严格按顺序应用。
     */
    fun anchor(speedMps: Double, bearingRad: Double, tNs: Long) {
        sensorHandler?.post { estimator.anchor(speedMps, bearingRad, tNs) }
    }

    /** 重置估计器状态（重新开始测速时调用）。 */
    fun resetEstimator() {
        sensorHandler?.post { estimator.reset() }
    }

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_GAME_ROTATION_VECTOR,
                Sensor.TYPE_ROTATION_VECTOR -> {
                    if (event.values.size >= 3) {
                        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                        hasRotation = true
                    }
                }

                Sensor.TYPE_GYROSCOPE -> {
                    val gx = event.values[0].toDouble()
                    val gy = event.values[1].toDouble()
                    val gz = event.values[2].toDouble()
                    gyroMagnitude = sqrt(gx * gx + gy * gy + gz * gz)
                }

                Sensor.TYPE_ACCELEROMETER -> onAccelerometer(event)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private fun onAccelerometer(event: SensorEvent) {
        if (!hasRotation) return
        val axd = event.values[0].toDouble()
        val ayd = event.values[1].toDouble()
        val azd = event.values[2].toDouble()
        // 设备系 -> 世界系（东-北-天）：world = R * device
        val wx = rotationMatrix[0] * axd + rotationMatrix[1] * ayd + rotationMatrix[2] * azd
        val wy = rotationMatrix[3] * axd + rotationMatrix[4] * ayd + rotationMatrix[5] * azd
        val wz = rotationMatrix[6] * axd + rotationMatrix[7] * ayd + rotationMatrix[8] * azd - GRAVITY

        val out = estimator.onSample(
            InertialEstimator.Sample(
                tNs = event.timestamp,
                ax = wx,
                ay = wy,
                az = wz,
                angularRateRad = gyroMagnitude,
            )
        )

        if (lastEmitNs != 0L && event.timestamp - lastEmitNs < EMIT_INTERVAL_NS) return
        lastEmitNs = event.timestamp
        val snapshot = InertialSnapshot(
            speedMps = out.speedMps,
            confidence = out.confidence,
            stationary = out.stationary,
            valid = out.valid,
        )
        outputHandler?.post { callback?.invoke(snapshot) }
    }

    private companion object {
        /** 重力加速度（m/s²）。加速度计静止时读数约为 +9.8（世界系 z 轴朝上）。 */
        const val GRAVITY = 9.80665

        /** 对外汇报间隔（纳秒），约 10 Hz。 */
        const val EMIT_INTERVAL_NS = 100_000_000L
    }
}
