package com.nsc.odometer.location

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.nsc.odometer.BuildConfig
import com.nsc.odometer.inertial.InertialSnapshot
import com.nsc.odometer.inertial.InertialSpeedSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.random.Random

/**
 * 测速核心状态。
 *
 * - [speedKmh] 当前速度（瞬时）
 * - [maxSpeedKmh] 本次运行最高速度
 * - [avgSpeedKmh] 平均速度 = 总里程 / 总用时（含停车时间）
 * - [distanceMeters] 累计里程
 */
/** 单个 GNSS 星座的卫星统计。 */
data class SatelliteGroup(
    /** 星座名称，如 GPS / 北斗 / GLONASS / GALILEO / QZSS / SBAS。 */
    val name: String,
    /** 参与定位（usedInFix）的卫星数。 */
    val used: Int,
    /** 跟踪到的卫星数。 */
    val visible: Int,
)

data class SpeedState(
    val running: Boolean = false,
    val demo: Boolean = false,
    val mode: SpeedMode = SpeedMode.AUTO,
    val speedKmh: Double = 0.0,
    val maxSpeedKmh: Double = 0.0,
    val avgSpeedKmh: Double = 0.0,
    val distanceMeters: Double = 0.0,
    val elapsedMillis: Long = 0L,
    val accuracyMeters: Float = -1f,
    /** 当前参与定位（usedInFix）的卫星数。 */
    val satellitesUsed: Int = 0,
    /** 当前 GNSS 引擎跟踪到的卫星总数。 */
    val satellitesVisible: Int = 0,
    /** 按星座分组的卫星统计（GPS / 北斗 / GLONASS / ...）。 */
    val satelliteGroups: List<SatelliteGroup> = emptyList(),
    val providerLabel: String = "—",
    /** 当前速度来自 GPS 还是惯性推算。 */
    val speedSource: SpeedSource = SpeedSource.NONE,
    /** 惯性推算是否已启用（通用模式下 IMU 数据源已启动）。 */
    val inertialEnabled: Boolean = false,
    /** 惯性推算置信度（0..1），仅 speedSource == INERTIAL 时有意义。 */
    val inertialConfidence: Float = 0f,
    val message: String? = null,
) {
    val distanceKm: Double get() = distanceMeters / 1000.0
}

/**
 * 全局测速引擎（单例）。
 *
 * 设计要点：
 * 1. 直接使用系统 [LocationManager]，不依赖 Google Play Services，国内机型也能用。
 * 2. 有精确权限时同时监听 GPS + 网络定位：GPS 准、网络定位在室内兜底。
 * 3. 里程用相邻两点的大圆距离累加，并做三层过滤（精度、最小位移、物理可信速度）抵抗漂移。
 * 4. 使用 [StateFlow] 暴露状态，Activity 与前台 Service 共享同一份数据。
 */
object SpeedMonitor {

    private const val TAG = "SpeedMonitor"

    /** 定位回调最小间隔（毫秒）。1s 足够平滑，又不会太耗电。 */
    private const val FIX_INTERVAL_MS = 1000L

    /** UI 计时刷新间隔。 */
    private const val TICK_MS = 500L

    /** 小于该位移不计入里程，过滤静止时的坐标抖动。 */
    private const val MIN_STEP_METERS = 2.0

    /** 可信速度上限（m/s）：超过视为定位跳变，不参与里程统计。300 m/s ≈ 1080 km/h，覆盖高铁/飞机场景。 */
    private const val MAX_TRUSTED_MPS = 300.0

    /** 两次定位的最小时间间隔（秒）。间隔过短会让 距离/时间 被噪声放大。 */
    private const val MIN_DT_SEC = 0.2

    /** 精度差于此值的定位点不参与里程计算。 */
    private const val MAX_ACCURACY_METERS = 60f

    /** 低于该速度视为静止（m/s），≈ 2.9 km/h。 */
    private const val STOP_SPEED_MPS = 0.8

