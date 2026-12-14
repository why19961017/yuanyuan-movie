<p align="center">
  <img src="docs/logo.png" width="96" height="96" alt="远远影视 Logo" />
</p>

<h1 align="center">远远影视（Yuanyuan Movie）</h1>

<p align="center">
  原生 Android（Kotlin + View + Media3）本地影视聚合播放器，支持手机与 Android TV。
</p>

<p align="center">
  <a href="https://github.com/why19961017/yuanyuan-movie/releases/latest">
    <img src="https://img.shields.io/badge/下载最新%20APK-v2.3.42-1668E8?style=for-the-badge&logo=android&logoColor=white" alt="下载最新 APK" />
  </a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Version-2.3.42-1668E8?style=flat-square" alt="Version 2.3.42" />
  <img src="https://img.shields.io/badge/Android-7.0%2B%20(API%2024)-3DDC84?style=flat-square&logo=android&logoColor=white" alt="Android 7.0+" />
  <img src="https://img.shields.io/badge/Kotlin-1.9.23-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin" />
  <img src="https://img.shields.io/badge/Media3-1.5.1-0B57D0?style=flat-square" alt="Media3 1.5.1" />
  <img src="https://img.shields.io/badge/License-GPL--3.0-blue?style=flat-square" alt="GPL-3.0" />
</p>

---

## 直接下载安装

无需编译源码，前往 **[GitHub Releases（最新版）](https://github.com/why19961017/yuanyuan-movie/releases/latest)** 直接下载 `yuanyuan-movie-v2.3.42.apk` 即可在 Android 7.0+ 手机或 Android TV 上安装使用。

## 项目简介

**远远影视**（包名 `com.yuanyuan.movie`）是一款基于标准 Apple CMS v10 / LibreTV 数据协议的原生 Android 客户端，纯本地运行、无自建后端服务器。所有收藏、观看历史、搜索记录与片源配置均保存在设备本地。

## 核心特性

- **三套精致主题**：默认浅色「液态玻璃」（实时玻璃模糊、可拖动底部悬浮导航栏与微交互）、温润奶油白、暗夜曜石。
- **多片源聚合与管理**：支持自定义添加/停用/测速第三方 Apple CMS 采集接口与 M3U/直链片源；内置 Blender 官方开源短片体验入口（CC 许可）。
- **专业级播放体验**：基于 AndroidX Media3（ExoPlayer 1.5.1），支持 HLS/MP4/WebM 播放、横屏亮度/音量/进度手势、进度条拖动实时帧预览、倍速/画面比例、片头片尾滑块跳过、定时暂停、全屏锁屏与画中画（PiP）。
- **线路识别与容错回退**：播放面板实时识别有效媒体流与真实分辨率，支持单条/按源/全量按需重测，弱网或卡顿时支持延迟与画质综合兜底切源。
- **离线缓存**：支持 MP4、WebM 与点播 HLS 分片并行缓存、多选批量下载及按作品归档管理。
- **局域网 DLNA 投屏**：基于 SSDP 发现与 UPnP AVTransport 控制，支持在线 HLS 本地局域网中转、流畅优先选流、离线缓存投屏及停播二次确认。
- **双端与无障碍适配**：支持手机竖/横屏与 Android TV（Leanback 入口 + D-Pad 遥控器导航）。

## 项目结构

```text
.
├── app/
│   ├── src/main/
│   │   ├── java/com/yuanyuan/movie/
│   │   │   ├── data/          # 网络层 (Http)、CMS 协议解析与探测、本地缓存/SQLite、离线下载、DLNA 投屏
│   │   │   ├── ui/            # 页面与模块化控制器（首页、搜索、详情、播放器、片库、个人页、主题与玻璃视图）
│   │   │   └── widget/        # 自适应网格等自定义组件
│   │   ├── res/               # 布局、多主题样式、图标与资源（中文/英文）
│   │   └── baseline-prof.txt  # 启动与核心路径 Baseline Profile
│   ├── src/test/              # Robolectric & JUnit 4 离线单元测试套件
│   ├── build.gradle.kts
│   └── proguard-rules.pro
├── docs/logo.png
├── .github/workflows/ci.yml   # GitHub Actions 离线单测与 Lint 流水线
├── build.gradle.kts
├── settings.gradle.kts
└── LICENSE
```

## 本地构建与测试

### 环境要求

- **JDK 17**
- **Android SDK 35**（`compileSdk = 35`、`targetSdk = 34`、`minSdk = 24`）
- **Gradle 8.6**（已内置 Gradle Wrapper，无需额外安装）

> Windows 环境建议将仓库克隆至纯英文路径下构建，避免部分构建工具对中文路径产生兼容问题。

### 常用命令

```bash
# 1. 运行离线单元测试（自动排除联网集成测试）
./gradlew :app:testDebugUnitTest

# 2. 运行 Android Lint 检查
./gradlew :app:lintDebug

# 3. 编译 Debug APK
./gradlew :app:assembleDebug

# 4. 可选：运行需要公网环境的集成测试
./gradlew :app:integrationTest
```

### 正式版签名打包

发布构建不内置签名密钥，统一通过当前进程环境变量注入：

| 环境变量 | 说明 |
| :--- | :--- |
| `YY_RELEASE_KEYSTORE` | Keystore（`.jks`）文件路径 |
| `YY_RELEASE_STORE_PASSWORD` | Keystore 密码 |
| `YY_RELEASE_KEY_ALIAS` | 密钥别名 |
| `YY_RELEASE_KEY_PASSWORD` | 密钥密码 |

配置完成后执行：

```bash
./gradlew :app:assembleRelease
```

产物位于 `app/build/outputs/apk/release/`。

## 隐私与安全说明

- 应用不请求通讯录、短信、定位等敏感权限，不向任何自建服务器收集或上传个人数据。
- 观看历史、收藏、搜索词与片源配置仅保存在本地存储；大块列表缓存采用 `filesDir/cache` 异步落盘。
- 网络配置（`network_security_config.xml`）仅信任系统证书，保留明文 HTTP 兼容用于用户自定义片源接口与局域网 DLNA 投屏中转。

## 免责声明

1. 本项目为开源技术研究与本地媒体播放器示例，**不存储、不制作、不分发任何音视频文件**，所有影视数据与媒体流均由用户自行访问或配置的第三方接口提供。
2. 代码中附带的示例/默认第三方采集站地址与公开片单仅供开发调试参考，项目作者不对第三方站点的内容合法性、稳定性及版权归属承担责任。
3. 使用者应自行确保所配置和播放的片源具备合法授权，严格遵守所在国家或地区的法律法规，禁止将本项目用于任何商业盈利或违法违规用途。
4. 如任何内容涉及版权或合法权益问题，请通过 [GitHub Issues](https://github.com/why19961017/yuanyuan-movie/issues) 联系移除。

## 开源协议与致谢

- 本项目基于 **[GNU General Public License v3.0](LICENSE)** 开源协议发布。
- 内置高清开放短片体验素材来自 [Blender Studio](https://studio.blender.org/)（CC BY 3.0 / 4.0），其余内置公开体育样片分别来自 Wikimedia Commons（CC BY 3.0）与 DVIDS 公开档案，应用内均保留完整署名与许可链接。
