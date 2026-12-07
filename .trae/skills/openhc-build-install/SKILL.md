---
name: openhc-build-install
description: Build, test, package, and adb-install OpenHC-4.4 on Windows. Use for compile, debug or release APK, unit tests, device install, or GraalVM jlink failures. Do not use for GitHub publishing.
---

# OpenHC-4.4 Build and Install

本技能只适用于当前仓库 `d:\DeveloperProject\ai-test\AI-CHAT\OpenHC-4.4` 与这台 Windows 开发机。所有命令在仓库根目录执行，使用 PowerShell 5。

## 固定环境

- Gradle wrapper：`.\gradlew.bat`，不要用系统 `gradle`。
- 构建 JDK：`D:\Java\jdk-17.0.21.1+2`（Temurin 17）。
- Android SDK：`D:\AndroidSDK`；adb：`D:\AndroidSDK\platform-tools\adb.exe`。
- 本机默认 `JAVA_HOME` 指向 GraalVM 17，它的 `jlink` 缺少 `jdk.internal.vm.ci`，AGP 的 `:app:compileDebugJavaWithJavac` 会在 `androidJdkImage` / `JdkImageTransform` 失败。**每次 Gradle 调用都显式传 `-Dorg.gradle.java.home`**，参数必须整体加引号，否则 PowerShell 会把 `=` 后的路径拆成任务名。

```powershell
.\gradlew.bat "-Dorg.gradle.java.home=D:\Java\jdk-17.0.21.1+2" :app:compileDebugKotlin --console=plain
```

不要通过修改执行策略、替换全局 JAVA_HOME 或升级 AGP 来绕过这个问题。若该 JDK 目录不存在，先查找其它标准 JDK 17（不是 GraalVM），不要退回 GraalVM 反复重试。

## 常用任务

把 `<JDK>` 视为上面的固定路径。长构建用阻塞执行，超时给足 600000ms。

```powershell
# 只验证 Kotlin（最快；platform 没有 Java 源时尤其可靠）
.\gradlew.bat "-Dorg.gradle.java.home=<JDK>" :app:compileDebugKotlin :platform:compileDebugKotlin --console=plain

# Debug APK（R8 不启用），产物同时复制到 dist\openhc-android4.4-<version>-debug.apk
.\gradlew.bat "-Dorg.gradle.java.home=<JDK>" :app:assembleDebug --console=plain

# Release APK：R8 + 资源收缩，按项目约定使用调试密钥签名，可覆盖安装旧版本
.\gradlew.bat "-Dorg.gradle.java.home=<JDK>" :app:assembleRelease --console=plain

# 单个测试类（app 模块现在可用标准 JDK 跑 javac）
.\gradlew.bat "-Dorg.gradle.java.home=<JDK>" :app:testDebugUnitTest --tests "io.github.gcbond.openhc.connection.DisplayPlanTest" --console=plain

# platform 全部单元测试
.\gradlew.bat "-Dorg.gradle.java.home=<JDK>" :platform:testDebugUnitTest --console=plain
```

验证构建成功要看 `BUILD SUCCESSFUL`，不能只看 Kotlin 编译没有报错。命令输出很长时用 `Select-Object -Last 20`，但必须保留失败段；若失败，先找 `What went wrong` 与首个 `e:`/`error:`。

## 安装到设备

1. 先列设备，不要假定序列号：

```powershell
& "D:\AndroidSDK\platform-tools\adb.exe" devices -l
```

2. 只有一台设备时直接用；多台或指定设备时给每条命令加 `-s <serial>`。
3. 安装 `dist` 里与版本匹配的 APK，`-r` 保留数据覆盖安装：

```powershell
$apk = "D:\DeveloperProject\ai-test\AI-CHAT\OpenHC-4.4\dist\openhc-android4.4-<version>-debug.apk"
& "D:\AndroidSDK\platform-tools\adb.exe" install -r $apk
```

成功标志是 `Success`。若设备列表为空：

- 让用户检查 USB 连接和「USB 调试」授权，不要反复重启 adb 超过两次。
- 之前开过 WiFi adb 时可尝试 `adb connect <设备IP>:5555`；IP 可能变化，且插拔 USB、切换 OTG 角色或重启 adbd 后会失效。连接被拒绝通常需要重新插电脑线执行 `adb tcpip 5555`。
- 测试有线投屏时设备 USB 口可能被手机/OTG 占用，优先协助用户改用 WiFi adb，或在测试结束后插回电脑线再读 logcat 缓冲区。

## 产物与版本

- 版本在 `app/build.gradle.kts` 的 `versionCode` / `versionName`；versionCode 规则为 `主版本×10000 + 次版本×100 + 补丁号`。
- APK 文件名由 `app/build.gradle.kts` 的归档逻辑决定：release 为 `openhc-android4.4-<version>.apk`，debug 带 `-debug` 后缀。安装前用 `Get-ChildItem dist\*.apk` 确认实际文件，不要凭记忆猜版本。
- 计算 SHA256（发布说明才需要）：

```powershell
(Get-FileHash $apk -Algorithm SHA256).Hash.ToLower()
```

## 边界

本技能只负责本地构建、测试、产物定位和安装。提交 commit、打 tag、推送 GitHub、创建 Release 或上传 APK 不属于本技能，除非用户另行明确要求。
