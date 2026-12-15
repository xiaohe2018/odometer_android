# 测速表（Odometer）

一个用 **Kotlin + Jetpack Compose** 写的安卓测速应用：实时显示当前速度，并统计里程、
最高速度、平均速度与用时。测速在切后台 / 息屏后依然继续（前台服务 + 通知栏常驻）。

当前版本：**1.3（versionCode 4）**。`assembleDebug` / `assembleRelease` / `testDebugUnitTest` / `lintDebug` 均可通过，
产物在 `app/build/outputs/apk/debug/` 与 `app/build/outputs/apk/release/`。

### 1.3 更新内容

- 状态栏信息精简：不再显示常驻的 `惯性` 标签 / `+ 惯性`，只在惯性接管时显示 `惯性推算 xx%`
- 移除 `SpeedState.inertialEnabled` 状态字段

### 1.2 更新内容

- 新增**惯性推算**：通用速度模式下 GPS 断流时，用 IMU（加速度计 + 陀螺仪，停站 ZUPT 锚点）继续估算速度与里程
- 状态栏新增 `惯性` 标签，以及 `惯性推算 xx%` / `无信号` 状态显示
- 表盘上限 300 → 400 km/h，覆盖高铁场景
- 新增 `InertialEstimator` 单元测试（`gradle testDebugUnitTest`）
- 设计文档：`docs/subway-hsr-inertial-speed.md`

---

## 一、开始之前需要准备什么

### 1. 开发环境

| 需要                     | 版本建议                                                      | 说明                                                        |
| ------------------------ | ------------------------------------------------------------- | ----------------------------------------------------------- |
| **JDK**            | **17**                                                  | AGP 8.7 要求 17；**不要用 JDK 21/25**，AGP 会报不兼容 |
| **Android Studio** | Ladybug / 2024.2 及以上                                       | 自带 JDK 17（JBR）与模拟器，装它最省事                      |
| **Android SDK**    | `compileSdk 35`、`build-tools;35.0.0`、`platform-tools` | Android Studio 首次打开会提示下载                           |
| **一台安卓真机**   | Android 8.0 (API 26) 及以上                                   | 真实速度必须真机路测，模拟器只能看 UI                       |

装 Android Studio 后无需单独装 JDK / SDK。

> 本机（当前开发环境）没有装 Android Studio，工程是用命令行工具链构建的，
> 工具链放在 `.tools/`（已 gitignore）：`.tools/sdk`（SDK）、`.tools/gradle-8.13`（Gradle）、
> JDK 用的是 `C:\software\java\openjdk-17`。`local.properties` 里的 `sdk.dir` 指向这个本地 SDK，
> 换成自己的 Android Studio SDK 路径即可。

### 2. 手机侧准备

- 开发者选项 → **USB 调试** 打开
- **定位总开关打开**，模式选"高精度"（GPS + WLAN + 蓝牙）
- 首次运行点"授予定位权限"，选 **"使用应用时允许"** 并勾选**精确位置**
  - 只有"大致位置"时速度会非常不准（无法用 GPS provider）
- Android 13+ 还会问通知权限，用于显示测速通知栏（不给也能测，只是没通知）

### 3. 必须理解的权限/能力

| 权限                                                     | 用途                                            |
| -------------------------------------------------------- | ----------------------------------------------- |
| `ACCESS_FINE_LOCATION`                                 | GPS 速度（核心）                                |
| `ACCESS_COARSE_LOCATION`                               | 没有精确定位时兜底                              |
| `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_LOCATION` | 息屏后继续测速（Android 14+ 强制要求声明 type） |
| `POST_NOTIFICATIONS`                                   | 前台服务的常驻通知（Android 13+）               |
| `WAKE_LOCK`                                            | 预留，保障长时间记录                            |

---

## 二、如何构建 / 运行

### 方式 A：Android Studio（推荐）

1. `File → Open` 选本目录
2. 首次同步会下载 Gradle 与依赖（`gradle-wrapper.properties` 已把发行版指向腾讯云镜像，
   官方 `services.gradle.org` 在国内经常超时）
3. 手机连 USB → 选设备 → `Run ▶`

### 方式 B：命令行

```powershell
$env:JAVA_HOME="C:\software\java\openjdk-17"
$env:ANDROID_HOME="D:\project\vscodeProject\odometer\.tools\sdk"
cd D:\project\vscodeProject\odometer
.\.tools\gradle-8.13\bin\gradle.bat assembleDebug     # 或 .\gradlew.bat assembleDebug
```

