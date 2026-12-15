# 地铁 / 高铁测速：惯性推算设计说明

> 目标场景：**地下地铁**（几乎全程无 GPS）与**高铁**（靠窗偶有弱 GPS、长隧道丢星）。
> 本文记录已落地的方案（L1 原型）与后续演进路线。

---

## 1. 场景与结论

| | 地铁 | 高铁 |
| --- | --- | --- |
| GPS | 地下全程无效，仅高架段可能有 | 靠窗偶有，但弱且断续 |
| 速度范围 | 30–80 km/h | 250–350 km/h |
| 运动特征 | 站间频繁启停（1–2 分钟一站） | 长区间匀速巡航，起步 2–4 分钟 |
| 自然锚点 | **停站时 v = 0**，每 1–3 km 一次 | 只有大站停靠 |
| 纯 IMU 可行性 | ✅ 锚点密集，误差不累积 | ❌ 长区间积分必漂 |
| 现实策略 | 站间积分 + 停站锚点 | GPS 为主 + 隧道内保持/一阶修正 |

**已做的决策（在需求方未确认的情况下的默认选择）**

1. 优先地铁（IMU 独立可用、价值最高），架构同时兼容高铁（GPS 优先、断流时惯性兜底）。
2. 假设手机**固定放置**（桌板 / 座位 / 支架）；角速度偏大时自动降低可信度。
3. 暂不引入外部数据（站间距离表 / 时刻表），保持「纯传感器」。
4. 展示沿用现有指标（瞬时速度 / 平均 / 最高 / 里程），并新增**速度来源**标识。
5. **惯性推算仅在「通用速度」模式（`SpeedMode.AUTO`）下启用**；
   系统速度 / 坐标差分模式不启动 IMU。切换模式时自动启停（`SpeedMonitor.setSpeedMode`）。

---

## 2. 架构

```
SensorManager
 ├─ TYPE_ACCELEROMETER         （设备系加速度，含重力）
 ├─ TYPE_GAME_ROTATION_VECTOR  （姿态，不含磁力计 → 避开牵引电机磁场干扰）
 └─ TYPE_GYROSCOPE             （角速度模长，用于识别「手机被拿起」）
            │
            ▼
InertialSpeedSource        （Android 传感器接线，换到世界系 ENU 并剔除重力）
            │  Sample(tNs, ax, ay, az, angularRate)  50 Hz
            ▼
InertialEstimator          （纯 Kotlin，可单测）
            │  Output(speedMps, confidence, stationary, valid)  10 Hz 对外
            ▼
SpeedMonitor               （与 GPS 融合、里程积分、StateFlow）
            │
            ▼
UI / 前台服务
```

### 坐标系

使用 Android 姿态矩阵（`getRotationMatrixFromVector`）的标准世界系：

$$x=\text{东},\quad y=\text{北},\quad z=\text{天}$$

设备系加速度 $a_d$ 转到世界系：$a_w = R\,a_d$，再减掉重力：

$$a_{\text{lin}} = \left(a_{w,x},\; a_{w,y},\; a_{w,z} - g\right),\qquad g = 9.80665\ \text{m/s}^2$$

### 为什么用 GAME_ROTATION_VECTOR

地铁 / 高铁车厢内牵引电机、扬声器、金属车体磁场干扰严重，磁力计不可信。
`TYPE_GAME_ROTATION_VECTOR` 只用陀螺仪 + 加速度计，航向是任意基准，但**水平面与重力方向正确**；
本算法只使用水平速度模长 $|\vec v|$，对水平面内的旋转（航向误差）不敏感。

---

## 3. 算法（InertialEstimator，L1 原型）

状态：水平速度矢量 $(v_x, v_y)$、加速度零偏 $(b_x, b_y)$、停站标志、最后锚点时间。

每帧采样（约 20 ms）：

1. **零偏补偿**：$a \leftarrow a - b$；单帧幅值限幅到 3 m/s²（滤掉撞击 / 开关门脉冲）。
2. **静止判定**：
   $$|a| < 0.12\ \text{m/s}^2 \;\land\; |\omega| < 0.15\ \text{rad/s}$$
   且持续 ≥ 1 s。
3. **停站锚点（ZUPT）**：若静止持续、且当前估算速度 < 2.5 m/s（≈9 km/h），
   判定「停站」：$v \leftarrow 0$，同时用当前读数更新零偏（此时真实加速度为 0，读数即零偏）。
4. **积分**：否则 $v \mathrel{+}= a\,\Delta t$，速度上限 170 m/s（≈612 km/h）。
5. **置信度**：距上次锚点每过 180 s 线性衰减到 0：
   $$\text{conf}(t) = \operatorname{clamp}\!\left(1 - \frac{t - t_{\text{anchor}}}{180\,\text{s}},\, 0,\, 1\right)$$

### 为什么停站检测不会在巡航时误触发

匀速巡航时加速度确实接近 0（和静止一样），但此时估算速度（10+ m/s）远大于
停止阈值 2.5 m/s，因此不会建立锚点。只有「持续减速 → 静止」才满足条件。

### 已知边界

- **启动时就在车里巡航**：既没有停站锚点、也没有 GPS 锚点，估计器输出无效，
  要等到下一次停站 + 起步后才能开始给出速度。
