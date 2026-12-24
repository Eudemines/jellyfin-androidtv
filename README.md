# Jellyfin for Android TV · 弹幕版

本仓库是一个带**弹幕播放**能力的 Jellyfin Android TV 客户端分支，基于 [fengymi/jellyfin-androidtv](https://github.com/fengymi/jellyfin-androidtv) 的弹幕版 fork，并在此基础上同步了 [Jellyfin 官方](https://github.com/jellyfin/jellyfin-androidtv) 最新代码（当前基线 **v0.20.3**），修复了若干实际使用中遇到的问题。

应用包名保持为 fork 的 `com.fengymi.jellyfin.androidtv`，与官方版 `org.jellyfin.androidtv` 不同，因此**可以与官方版共存（双开）**，不会互相覆盖。

---

## 主要特性

### 弹幕
- 集成 [DanmakuFlameMaster](https://github.com/fengymi/DanmakuFlameMaster)（`v1.2.8`，B 站弹幕渲染引擎的 fork）渲染弹幕，支持播放界面内开关与设置。
- 弹幕时间轴以播放器实际位置高频同步（16ms），显著改善掉帧、与画面不同步的问题。
- 修复弹幕获取失败时 `null` 内容导致的异常提示，失败场景静默降级，不影响正常播放。

### 中文音轨
- 多轨视频（含中文及其他语言音轨）默认优先选择中文音轨，避免播放时落到外语配音。
- 修正了切换音轨后被强制切回中文的问题：仅在用户**未手动选择**时才应用中文优先策略。
- 在「设置 → 播放 → 高级」中提供 **「优先选择国语配音」** 开关，可随时关闭该行为。

### 其他修复
- 修复系统主题切换无效果：设置页改为在选中主题后立即写入偏好并主动触发主题重建，不再依赖 Activity 的 `onResume`。
- 版本号与 Jellyfin 官方同步为 `0.20.3`（`versionCode 200399`），构建产物文件名自动携带版本号。
- 清理 `DanmuPlaybackController` 的 IDE 警告并规范线程池创建（显式 `ThreadPoolExecutor`，避免 `Executors` 默认的无界队列风险）。
- 签名配置支持从 `local.properties` 读取，密钥文件已从版本控制中排除。
- 构建加速：Gradle Wrapper 指向华为云 `gradle-9.9.2-all.zip`（自带源码），依赖仓库前置阿里云镜像，官方源保留兜底。

### 官方代码同步
- 跟踪上游[Jellyfin 官方](https://github.com/jellyfin/jellyfin-androidtv) 分支 `release-0.20.z`，通过 rebase 将官方增量合入 `danmu-dev` 与 `master`，持续获得官方的 bug 修复、依赖更新与安全补丁。
- 已同步至 **v0.20.3**：AndroidX Media3 升级至 `1.11.2`、修复切换用户后屏保不启动、屏保停止后台轮询、异步加载媒体库偏好并修复 `BrowseGridFragment` 视图解绑、保留服务端 remux 时的杜比视界、修复详情页版本菜单陈旧问题。

---

## 构建

### 环境要求
- JDK（与 Gradle 9.9.2 兼容，建议 JDK 21）
- Android SDK：compileSdk 37 / minSdk 23 / targetSdk 36
- Gradle Wrapper 9.9.2（项目已自带，无需手动安装）

推荐直接使用 Android Studio 打开项目；命令行构建同样支持。

### Debug 包
```bash
./gradlew assembleDebug
```
产物：`app/build/outputs/apk/debug/`，使用独立 app-id，可直接安装。

### 签名 Release 包
在项目根目录的 `local.properties` 中配置签名信息（该文件不入库）：

```properties
sdk.dir=/path/to/Android/Sdk
keystore.file=release.jks
keystore.password=<keystore 密码>
signing.key.alias=<别名>
signing.key.password=<密钥密码>
```

也支持通过 Gradle 属性或同名大写环境变量（如 `KEYSTORE_FILE`）提供。四项齐全时会自动创建 `release` 签名配置，然后执行：

```bash
./gradlew assembleRelease
```

产物：`app/build/outputs/apk/release/jellyfin-androidtv-v0.20.3-release.apk`（文件名自动携带版本号）。

---

## 分支说明

| 分支 | 用途 |
| --- | --- |
| `danmu-dev` | 本 fork 的主开发分支，包含全部弹幕定制与本地修复 |
| `master` | 与 `danmu-dev` 保持同步的稳定分支 |
| `jellyfin-official-release` | 上游官方发布分支的本地镜像，当前指向 tag `v0.20.3`，用于向 `danmu-dev` / `master` rebase 同步 |

远程仓库：
- GitHub：`https://github.com/Eudemines/jellyfin-androidtv.git`
- Gitee：`https://gitee.com/Eudemines/jellyfin-tv-danmu.git`
- 上游官方：`https://github.com/jellyfin/jellyfin-androidtv.git`

---

## 致谢与许可

- 上游客户端：[Jellyfin Android TV](https://github.com/jellyfin/jellyfin-androidtv)
- 弹幕版来源：[fengymi/jellyfin-androidtv](https://github.com/fengymi/jellyfin-androidtv)
- 弹幕渲染：[DanmakuFlameMaster](https://github.com/fengymi/DanmakuFlameMaster)

本项目沿用 Jellyfin 的 **GPL-2.0** 许可证，详见 [LICENSE](LICENSE)。本项目为个人维护的第三方分支，与 Jellyfin 官方团队无关。
