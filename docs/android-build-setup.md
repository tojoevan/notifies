# Android 构建环境搭建指南（macOS arm64 / 最小磁盘占用）

- 日期：2026-12-21
- 适用：notifies 第一版 demo，原生 Kotlin + AppWidget，真机调试
- 目标：不装 Android Studio、不装模拟器，用纯 CLI 工具链构建 APK，占用约 1.5–2GB

---

## 0. 磁盘账（先算清楚再动手）

当前状态：

| 项 | 值 |
|---|---|
| 数据盘可用 | 约 16 GiB（228 GiB 中已用 189 GiB，93%） |
| 架构 | arm64（Apple Silicon） |
| Homebrew | 已装（7.0.21） |
| adb | 已有 `/opt/homebrew/bin/adb`，无 SDK |
| JDK / SDK / Gradle | 无 |
| `~/Library/Android` / `~/.gradle` | 不存在 |

各组件占用估算（arm64，实测量级）：

| 组件 | 估算 | 说明 |
|---|---|---|
| JDK 17 (Temurin) | ~200 MB | |
| Android cmdline-tools | ~130 MB | 解压后 |
| platform-tools | ~20 MB | 含 adb/fastboot |
| android-35 platform | ~90 MB | 编译目标 |
| build-tools 35.0.0 | ~70 MB | aapt2、dx 等 |
| Gradle 发行版 + 依赖缓存 | ~500 MB–1 GB | 随构建增长，主要是 Kotlin/AGP/AndroidX |
| **合计** | **~1.5–2 GB** | |
| Android Studio（本次不装） | 3–5 GB | 含 IDE 索引、内置 JDK |
| 模拟器 system image（本次不装） | 1.5–2 GB / 每个 API | 用真机替代 |

结论：16 GiB 够走 CLI 路线；装全套 IDE + 模拟器会吃掉大半剩余空间，不建议。

---

## 1. 安装 JDK 17

> 实际搭建记录（2026-12-21）：`brew install --cask temurin@17` 在本机失败——cask 内部调用 `sandbox-exec` 被系统拒绝（`Operation not permitted`），放开工具沙箱也无效。改用手动下载 tarball 解压到用户目录，无需 sudo、不写系统目录，已验证可用。以下为实际采用的方式。

从 Adoptium 下载 JDK 17（arm64）并解压到 `~/.local/jdk`：

```bash
mkdir -p "$HOME/.local/jdk"
curl -fL "https://api.adoptium.net/v3/binary/latest/17/ga/mac/aarch64/jdk/hotspot/normal/eclipse" \
  -o /tmp/temurin17.tar.gz
tar -xzf /tmp/temurin17.tar.gz -C "$HOME/.local/jdk"
rm /tmp/temurin17.tar.gz
```

解压后路径形如 `~/.local/jdk/jdk-17.0.21.1+2/Contents/Home`。验证：

```bash
"$HOME/.local/jdk/jdk-17.0.21.1+2/Contents/Home/bin/java" -version
```

（若 brew cask 在你的环境可用，也可用 `/usr/libexec/java_home -v 17` 定位 JDK。）

---

## 2. 安装 Android 命令行工具

手动下载（选最新 zip）：<https://developer.android.com/studio#command-line-tools-only>
macOS 版文件名形如 `commandlinetools-mac-<版本号>_latest.zip`。

解压到 SDK 目录，注意 `latest` 这层目录必须存在：

```bash
mkdir -p "$HOME/Library/Android/sdk/cmdline-tools"
unzip ~/Downloads/commandlinetools-mac-*_latest.zip \
  -d "$HOME/Library/Android/sdk/cmdline-tools"
mv "$HOME/Library/Android/sdk/cmdline-tools/cmdline-tools" \
   "$HOME/Library/Android/sdk/cmdline-tools/latest"
```

验证：

```bash
"$HOME/Library/Android/sdk/cmdline-tools/latest/bin/sdkmanager" --version
```

---

## 3. 配置环境变量

写入 `~/.zshrc`：

```bash
export ANDROID_HOME="$HOME/Library/Android/sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export JAVA_HOME="$HOME/.local/jdk/jdk-17.0.21.1+2/Contents/Home"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
```

生效：

```bash
source ~/.zshrc
```

> 注：因为 JDK 是手动解压安装的（非系统 cask），`JAVA_HOME` 写死到 `~/.local/jdk/<版本>/Contents/Home`。JDK 升级后需同步改这一行。若用 cask 安装，则可改用 `$(/usr/libexec/java_home -v 17)` 动态取。

---

## 4. 安装最小 SDK 组件

接受许可后只装三样：

```bash
yes | sdkmanager --licenses
sdkmanager "platform-tools" "platforms;android-35" "build-tools;35.0.0"
```

验证：

```bash
sdkmanager --list_installed
adb version
```

**adb 版本冲突**：本机已有 brew 装的 `/opt/homebrew/bin/adb`。上面 PATH 把 SDK 的 platform-tools 放在前面，会优先用 SDK 版本。若要彻底统一，可执行 `brew uninstall android-platform-tools`，只保留 SDK 里的那份；两者版本差异大时真机连接会报 `device offline`。

---

## 5. Gradle（手动安装，已验证）