- **隧道内转弯**：二维矢量积分自动包含向心加速度，不需额外处理。
- **坡道**：只取水平分量，坡道对速度影响很小（3% 坡度时 cos ≈ 0.9995）。
- **手机未固定**（口袋 / 手持）：角速度大 → 不满足静止条件，但积分也会被乱动污染；
  移动中角速度大时应视为低可信（当前未强制降权，留作后续增强）。
- **长时间隧道**：超过 3 分钟无锚点置信度归零 → 标记为「无信号」，不再冒称惯性推算。

---

## 4. 与 GPS 的融合（SpeedMonitor）

> 惯性推算只在**通用速度（AUTO）**模式下启用：`start()` 中按当前模式决定是否启动 IMU，
> `setSpeedMode()` 切换模式时同步启停；其他模式下 GPS 断流不会切换到惯性速度。

```
GPS 有效定位（accuracy ≤ 60 m，GPS provider）
  ├─ 正常更新速度 / 里程（speedSource = GPS）
  ├─ 把 GPS 速度 + 航向作为惯性估计器锚点 anchor(v, bearing, t)
  └─ 重置置信度显示

GPS 超过 3 s 无有效定位（GPS_STALE_MS）
  ├─ 若惯性快照 valid → 用惯性速度接管：
  │    · speedKmh = v_inertial
  │    • 里程 += v_inertial × dt
  │    • speedSource = INERTIAL，带置信度
  └─ 若惯性也无效 → speedSource = STALE（界面显示「无信号」）

GPS 恢复
  └─ 立即重新锚定，speedSource 回到 GPS
```

补充说明：

- **精度差且惯性接管时的保护**：`accuracy > 60 m` 的定位在惯性接管期间会被忽略，
  防止网络定位 / 漂移点把惯性速度覆盖成 0。
- **多普勒速度**：`Location.getSpeed()` 本身就是多普勒测速，`AUTO` 模式本来就优先使用；
  后续可在弱信号（accuracy 差但 `hasSpeed()` 有效）时也用于锚点，目前未放开。
- **网络定位**：可作为位置兜底，但没有速度，不参与锚点。

---

## 5. 界面

- 顶部主状态（单一胶囊）：`未开始` / `GPS` / `网络定位` / `惯性推算 xx%`（琥珀色，惯性接管时）/ `无信号`（红色）/ `搜星中…`。
- 只在惯性实际接管时显示 `惯性推算 xx%`，不显示「惯性已启用」之类的常驻标识。
- 状态栏用可换行的 `FlowRow`，标签多了不会溢出。
- 表盘上限从 300 → 400 km/h，覆盖高铁 350 km/h。
- 通知栏仍显示速度 / 里程（未单独标注来源）。

---

## 6. 测试与验证

### 单元测试

`app/src/test/java/com/nsc/odometer/inertial/InertialEstimatorTest.kt`（JUnit 4，合成数据 50 Hz）：

- 静止学习零偏 → 加速 1 m/s² 10 s → 速度 ≈ 10 m/s
- 巡航 60 s 不误触发停站锚点
- 制动后停稳重新锚定 → 速度归零
- 静止时残余零偏不产生速度漂移
- GPS 锚点（速度 + 航向）设置速度矢量，再积分 0.5 m/s² 10 s → +5 m/s
- 置信度随时间线性衰减
- 速度上限钳制 / 单帧冲击限幅 / 静止保持时间 / 高角速度阻止停站判定

```powershell
$env:JAVA_HOME="C:\software\java\openjdk-17"
$env:ANDROID_HOME="D:\project\vscodeProject\odometer\.tools\sdk"
.\.tools\gradle-8.13\bin\gradle.bat testDebugUnitTest
```

### 真机验证（待做）

1. 地铁：手机平放在座位上，记录全程速度曲线，与站间运行时间对比。
2. 高铁：靠窗与过道对比 GPS 可用性；进隧道后观察「惯性推算」是否接管、出隧道是否重锚。
3. 关键检查：停站时速度必须归零；起步后曲线是否平滑；置信度是否按预期衰减。

---

## 7. 后续路线图

| 优先级 | 项目 | 说明 |
| --- | --- | --- |
| P1 | 站间距离表（离线） | 记录相邻停站时间 → 平均速度 = 距离 / 时间；用它校准积分零偏 |
| P1 | 手机未固定检测 | 高角速度 / 姿态突变时降低置信度或暂停惯性 |
| P2 | 多普勒锚点 | 弱 GPS（accuracy 差但 `hasSpeed()` 有效）时仍可用于锚点 |
| P2 | 高铁匀速先验 | 隧道内检测到「稳定巡航」时直接用最后速度，不做积分 |
| P3 | 完整 EKF（L3） | 状态 [v, bias] + 观测模型，GPS 噪声自适应 |
| P3 | 室内 PDR | 计步 + 步长 + 航向（步行场景，和车速场景不同） |

---

## 8. 相关文件

```
app/src/main/java/com/nsc/odometer/
├── inertial/
│   ├── InertialEstimator.kt        # 纯算法（速度积分 + 停站 ZUPT + 零偏估计）
│   └── InertialSpeedSource.kt      # SensorManager 接线 + 世界系变换 + 重力剔除
├── location/
│   ├── SpeedSource.kt              # 速度来源枚举（GPS / INERTIAL / STALE）
│   ├── GeoMath.kt                  # 距离 + 方位角
│   └── SpeedMonitor.kt             # 测速引擎（GPS + 惯性强融合）
app/src/test/java/com/nsc/odometer/inertial/
└── InertialEstimatorTest.kt        # 单元测试
```