装到手机：

```powershell
& "$env:ANDROID_HOME\platform-tools\adb.exe" install -r app\build\outputs\apk\debug\app-debug.apk
```

---

## 三、测试速度的三种办法

### 1. 模拟器路线回放（不用出门）

模拟器右上角 `...` → **Location** → 输入经纬度后 **Set Location**，
或 `...` → **Routes** 导入 GPX 轨迹回放，速度会随路线变化。

### 2. 模拟器命令行注入

```powershell
adb emu geo fix 116.397 39.909      # 单点
```

> 只对模拟器有效，真机不行。

### 3. 真机路测

坐车/骑车时打开，观察速度是否与仪表接近。GPS 首次定位（TTFF）慢，
可在应用里先等 `精度 ±xx m` 数值变小再开始记录。

### 4. 演示模式（无需定位）

Debug 包左下角有 **"演示数据"** 按钮，用随机速度驱动界面，方便在室内检查 UI / 布局。
Release 包不会显示这个入口（`BuildConfig.DEBUG` 控制）。

---

## 四、代码结构

```
app/src/main/java/com/nsc/odometer/
├── MainActivity.kt                  # 只负责 setContent
├── inertial/
│   ├── InertialEstimator.kt         # ★ 纯算法：速度积分 + 停站 ZUPT + 零偏估计
│   └── InertialSpeedSource.kt       # SensorManager 接线 + 世界系变换 + 重力剔除
├── location/
│   ├── GeoMath.kt                   # 两点距离（Location.distanceTo）/ 方位角
│   ├── LocationHelper.kt            # 权限 / 定位开关检查
│   ├── SpeedMode.kt                 # 三种速度模式枚举 + 持久化
│   ├── SpeedSource.kt               # 速度来源枚举（GPS / INERTIAL / STALE）
│   └── SpeedMonitor.kt              # ★ 核心：LocationManager 监听 + GPS/惯性融合 + 里程/最高/平均
├── service/SpeedService.kt          # 前台服务，通知栏实时显示速度与里程
└── ui/
    ├── SpeedScreen.kt               # 表盘 UI + 权限申请流程
    └── theme/Theme.kt               # 深色配色
app/src/test/java/com/nsc/odometer/inertial/
└── InertialEstimatorTest.kt         # 惯性估计器单元测试
```

### 速度模式（界面上方可切换，选择会记住）

| 模式                       | 计算方式                                                   | 说明                                      |
| -------------------------- | ---------------------------------------------------------- | ----------------------------------------- |
| **通用速度**（默认） | `Location.speed` 优先；为 0/缺失时退回坐标差分           | 兼顾精度与兼容性，推荐日常使用            |
| **系统速度**         | 只用 `Location.getSpeed()`，返回什么就是什么             | 不做静止归零等任何加工，用于对比/排查 GPS |
| **坐标差分**         | 只用相邻两帧坐标的距离（`Location.distanceTo`）÷ 时间差 | 完全不用系统 speed；静止噪声会被归零      |

两点距离用 `GeoMath.distanceMeters()` → `Location.distanceTo()`（WGS-84 椭球 Vincenty 反解）。

顶部状态栏会显示 GNSS 卫星数 `卫星 已用/可见`，点击该标签会弹出按星座细分的列表（如 `GPS 6/12 · 北斗 5/9 · GLONASS 0/4`）：
通过 `GnssStatus.Callback` 统计 `usedInFix` 为 true 的卫星数，按 `getConstellationType`
区分 GPS / 北斗 / GLONASS / GALILEO / QZSS / SBAS（需精确位置权限；无信号时不显示）。

### 速度与里程怎么算的

- **瞬时速度**：取决于上面选的速度模式，乘 3.6 得 km/h。
  坐标差分速度的可信上限 300 m/s（≈1080 km/h），超过才视为定位跳变。
- **静止判定**：通用 / 坐标差分模式下，低于 0.8 m/s（≈2.9 km/h）直接归零，
  避免 GPS 噪声让表盘乱跳；系统速度模式不做此处理。
- **里程**：相邻定位点距离（`Location.distanceTo`）累加，与速度模式无关，四重过滤抗漂移：
  1. 定位精度差于 60 m 的点不参与；
  2. 单步位移 < 2 m 不计（滤静止抖动）；
  3. 推算速度 > 300 m/s（≈1080 km/h）视为跳变丢弃；
  4. 两次定位间隔 < 0.2 s 时不参与推算，避免噪声被放大。