> 实际搭建记录（2026-12-21）：手动下载 Gradle 8.9 解压到 `~/.local/gradle`，配合 AGP 8.6.1 端到端编译 APK 成功（`BUILD SUCCESSFUL`，46s）。未用 `brew install gradle`，也未用 Wrapper——手动装版本明确、不与 wrapper 打架。

下载解压 Gradle 8.9：

```bash
mkdir -p "$HOME/.local/gradle"
curl -fL "https://services.gradle.org/distributions/gradle-8.9-bin.zip" \
  -o /tmp/gradle89.zip
unzip -q /tmp/gradle89.zip -d "$HOME/.local/gradle"
rm /tmp/gradle89.zip
```

验证（需带 JAVA_HOME）：

```bash
export JAVA_HOME="$HOME/.local/jdk/jdk-17.0.21.1+2/Contents/Home"
"$HOME/.local/gradle/gradle-8.9/bin/gradle" --version
```

构建 APK（AGP 版本建议在工程 `build.gradle` 里固定为 `8.6.1`）：

```bash
cd <工程目录>
export JAVA_HOME="$HOME/.local/jdk/jdk-17.0.21.1+2/Contents/Home"
export ANDROID_HOME="$HOME/Library/Android/sdk"
export PATH="$HOME/.local/gradle/gradle-8.9/bin:$PATH"
gradle assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

如果后续新建工程想用 Wrapper，可用已装的 Gradle 执行一次 `gradle wrapper` 生成 `gradlew` 及相关文件，之后再构建就不依赖手动装的 Gradle。

---

## 6. 真机调试

1. 手机：设置 → 关于手机 → 连点「版本号」7 次开启开发者选项
2. 开发者选项 → 打开「USB 调试」；如需通过 WiFi 调试，再开「无线调试」
3. USB 连接后确认授权弹窗

```bash
adb devices          # 应看到设备序列号 + device
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb logcat | grep -i notifies
```

小部件验证：桌面长按 → 小部件 → 找到 notifies。若找不到，检查 `AppWidgetProvider` 的 `android:exported="true"` 与 `meta-data android.appwidget.provider`。

---

## 7. 磁盘回收（可选，只在需要时）

以下只清理开发缓存，不碰个人文件。执行前确认没有正在跑的 Gradle 构建。

```bash
brew cleanup -s                      # 清理 Homebrew 旧下载与旧版本
rm -rf "$HOME/.gradle/caches"        # Gradle 依赖缓存，下次构建会重新下载（会重新占回空间）
```

如果后续仍紧张，优先级：先删模拟器镜像（本方案没装）→ 再删 Gradle 缓存 → 最后才考虑 Android Studio（本方案没装）。

---

## 8. 已知坑

- `sdkmanager` 报 `JAVA_HOME is not set`：第 3 步没生效，重开终端或 `source ~/.zshrc`。
- 下载慢或失败：配置代理环境变量 `HTTPS_PROXY` / `HTTP_PROXY` 后重试。
- `adb devices` 显示 `unauthorized`：手机弹窗没点允许，或 USB 线只能充电不能传数据。
- arm64 模拟器镜像在 Apple Silicon 可跑但慢且大，本方案刻意跳过；小部件调试真机反而更直观。
- Gradle 首次构建占用会跳到 ~1 GB，属正常，之后增量构建增量很小。

---

## 9. 搭建完成状态（2026-12-21 实测）

已按本指南在本机搭建并逐项验证通过：

| 组件 | 版本 | 路径 | 占用 |
|---|---|---|---|
| JDK | Temurin 17.0.21.1 | `~/.local/jdk/jdk-17.0.21.1+2` | 310M |
| Android cmdline-tools | 12.0 | `~/Library/Android/sdk/cmdline-tools/latest` | — |
| Android SDK Platform | 35 (rev 2) | `~/Library/Android/sdk/platforms/android-35` | 合计 689M |
| Build-Tools | 35.0.0 | `~/Library/Android/sdk/build-tools/35.0.0` | 同上 |
| Platform-Tools (adb) | 37.0.3 | `~/Library/Android/sdk/platform-tools` | 同上 |
| Gradle | 8.9 | `~/.local/gradle/gradle-8.9` | 145M |
| Gradle 依赖缓存 | AGP 8.6.1 等 | `~/.gradle` | 328M |

- 环境变量已写入 `~/.zshrc`，新开 shell 自动生效（已验证）。
- 端到端验证：建立最小 Android 工程执行 `gradle assembleDebug`，`BUILD SUCCESSFUL in 46s`，产出含 `classes.dex` + `AndroidManifest.xml` 的 APK。
- 验证工程在 `~/.local/android-buildtest`（临时工程，可删）。
- 总新增占用约 1.5 GB，磁盘从 16Gi 可用降到约 14Gi。
- 待验证：真机连接（`adb devices`）与小部件安装——需要用户的 Android 手机接入。

---

## 10. 下一步

环境就绪后，第一版 demo 的最小集：

- 服务端：FastAPI + SQLite + WebSocket，分级策略、ack 状态、未确认升级阶梯
- 测试面板：手动发 Critical / Warn / Info 三类消息，查看待确认列表
- Android：前台服务保持 WebSocket 长连接；Critical 常驻通知 + 循环响铃振动 + 「确认」按钮；桌面小部件显示待确认数

推送通道已定 WebSocket + 前台服务，消息来源已定测试面板手动触发（本次讨论确认）。
