<div align="center">

<img src="app/src/main/res/drawable-nodpi/haoting_tv_banner.png" alt="好听-TV Banner" width="360" />

# 好听-TV（Walkman TV 增强版）

**专为 Android TV / 客厅大屏打造的 Hi-Res 音乐与 Folia 动态歌词舞台播放器**

[![Release](https://img.shields.io/github/v/release/qq294716498/walkman-tv?style=flat-square&color=10B981)](https://github.com/qq294716498/walkman-tv/releases/latest)
[![Android](https://img.shields.io/badge/Android%20TV-6.0%2B%20(API%2023)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/qq294716498/walkman-tv/releases)
[![Kotlin](https://img.shields.io/badge/Kotlin-Compose%20for%20TV-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org/)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue?style=flat-square)](LICENSE)

<br />

<img src="docs/images/discover-home.png" alt="好听-TV 发现音乐首页" width="100%" />

</div>

---

> **项目说明**：本项目基于 [SincereXing/walkman-tv（原版 WALKMAN）](https://github.com/SincereXing/walkman-tv) 深度演进，保留其 Kotlin + Jetpack Compose for TV + Media3 架构与遥控器交互，采用独立包名 `com.walkman.tv.autosource`（可与原版共存）。遵循 [Apache License 2.0](LICENSE)。
>
> **使用前须知**：部分在线曲目需在「设置 → 自定义音源」导入兼容 **lx-music v4 协议** 的用户脚本以解析真实音频流；应用本身不内置音源脚本或版权音乐内容。

---

## 核心亮点

### 1. Folia 沉浸式 GPU 动态歌词舞台（专为电视 GPU 深度调优）

<p align="center">
  <img src="docs/images/folia-lumiere.png" alt="Folia 绘光 Lumiere 动态歌词舞台 · Master FLAC 24bit/96kHz" width="98%" />
</p>
<p align="center">
  <img src="docs/images/folia-raindrop.png" alt="Folia 雨窗水滴玻璃动态歌词舞台" width="49%" />
  <img src="docs/images/player-vinyl.png" alt="原生动态歌词 · 旋转黑胶与实时声波" width="49%" />
</p>

- **丰富的歌词风格**：播放器内直接打开「歌词样式工坊」，支持原生「经典」「类苹果（60fps 像素扫光 + 旋转黑胶盘）」与 **18 套 Folia WebGL2 / PixiJS / Three.js 动态舞台模板**、**6 种流动背景**、字体族、字号倍率、律动强度、日间模式与随机切换。
- **针对电视芯片（如 Mali-G52）专项优化**：
  - 提供直观的 **480P 极速 / 720P 流畅 / 1080P 标准（默认） / 2K 超清** 分辨率预设，**同步缩放前景歌词与动态背景着色器**；
  - 全分辨率强制关闭昂贵的 WebGL 硬件抗锯齿与 CSS `backdrop-filter` 纹理回读；
  - 前景歌词与动画锁定 **60Hz / 屏幕原生刷新率**，底层慢速流动背景独立 30fps 节流，并将 Bloom 辉光 FBO 层级压缩减半；
  - 内置「舞台辉光（Bloom）」与「背景胶片颗粒（Latent Dithering，默认关闭单着色器）」开关，自由平衡画质与帧率；
  - 根布局隔离 1Hz 进度心跳，隐藏控件时外层 Compose 零多余重组。

### 2. 多平台云音乐与横向电台中心

<p align="center">
  <img src="docs/images/qishui-radio.png" alt="汽水电台与场景模式" width="49%" />
  <img src="docs/images/cloud-accounts.png" alt="汽水 / 网易云 / QQ音乐 多账号管理" width="49%" />
</p>

- **顶部横向电台切换**：在「登录歌单」页顶部支持 **「汽水电台 | 网易云电台」** 横向标签切换，无需滚到底部即可直达。
- **汽水音乐（抖音体系）**：支持车机 OpenSDK 扫码登录、私人歌单与**汽水电台无限续播**（默认模式、熟悉模式、新鲜探索及全部场景/情绪电台，队列播完自动续载下一批 20 首）。
- **网易云音乐**：支持扫码 / 手机号验证码登录、多账号切换，顶部横向直达**私人 FM、心动模式、每日推荐、私人雷达、播客、云盘、最近播放**，下方支持推荐歌单与个人歌单。
- **QQ 音乐 & 全平台聚合**：支持 QQ 音乐扫码登录与个人歌单；首页发现页与歌单/榜单/搜索覆盖 **汽水、酷我、酷狗、QQ 音乐、网易云**。
- **LX Sync Server 歌单同步**：内置洛雪同步服务客户端，支持启动自动同步与收藏/自建歌单变更自动推送。

### 3. 智能音质解析：先降质秒播 + 同歌同歌手无缝切高音质

```mermaid
flowchart LR
    A["点击播放 / 切歌"] --> B["原平台首选音质快速降级起播"]
    B --> C{"是否触发降质?"}
    C -- "否（已达首选音质）" --> D["正常播放 + 文件头真实规格探测"]
    C -- "是（先播着不卡顿）" --> E["后台搜其他平台：歌名+作者完全一致"]
    E --> F{"找到更高音质且预校验可用?"}
    F -- "是" --> G["按当前播放时间无缝切换 + 标题下方常驻提示"]
    F -- "否" --> H["保持当前稳定播放 + 常驻降级提示"]
    B -- "各平台均无法解析" --> I["顶部浮层提示并自动跳过进入下一首"]
```

- **8 档音质体系与真实码率探测**：支持 `Master 臻品母带`、`Atmos+`、`Atmos`、`Hi-Res`、`24bit FLAC`、`FLAC`、`320k`、`128k`，并通过文件头实测（`AudioSpecProbe`）校准展示真实规格（如 `FLAC 24bit/96kHz`）。
- **多源歌词兜底**：自动结合当前平台、汽水 KRC/LRC 与跨平台歌词补全。

### 4. 为客厅与大屏打磨的交互细节

- **旋转黑胶 + 4 行歌词侧边栏**：首页左侧正在播放面板采用精致旋转黑胶盘与 **4 行同步滚动高亮歌词**，搭配实时频谱与进度条。
- **零卡顿预加载页**：点击首页 Banner、推荐歌单、排行榜、登录歌单立即进入无进度条呼吸骨架屏预加载页，后台拉取完成后原地刷新列表，随时按返回键可取消。
- **输入即搜**：搜索页移除多余的「搜索」确认键，遥控器键盘输入或删除字符时自动防抖实时出结果，同时支持手机局域网扫码输入。
- **遥控器 + 触摸/飞鼠双适配**：播放器底部进度条既支持遥控器左右键加速快进/快退，也支持触屏/鼠标/飞鼠直接点击与水平拖拽跳转。
- **音频输出掌控**：内置均衡器、硬件音频直通（Audio Offload）开关与强制软解开关，兼容各类电视盒子与功放设备。

---

## 功能一览

| 模块 | 主要能力 |
| --- | --- |
| **发现与推荐** | 左侧旋转黑胶 + 4 行同步歌词面板；右侧多平台 Banner 轮播、推荐歌单、排行榜，点击即进骨架屏预加载页 |
| **登录歌单 / 电台** | 顶部横向切换「汽水电台 \| 网易云电台」；汽水无限续播与场景电台；网易云私人 FM/心动/日推/雷达/播客/云盘/最近播放；汽水/网易云/QQ 多账号歌单 |
| **实时搜索** | 汽水、酷我、酷狗、QQ、网易云聚合搜索；输入即搜（自动防抖）、遥控键盘与手机扫码输入 |
| **播放器与歌词** | Media3 ExoPlayer、Hi-Res 文件头实测徽章、Folia 18 套动态歌词舞台、原生经典/类苹果歌词、触摸拖拽进度条、常驻降级/切源提示、MV 播放 |
| **智能音源与同步** | QuickJS 运行 lx-music v4 脚本、优先降质秒播 + 同歌同歌手后台无缝升音质、无法播放自动跳过提示、LX Sync Server 自动同步 |
| **本地与下载** | 单曲/批量下载、SAF 自定义目录、标签写入、本地音乐扫描、收藏/历史/自建歌单、应用内自动检查更新 |

---

## 下载与安装

前往 [Releases](https://github.com/qq294716498/walkman-tv/releases/latest) 下载适合设备的 APK：

| 文件名后缀 | 适用设备 |
| --- | --- |
| `arm64-v8a` | 绝大多数 64 位 Android TV / 电视盒子（推荐，体积更小） |
| `armeabi-v7a` | 老款 32 位 ARM 电视或盒子 |
| `x86_64` | x86 设备或 Android TV 模拟器 |
| `universal` | 不确定架构时的全平台通用包 |

- **最低系统要求**：Android 6.0（API 23）及以上。
- **安装方式**：U 盘拷贝通过电视文件管理器安装，或电脑执行 `adb install <apk>`。
- **应用内更新**：在「设置 → 检查更新」可直接拉取本仓库最新 Release 并按当前设备 ABI 自动下载安装。

---

## 快速上手

1. **导入自定义音源**：进入「设置 → 自定义音源」，通过局域网手机扫码、URL 或本地文件导入 lx-music v4 脚本。
2. **连接云账号**：进入顶部「登录歌单」右上角「管理账号」，扫码连接汽水音乐、网易云音乐或 QQ 音乐，即可在顶部横向切换电台与浏览个人歌单。
3. **调校 Folia 歌词舞台**：播放界面打开「歌词样式」，自由切换 18 套动态舞台、背景模式、分辨率（`480P` / `720P` / `1080P` / `2K`）以及辉光/颗粒开关。
4. **开启歌单云同步（可选）**：在「设置」或「登录歌单 → LX 同步」配置 LX Sync Server 地址与同步密钥，实现跨设备收藏与歌单自动同步。

---

## 技术栈与本地构建

- **UI 与架构**：Kotlin、Jetpack Compose for TV、Material 3、Coroutines / StateFlow
- **音视频内核**：AndroidX Media3（ExoPlayer / AudioProcessor 实时电平 / 音频直通与软解切换）
- **可视化舞台**：Offline WebView + Folia Engine（PixiJS v8 / Three.js / WebGL2 Shaders）
- **脚本与网络**：QuickJS（lx-music v4 沙箱）、OkHttp、Coil、NanoHTTPD + ZXing（局域网扫码）
- **构建环境**：JDK 17、Android SDK（`compileSdk 36`、`minSdk 23`、`targetSdk 34`）

```bash
# 运行全部单元测试
./gradlew testDebugUnitTest

# 构建 Debug / Release APK（输出在 app/build/outputs/apk/）
./gradlew assembleDebug
./gradlew assembleRelease
```

自动化构建见 [.github/workflows/debug.yml](.github/workflows/debug.yml) 与 [.github/workflows/release.yml](.github/workflows/release.yml)。

---

## 致谢与免责声明

- 感谢原版项目 [SincereXing/walkman-tv](https://github.com/SincereXing/walkman-tv) 提供的优秀电视端架构与基础实现。
- 感谢 [whycfawa/folia-android](https://github.com/whycfawa/folia-android) 提供的动态歌词舞台视觉引擎与模板创意。
- 感谢 [洛雪音乐 lx-music](https://github.com/lyswhut/lx-music-mobile) 的自定义源脚本协议与同步生态。
- 本项目仅供个人学习与技术交流使用，与汽水音乐、网易云音乐、QQ 音乐、酷狗音乐、酷我音乐均无官方关联；应用不提供或存储任何版权音频内容，请支持正版音乐。