- **平均速度** = 总里程 ÷ 总用时（含停车时间），运行满 3 秒后才显示，避免除零。
- **最高速度**取全程最大瞬时速度。

### 惯性推算（地铁 / 隧道无 GPS 兜底）

详见 [`docs/subway-hsr-inertial-speed.md`](docs/subway-hsr-inertial-speed.md)。要点：

- **传感器**：加速度计 + `TYPE_GAME_ROTATION_VECTOR`（陀螺仪 + 加速度计，**不用磁力计**，避开车厢磁场干扰）
  + 陀螺仪。设备系加速度换到世界系（东-北-天）并剔除重力后，对水平分量做一次积分得到速度矢量，取模长得速度。
- **停站锚点（ZUPT）**：持续静止（|a| < 0.12 m/s²、角速度 < 0.15 rad/s，保持 ≥ 1 s）且估算速度 < 2.5 m/s
  时判定停站，速度清零，同时在线估计加速度零偏。地铁每站停靠会自动重置误差。
- **置信度**：距上次锚点每过 3 分钟线性衰减到 0，置信度耗尽后界面显示「无信号」。
- **GPS 融合**：GPS 超过 3 s 无有效定位（或精度 > 60 m）时切换到惯性速度，里程也按惯性速度积分；
  GPS 恢复后立即重新锚定。界面状态会显示 `惯性推算 xx%` / `无信号`，不会冒称 GPS。
- **启用模式**：惯性推算**只在「通用速度」模式下启用**（系统速度 / 坐标差分不启动 IMU），
  切换速度模式时自动启停。
- **界面显示**：平时只显示 `GPS` / `网络定位`；只有惯性接管（GPS 断流）时才显示 `惯性推算 xx%`；
  惯性也不可用时显示 `无信号`。
- **前提**：手机需固定在桌板 / 座位 / 支架上，手持或放口袋里结果不可信；启动时若已在行驶中，
  需要等一次停站 + 起步才能建立锚点（高铁场景优先用 GPS，断流时靠最后速度 / 惯性兜底）。
- **测试**：`gradle testDebugUnitTest` 跑 `InertialEstimatorTest`（合成数据：零偏学习、加速积分、
  巡航不误触发停站、制动归零、GPS 锚点、置信度衰减等）。

---

## 五、已知限制 / 可继续做的事

- [ ] **后台被杀**：国产 ROM（MIUI/EMUI/ColorOS）需要手动允许"自启动"和"后台运行"，否则息屏久了会被杀。
- [ ] **轨迹地图**：需要引入 Google Maps 或高德/百度 SDK（Google 在国内不可用，建议高德）。
- [ ] **分段计程**：多段里程（本次行程 / 累计总里程）可加 Room 持久化。
- [ ] **屏幕常亮**：可加 `FLAG_KEEP_SCREEN_ON` 开关。
- [ ] **单位切换**：mph / km/h。
- [ ] **GPS 冷启动提示**：可以在拿不到定位时显示"正在搜索卫星…"。
- [ ] **地铁站间距离表**：离线预置站间距，用「站间时间 + 距离」校准惯性平均速度。
- [ ] **高铁匀速先验**：长隧道内检测到稳定巡航时直接用最后速度，不做积分。
- [ ] **手机未固定检测**：手拿 / 口袋姿态突变时降低惯性置信度或暂停推算。

---

## 六、开发环境备注（本机踩过的坑）

1. **AAPT2 不识别 `mipmap-anydpi` 目录**：把 adaptive-icon 放进去会报
   `resource mipmap/ic_launcher not found`，必须放在 `mipmap-anydpi-v26`。
   因此 `app/build.gradle.kts` 里 `lint { disable += "ObsoleteSdkInt" }` 忽略"可合并目录"提示。
2. **Gradle 官方发行版源在国内超时**：wrapper 的 `distributionUrl` 已改到
   `https://mirrors.cloud.tencent.com/gradle/gradle-8.13-bin.zip`。
3. **JDK 25 不能用**：本机默认 `JAVA_HOME` 是 GraalVM 25，AGP 8.7 不支持，构建要显式设 `JAVA_HOME` 到 JDK 17。
4. **`gradle clean` 报目录被占用**：先 `gradle --stop` 停 daemon，再手动删 `app/build`。

---

## 七、许可

个人项目，随意改动。