    /** 超过该时间（毫秒）没有新的定位回调，认为 GPS 断流，尝试用惯性推算补上。 */
    private const val GPS_STALE_MS = 3_000L

    private val _state = MutableStateFlow(SpeedState())
    val state: StateFlow<SpeedState> = _state.asStateFlow()

    private val handler = Handler(Looper.getMainLooper())

    private var locationManager: LocationManager? = null
    private var listener: LocationListener? = null
    private var gnssCallback: GnssStatus.Callback? = null

    // ---- 计程内部状态 ----
    /** 按 provider 分别记录上一帧，避免 GPS 与网络定位互相污染距离推算。 */
    private val lastFixByProvider = HashMap<String, Location>()
    private val lastFixTimeByProvider = HashMap<String, Long>()
    private var segmentStartElapsed: Long = 0L
    private var baseElapsed: Long = 0L
    private var distanceMeters: Double = 0.0
    private var maxSpeedKmh: Double = 0.0

    // ---- 惯性推算（无 GPS 时的兜底） ----
    private var inertialSource: InertialSpeedSource? = null
    /** 最近一次任意 provider 的有效定位时间（elapsedRealtime，毫秒）。 */
    private var lastFixAtElapsed: Long = 0L
    /** 最近一次惯性快照处理的时间（elapsedRealtime，毫秒），用于里程积分。 */
    private var lastInertialAtElapsed: Long = 0L
    /** 当前是否正由惯性推算接管速度（GPS 断流中）。 */
    private var inertialActive: Boolean = false

    // ---- 演示模式 ----
    private var demoMode: Boolean = false
    private var demoSpeedKmh: Double = 0.0

    private val ticker = object : Runnable {
        override fun run() {
            if (!_state.value.running) return
            if (demoMode) advanceDemo()
            checkGpsStale()
            _state.update { it.copy(elapsedMillis = elapsedMillis()) }
            handler.postDelayed(this, TICK_MS)
        }
    }

    private fun elapsedMillis(): Long {
        val running = _state.value.running
        return baseElapsed + if (running) SystemClock.elapsedRealtime() - segmentStartElapsed else 0L
    }

    // ------------------------------------------------------------------ 对外 API

    /** 开始（或继续）测速。返回 false 时 [SpeedState.message] 里是失败原因。 */
    fun start(context: Context): Boolean {
        if (_state.value.running) return true
        val app = context.applicationContext
        loadMode(app)

        if (!LocationHelper.hasAnyPermission(app)) {
            _state.update { it.copy(message = "缺少定位权限，无法测速") }
            return false
        }

        val lm = app.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm == null) {
            _state.update { it.copy(message = "本机不支持定位服务") }
            return false
        }

        val providers = availableProviders(lm, LocationHelper.hasFinePermission(app))
        if (providers.isEmpty()) {
            _state.update { it.copy(message = "系统定位未开启，请打开 GPS 后重试") }
            return false
        }

        locationManager = lm
        demoMode = false
        segmentStartElapsed = SystemClock.elapsedRealtime()
        lastFixByProvider.clear()
        lastFixTimeByProvider.clear()
        lastFixAtElapsed = 0L
        lastInertialAtElapsed = 0L

        val l = object : LocationListener {
            override fun onLocationChanged(location: Location) = onFix(location)

            override fun onProviderDisabled(provider: String) {
                Log.w(TAG, "provider disabled: $provider")
            }

            override fun onProviderEnabled(provider: String) {
                Log.i(TAG, "provider enabled: $provider")
            }
        }

        val registered = runCatching {
            @SuppressLint("MissingPermission")
            providers.forEach { p ->
                lm.requestLocationUpdates(p, FIX_INTERVAL_MS, 0f, l, Looper.getMainLooper())
            }
        }
        if (registered.isFailure) {
            Log.e(TAG, "requestLocationUpdates failed", registered.exceptionOrNull())
            _state.update { it.copy(message = "启动定位失败：${registered.exceptionOrNull()?.message}") }
            return false
        }

        listener = l
        registerGnssCallback(app, lm)
        // 惯性推算仅在「通用速度」模式下启用
        if (_state.value.mode == SpeedMode.AUTO) startInertial(app)
        _state.update {
            it.copy(
                running = true,
                demo = false,
                providerLabel = if (providers.contains(LocationManager.GPS_PROVIDER)) "GPS" else "网络定位",
                speedSource = SpeedSource.NONE,
                inertialConfidence = 0f,
                message = null,
            )
        }
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        return true
    }

    /** 从本地配置恢复上次选择的速度模式。 */
    fun loadMode(context: Context) {
        val saved = SpeedModePrefs.load(context)
        if (_state.value.mode != saved) {
            _state.update { it.copy(mode = saved) }
        }
    }

    /** 切换速度模式并持久化；惯性推算仅在通用速度模式下启用，切换时同步启停。 */
    fun setSpeedMode(context: Context, mode: SpeedMode) {
        val app = context.applicationContext
        val prev = _state.value.mode
        SpeedModePrefs.save(app, mode)
        _state.update { it.copy(mode = mode) }
        if (mode == prev) return
        if (mode == SpeedMode.AUTO) {
            if (_state.value.running && !demoMode) startInertial(app)
        } else {
            stopInertial()
            _state.update {
                it.copy(
                    speedSource = if (it.speedSource == SpeedSource.INERTIAL) SpeedSource.STALE else it.speedSource,
                    inertialConfidence = 0f,
                )
            }
        }
    }

    /** 暂停：停止定位回调，保留已统计的数据。 */
    fun pause() {
        stopInternal()
        _state.update {
            it.copy(
                speedKmh = 0.0,
                avgSpeedKmh = averageSpeedKmh(),
                speedSource = SpeedSource.NONE,
                inertialConfidence = 0f,
            )
        }
    }

    /** 清零：停止并重置所有统计数据。 */
    fun reset() {
        stopInternal()
        demoMode = false
        baseElapsed = 0L
        segmentStartElapsed = 0L
        lastFixByProvider.clear()
        lastFixTimeByProvider.clear()
        distanceMeters = 0.0
        maxSpeedKmh = 0.0
        _state.update {
            SpeedState(running = false, demo = false, providerLabel = "—", mode = it.mode)
        }
    }

    /** 演示模式：用随机数据驱动界面，方便没真机/在室内时检查 UI。 */
    fun startDemo() {
        reset()
        demoMode = true
        demoSpeedKmh = 0.0
        segmentStartElapsed = SystemClock.elapsedRealtime()
        _state.update {
            it.copy(running = true, demo = true, providerLabel = "演示数据", message = null)
        }
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    // ------------------------------------------------------------------ 内部实现

    private fun stopInternal() {
        handler.removeCallbacks(ticker)
        listener?.let { l -> runCatching { locationManager?.removeUpdates(l) } }
        listener = null
        gnssCallback?.let { cb -> runCatching { locationManager?.unregisterGnssStatusCallback(cb) } }
        gnssCallback = null
        locationManager = null
        stopInertial()
        lastFixAtElapsed = 0L
        lastInertialAtElapsed = 0L
        if (_state.value.running) {
            baseElapsed = elapsedMillis()
            _state.update { it.copy(running = false, demo = false) }
        }
    }

    /** 注册 GNSS 卫星状态回调，统计参与定位（usedInFix）的卫星数。 */
    @SuppressLint("MissingPermission") // 已通过 LocationHelper.hasFinePermission 检查
    private fun registerGnssCallback(context: Context, lm: LocationManager) {
        if (gnssCallback != null) return
        if (!LocationHelper.hasFinePermission(context)) return

        val cb = object : GnssStatus.Callback() {
            override fun onSatelliteStatusChanged(status: GnssStatus) {
                val visibleBy = HashMap<Int, Int>()
                val usedBy = HashMap<Int, Int>()
                for (i in 0 until status.satelliteCount) {
                    val type = status.getConstellationType(i)
                    visibleBy[type] = (visibleBy[type] ?: 0) + 1
                    if (status.usedInFix(i)) {
                        usedBy[type] = (usedBy[type] ?: 0) + 1
                    }
                }
                val groups = visibleBy.entries
                    .sortedBy { constellationOrder(it.key) }
                    .map { (type, visible) ->
                        SatelliteGroup(
                            name = constellationName(type),
                            used = usedBy[type] ?: 0,
                            visible = visible,
                        )
                    }
                val used = usedBy.values.sum()
                val visible = visibleBy.values.sum()
                val cur = _state.value
                if (cur.satellitesUsed != used ||
                    cur.satellitesVisible != visible ||
                    cur.satelliteGroups != groups
                ) {
                    _state.update {
                        it.copy(
                            satellitesUsed = used,
                            satellitesVisible = visible,
                            satelliteGroups = groups,
                        )
                    }
                }
            }
        }

        val registered = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                lm.registerGnssStatusCallback(ContextCompat.getMainExecutor(context), cb)
            } else {
                @Suppress("DEPRECATION")
                lm.registerGnssStatusCallback(cb)
            }
        }
        if (registered.isSuccess) {
            gnssCallback = cb
        } else {
            Log.w(TAG, "registerGnssStatusCallback failed", registered.exceptionOrNull())
        }
    }

    private fun constellationOrder(type: Int): Int = when (type) {
        GnssStatus.CONSTELLATION_GPS -> 0
        GnssStatus.CONSTELLATION_BEIDOU -> 1
        GnssStatus.CONSTELLATION_GLONASS -> 2
        GnssStatus.CONSTELLATION_GALILEO -> 3
        GnssStatus.CONSTELLATION_QZSS -> 4
        GnssStatus.CONSTELLATION_SBAS -> 5
        else -> 9
    }

    private fun constellationName(type: Int): String = when (type) {
        GnssStatus.CONSTELLATION_GPS -> "GPS"
        GnssStatus.CONSTELLATION_BEIDOU -> "北斗"
        GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"
        GnssStatus.CONSTELLATION_GALILEO -> "GALILEO"
        GnssStatus.CONSTELLATION_QZSS -> "QZSS"
        GnssStatus.CONSTELLATION_SBAS -> "SBAS"
        else -> "其他"
    }

    private fun availableProviders(lm: LocationManager, hasFine: Boolean): List<String> {
        val result = ArrayList<String>(2)
        if (hasFine && runCatching {
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
            }.getOrDefault(false)
        ) {
            result += LocationManager.GPS_PROVIDER
        }
        if (runCatching {
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }.getOrDefault(false)
        ) {
            result += LocationManager.NETWORK_PROVIDER
        }
        return result
    }

    private fun onFix(location: Location) {
        val now = SystemClock.elapsedRealtime()
        val elapsed = elapsedMillis()
        val providerKey = location.provider ?: "unknown"
        val mode = _state.value.mode

        val accuracyOk = !location.hasAccuracy() || location.accuracy <= MAX_ACCURACY_METERS

        // 精度太差且当前正好由惯性推算接管时，直接忽略，避免把惯性速度覆盖成 0
        if (!accuracyOk && inertialActive) return

        if (accuracyOk) lastFixAtElapsed = now
        val prev = lastFixByProvider[providerKey]
        val prevAt = lastFixTimeByProvider[providerKey] ?: 0L

        var movedMeters = 0.0
        var coordinateSpeed: Double? = null

        if (prev != null && prevAt > 0L) {
            val dtSec = (now - prevAt) / 1000.0
            if (dtSec >= MIN_DT_SEC) {
                val d = GeoMath.distanceMeters(prev, location)
                val raw = d / dtSec
                // 异常跳变（> MAX_TRUSTED_MPS）不当速度用
                if (raw <= MAX_TRUSTED_MPS) {
                    coordinateSpeed = raw
                }
                if (d >= MIN_STEP_METERS) {
                    movedMeters = d
                }
            }
        }

        val providerSpeed = if (location.hasSpeed() && location.speed >= 0f) {
            location.speed.toDouble()
        } else {
            null
        }

        // 按所选模式选速度（单位 m/s）
        var mps = when (mode) {
            // 系统速度模式：getSpeed 返回什么就是什么，不做任何加工
            SpeedMode.SYSTEM -> providerSpeed ?: 0.0

            // 坐标差分模式：只用坐标距离（Location.distanceTo）算出的速度，不看系统 speed
            SpeedMode.COORDINATE -> coordinateSpeed ?: 0.0

            // 通用模式：系统 speed 优先，为 0 / 缺失时退回坐标差分
            SpeedMode.AUTO -> when {
                providerSpeed != null && providerSpeed > STOP_SPEED_MPS -> providerSpeed
                accuracyOk && coordinateSpeed != null -> coordinateSpeed
                providerSpeed != null -> providerSpeed
                else -> 0.0
            }
        }

        // 通用 / 坐标差分模式下把低于静止阈值的噪声归零；系统速度模式原样显示
        if (mode != SpeedMode.SYSTEM && mps < STOP_SPEED_MPS) mps = 0.0
        val kmh = mps * 3.6

        if (BuildConfig.DEBUG) {
            Log.d(
                TAG,
                "fix mode=$mode p=$providerKey hasSpeed=${location.hasSpeed()} " +
                    "sysSpeed=${location.speed} coordSpeed=$coordinateSpeed acc=${location.accuracy} -> kmh=$kmh"
            )
        }

        // 里程统计与速度模式无关：坐标确实在移动且精度可信时才累计
        val movingByCoordinate = coordinateSpeed != null && coordinateSpeed > STOP_SPEED_MPS
        if (accuracyOk && movedMeters > 0.0 && movingByCoordinate) {
            distanceMeters += movedMeters
        }
        if (kmh > maxSpeedKmh) maxSpeedKmh = kmh

        lastFixByProvider[providerKey] = location
        lastFixTimeByProvider[providerKey] = now

        // 用 GPS 有效定位给惯性估计器做锚点
        anchorInertial(location, prev, providerSpeed, coordinateSpeed, accuracyOk, providerKey)
        inertialActive = false

        _state.update {
            it.copy(
                speedKmh = kmh,
                maxSpeedKmh = maxSpeedKmh,
                avgSpeedKmh = averageSpeedKmh(elapsed),
                distanceMeters = distanceMeters,
                elapsedMillis = elapsed,
                accuracyMeters = if (location.hasAccuracy()) location.accuracy else -1f,
                providerLabel = when (location.provider) {
                    LocationManager.GPS_PROVIDER -> "GPS"
                    LocationManager.NETWORK_PROVIDER -> "网络定位"
                    else -> it.providerLabel
                },
                speedSource = SpeedSource.GPS,
                inertialConfidence = 0f,
            )
        }
    }

    // ------------------------------------------------------------------ 惯性推算

    private fun startInertial(context: Context) {
        stopInertial()
        val src = InertialSpeedSource(context)
        if (!src.available) {
            Log.i(TAG, "inertial sensors unavailable, skip IMU fallback")
            return
        }
        if (src.start(handler) { snapshot -> onInertialSnapshot(snapshot) }) {
            inertialSource = src
            _state.update { it.copy(inertialEnabled = true) }
        } else {
            Log.w(TAG, "startInertial failed")
        }
    }

    private fun stopInertial() {
        inertialSource?.stop()
        inertialSource = null
        inertialActive = false
        if (_state.value.inertialEnabled) {
            _state.update { it.copy(inertialEnabled = false) }
        }
    }

    /** 把 GPS 速度 / 航向作为惯性估计器的锚点（仅通用模式、GPS provider、精度可信时）。 */
    private fun anchorInertial(
        location: Location,
        prev: Location?,
        providerSpeed: Double?,
        coordinateSpeed: Double?,
        accuracyOk: Boolean,
        providerKey: String,
    ) {
        val src = inertialSource ?: return
        if (!accuracyOk || providerKey != LocationManager.GPS_PROVIDER) return
        // 取最可信的一路速度；两者都没有时不要瞎锚一个 0
        val anchorSpeed = providerSpeed ?: coordinateSpeed ?: return
        val tNs = SystemClock.elapsedRealtimeNanos()
        if (anchorSpeed < STOP_SPEED_MPS) {
            src.anchor(0.0, 0.0, tNs)
            return
        }
        val bearingRad = when {
            location.hasBearing() -> Math.toRadians(location.bearing.toDouble())
            prev != null && GeoMath.distanceMeters(prev, location) >= MIN_STEP_METERS ->
                GeoMath.bearingRadians(prev, location)
            else -> null
        }
        if (bearingRad != null) src.anchor(anchorSpeed, bearingRad, tNs)
    }

    /** 惯性快照回调（主线程，约 10 Hz）。仅在通用模式 + GPS 断流时用惯性速度接管。 */
    private fun onInertialSnapshot(snapshot: InertialSnapshot) {
        if (!_state.value.running || demoMode || _state.value.mode != SpeedMode.AUTO) return
        val now = SystemClock.elapsedRealtime()
        val gpsFresh = lastFixAtElapsed > 0L && now - lastFixAtElapsed <= GPS_STALE_MS
        if (gpsFresh) {
            lastInertialAtElapsed = now
            return
        }
        if (!snapshot.valid) {
            // 惯性也失效（置信度耗尽 / 还没建立锚点）：把来源标成过期，避免继续冒称「惯性推算」
            lastInertialAtElapsed = now
            if (inertialActive) {
                inertialActive = false
                _state.update {
                    it.copy(
                        speedSource = SpeedSource.STALE,
                        inertialConfidence = snapshot.confidence,
                    )
                }
            }
            return
        }
        val dtSec = if (lastInertialAtElapsed == 0L) 0.0 else
            ((now - lastInertialAtElapsed) / 1000.0).coerceIn(0.0, 0.5)
        lastInertialAtElapsed = now
        if (dtSec > 0.0) distanceMeters += snapshot.speedMps * dtSec

        val kmh = snapshot.speedMps * 3.6
        if (kmh > maxSpeedKmh) maxSpeedKmh = kmh
        inertialActive = true
        _state.update {
            it.copy(
                speedKmh = kmh,
                maxSpeedKmh = maxSpeedKmh,
                avgSpeedKmh = averageSpeedKmh(),
                distanceMeters = distanceMeters,
                speedSource = SpeedSource.INERTIAL,
                inertialConfidence = snapshot.confidence,
            )
        }
    }

    /** GPS 长时间没新定位（且惯性也没接管）时，把来源标成过期。 */
    private fun checkGpsStale() {
        val s = _state.value
        if (s.demo || s.speedSource != SpeedSource.GPS) return
        if (lastFixAtElapsed == 0L) return
        if (SystemClock.elapsedRealtime() - lastFixAtElapsed > GPS_STALE_MS) {
            _state.update { it.copy(speedSource = SpeedSource.STALE) }
        }
    }

    private fun averageSpeedKmh(elapsed: Long = elapsedMillis()): Double {
        if (elapsed < 3000L || distanceMeters <= 0.0) return 0.0
        return distanceMeters / (elapsed / 1000.0) * 3.6
    }

    private fun advanceDemo() {
        demoSpeedKmh = (demoSpeedKmh + Random.nextDouble(-4.0, 4.0)).coerceIn(0.0, 130.0)
        val mps = demoSpeedKmh / 3.6
        distanceMeters += mps * (TICK_MS / 1000.0)
        if (demoSpeedKmh > maxSpeedKmh) maxSpeedKmh = demoSpeedKmh
        _state.update {
            it.copy(
                speedKmh = demoSpeedKmh,
                maxSpeedKmh = maxSpeedKmh,
                avgSpeedKmh = averageSpeedKmh(),
                distanceMeters = distanceMeters,
                accuracyMeters = 4f,
            )
        }
    }
}
