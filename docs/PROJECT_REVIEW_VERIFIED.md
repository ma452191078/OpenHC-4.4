# OpenHC 项目重新评审报告（实证复核版）

> 评审日期：2027-01-01  
> 评审分支：`main`  
> 评审基线：`3e0e5a89f27ce2fc03ba64a51de8d19d8617e760`（`release: 发布 0.1.4`）加当前未提交工作区修改  
> 源码版本：`versionName = "0.1.4"`、`versionCode = 104`；`minSdk = 18`、`targetSdk = 36`、`compileSdk = 36`  
> 构建环境：Temurin JDK 17.0.21.1（命令行 `-Dorg.gradle.java.home` 显式指定）  
> 综合评分：**70 / 100（评审基线时点；P0 门禁修复后待复评）**  
> 评审结论：**P0 质量门禁已在本地恢复，TCH‑01 与 FUN‑01（按项目方指定口径）也已在本地修复，`check` 全绿；尚未提交、未跑远端 CI 与真机回归，其余 P1 安全隐私项未修，仍不建议直接作为对外正式版发布**  
> 进度更新（2027-01-01）：已完成第 7 节阶段 1 的三项 P0 修复（BLK‑01、BLK‑02、BLK‑03），同时处理了 Windows 本地 `check` 的 desktop POSIX 测试前提，并顺带修复 `WifiDirectGroup` 在 API 18–20 上无版本守卫创建 `NetworkCallback` 的真实隐患。上述改动均在**本地工作区**（未提交 commit、未打包 APK、未推送远端 CI）。  
> 进度更新（2027-01-01，第二批）：完成 `TCH‑01` 触摸状态机修复与 `FUN‑01` Wi‑Fi 修复（**FUN‑01 按项目方指定口径改为：启动时若检测到车机 Wi‑Fi 开启则弹窗提醒用户、绝不自动关闭 Wi‑Fi**，替代原计划「移到无线建链阶段并自动恢复」的做法）。新增 `TouchTransitionReducer` 纯状态机（7 个组合测试）和会话级通道路由测试（5 个测试），`core:session` 138 个单测全过；新增 `WifiStartupReminderPolicyTest`（3 个测试），app Debug 235 个单测全过。Temurin JDK 17 下完整 `check` 实测 **BUILD SUCCESSFUL**，AnimalSniffer 全部通过，平台 Lint **0 错误、29 警告**、应用 Lint **0 错误、154 警告**（未新增警告）。**真机地图手势与热点连接提醒弹窗交互仍需实车验证。**  
> 说明：本报告所有结论均由本次源码核查与实际命令执行独立得出。与旧 `PROJECT_REVIEW.md` 冲突处，以本报告证据为准；旧 `NEXT_OPTIMIZATION_PLAN.md` 中与本报告冲突的整改项，按本报告第 7 节修正后执行。

---

## 1. 评审范围、边界与既定产品约束

### 1.1 工作区状态

当前评审的不是干净提交，而是 `3e0e5a8` 上叠加的一组未提交修改：

- `git status --short` 共 39 条记录：包括 `app` 主链路（`OpenHcApp`、`ConnectionController`、`MainActivity`、`HomeScreen`、`SettingsScreen`、`DiagnosticsUploader`、`HiCarMediaWatcher`、`DimTurnMapper` 等）、`platform`（`LocalHotspot`、`WifiDirectGroup`、`WifiStatus`、`VideoDecoder`、`AudioPlayer`、`Rfcomm*` 等）、`core:dmsdp`（`DmsdpSession`、`DmsdpOutput`、`ControlSessionTest`）与 `core:session`（`ReceiverSession`、`Layers`、`SessionOutput`）的修改。
- 未跟踪源码文件：`core/session/src/main/.../MotionEventParcel.kt` 与 `core/session/src/test/.../MotionEventParcelTest.kt`（DMSDP 触摸 `MotionEvent Parcel` 通道相关改动）。
- 未跟踪文档：`docs/HICAR-METADATA.md`、旧评审与旧计划文档。
- `local.properties`、`build/`、`dist/` 均已正确列入 `.gitignore`；`python tools/check_public_tree.py` 实测通过（公开代码树无凭据文件）。

### 1.2 构建 JDK 环境的实际状态

- 当前 shell 默认 `JAVA_HOME` 指向 `D:\Program Files\Java\graalvm-community-openjdk-17.0.9`（GraalVM 17），在该 JDK 下 AGP 的 jlink / javac 系统模块处理会失败（项目既有已知问题，非源码缺陷）。
- 根目录 `gradle.properties` 中的 Temurin 路径（`org.gradle.java.home=D:/.../toolchains/jdk17`）目前处于**注释关闭**状态。
- 本次全部 Gradle 验证均显式传入 `-Dorg.gradle.java.home=D:/DeveloperProject/ai-test/AI-CHAT/toolchains/jdk17`（实测为 Temurin 17.0.21.1）。
- **风险**：若直接双击或在终端裸跑 `gradlew.bat check`，会走 GraalVM 并产生环境性编译失败。建议将 Temurin 17 配置写入用户级 `~/.gradle/gradle.properties`（不入库），或固定终端 `JAVA_HOME`，不要把本机绝对路径取消注释提交到仓库根 `gradle.properties`。

### 1.3 评审限制

- 本次未连接真实车机（ECARX CS11、比亚迪等）、华为手机或仪表盘固件，未执行 Android 仪器测试、长稳路测和 Perfetto/帧时间采样。
- 文档及历史记录中的真机结果只作为背景资料，不计入本次独立验证通过项。
- 性能分只评价设计合理性、资源约束与可观测性，不等同于实机性能认证。

### 1.4 必须尊重的项目既定决策（避免把产品决策误判为配置错误）

重新评审后，以下事项属于**用户已明确拍板的工程/产品取舍**，不应照搬通用模板强改：

1. **Release 固定使用本机 debug.keystore（`CN=Android Debug`）签名**：目的是保证 v1+v2 签名和现有车机直接覆盖安装。这是有意决策，不是“误把 signingConfig 指到 debug”的配置笔误。本次实测两个包证书指纹一致。真正风险是 keystore 文件保管、跨机器一致性和公开分发信任边界（详见 `REL-01`），**绝不能直接换新密钥**。
2. **`minSdk = 18`（Android 4.3）是 0.1.4 的明确产品决策**：`CHANGELOG.md` 0.1.4 已写明“最低系统降到安卓 4.3（minSdk 18）”并列出对应兼容改造，代码中也存在大量显式 `SDK_INT` 守卫。真正欠账是 README 仍写 API 19、平台 86 个 `NewApi` 未按 API 18 契约收敛、4.3 真机回归覆盖不足，而不是“必须退回 API 19”。
3. **更新链路的证书降级策略有明确的 4.4 连通性背景**：4.4 原生 TLS 只有 CBC 套件，项目为此集成 BouncyCastle TLS 1.2，并采用“系统 CA + 内置根严格校验优先，失败降级为仅校验主机名，但强制 SHA256 + APK 签名比对”的策略。是否收紧应单独决策；这与**没有任何应用层完整性兜底**的诊断上传降级必须分开看待。
4. **`openhc-identity.json` 打进 APK assets 是离线连接参数的设计方式**：该文件含 `nearbyKeys`（`rootKey`、`constA`、`constB`）。本次实测 Release APK 的 `assets/openhc-identity.json` 确实存在。它的定位是“不进 git 仓库、随安装包分发”，因此**分发 APK 即分发这些协议连接参数**；这不属于代码泄露事故，但评估分发范围时必须知情。

---

## 2. 本次实际验证记录（非引用旧报告）

### 2.1 执行命令与结果汇总

| 验证项 | 实际执行内容 | 实测结果 |
|---|---|---|
| 完整质量门禁 | `gradlew.bat check --continue --console=plain`（Temurin 17） | **失败，精确为 3 组任务失败**：`:tools:desktop:compileKotlin`、`:core:dmsdp:animalsnifferMain`、`:platform:lintDebug` |
| 平台 Lint | `platform/build/reports/lint-results-debug.xml` + 实跑复核 | **87 错误、47 警告**。错误 = 86 `NewApi` + 1 `MissingPermission`；警告主要为 `InlinedApi` 33、`ObsoleteSdkInt` 6、`UseRequiresApi` 4、`WifiManagerPotentialLeak` 2 |
| 应用 Lint | `app/build/reports/lint-results-debug.xml` + 实跑复核 | **0 错误、154 警告**：121 `UnusedResources`、8 `TrustAllX509TrustManager`（主要来自 `bctls-jdk18on` jar 内类）、7 `ViewConstructor`、6 `UseKtx` 等 |
| 非桌面单元测试（强制重跑） | core 各模块 `test` + app/platform `testDebugUnitTest`、`testReleaseUnitTest`，带 `--rerun-tasks` | **共执行 1763 次测试，0 失败、0 错误、0 跳过**（明细见 2.2） |
| Debug / Release APK 构建 | `:app:packageDebug :app:packageRelease`（避免触发 `dist` 覆盖拷贝） | **均构建成功**；Release 通过 R8（`isMinifyEnabled = true`）、资源压缩（`isShrinkResources = true`）和 `lintVitalRelease` |
| APK 签名与体积 | build-tools 35.0.0 `apksigner verify --verbose --print-certs` | Debug、Release 均 **v1 = true、v2 = true**，单签名者，DN `C=US, O=Android, CN=Android Debug`，证书 SHA‑256 均为 `5f9630558dada0b0d9b07a5435d043235be260623bd09a91f2a63c3e396d951a`（RSA 2048） |
| APK 内容核查 | 解包检查 Release DEX 字符串与 assets（不打印密钥值） | Release DEX 中**实际包含** `QINIU_ACCESS_KEY` 和 `QINIU_SECRET_KEY` 值；`assets/` 中包含 `openhc-identity.json` |
| APK 体积 | 文件大小读取 | `app-debug.apk` = 6,815,952 字节（约 6.50 MiB，增量构建含 zip 填充可能虚高）；`app-release.apk` = 2,154,778 字节（**约 2.05 MiB**） |
| 代码与测试规模 | 源码行统计 | 主代码 `.kt/.java` 约 56,739 行，测试代码约 25,629 行；所有模块均无 `src/androidTest` 目录 |

### 2.2 单元测试真实口径

| 模块与变体 | 本次重跑测试数 | 失败/错误/跳过 |
|---|---:|---:|
| app `testDebugUnitTest` | 232 | 0 / 0 / 0 |
| app `testReleaseUnitTest` | 232 | 0 / 0 / 0 |
| platform `testDebugUnitTest` | 346 | 0 / 0 / 0 |
| platform `testReleaseUnitTest` | 341 | 0 / 0 / 0 |
| core JVM 六模块（common 62、nearby 108、auth 57、hisight 67、dmsdp 192、session 126） | 612 | 0 / 0 / 0 |
| **非桌面合计执行次数** | **1763** | **0 / 0 / 0** |

口径说明：

- 旧报告写的“1190 个测试”是“app/platform **Debug** 单测（232 + 346）+ core JVM（612）”的子集。`check` 还会额外跑 Release 变体的 573 个测试执行项（platform Release 比 Debug 少 5 个，差异套件为仅 Debug 执行的 `SyntheticH264Test`）。
- `core:session` 的 126 个测试包含新增的 `MotionEventParcelTest`，但该测试**只有 3 个用例**（`pointerIndexGoesIntoHighBits`、`encodesClassicParcelWithMillisecondTimestamps`、`upUsesZeroPressure`），只验证 Parcel 字节布局，**没有覆盖多指触摸状态转换**。
- **`:tools:desktop:test` 未计入且未执行**：因 `Main.kt` 编译失败被阻断。源码核查确认 `FileTrustStoreTest`（第 41–86 行）和 `VideoFileSinkTest`（第 47 行）直接调用 `Files.get/setPosixFilePermissions`，在 Windows 文件系统上必抛不支持异常。**这意味着在 Windows 本机修好桌面编译后再跑 `check`，大概率会冒出一组 POSIX 权限测试失败**；应以 Linux CI 的门禁结果为准，或为这两个测试加操作系统前提假设。

---

## 3. 评分模型与结果

采用五维各 20 分的加权评分 + 发布门禁分离模型。分数为基于当前工程证据的相对评估，发布门禁具有否决权。

| 维度 | 满分 | 得分 | 经核实的加分项 | 经核实的扣分项 |
|---|---:|---:|---|---|
| 结构与架构 | 20 | **17** | `core` / `platform` / `app` 分层清晰，协议核心纯 JVM 可测；`build.gradle` 模块化与依赖目录清晰 | 多职责大类偏多：`WirelessController` 1876 行、`VideoDecoder` 1524 行、`HomeScreen` 1399 行、`SettingsSections` 1248 行、`ReceiverSession` 1151 行、`ConnectionController` 1134 行 |
| 功能完整性 | 20 | **15** | 有线/无线、音视频、触摸、更新、诊断、DIM 媒体/导航链路在代码层面完整；`minSdk 18` 兼容改造已有大量版本守卫 | `Application.onCreate()` 无条件关 Wi‑Fi；多指 DMSDP 触摸状态转换与回退存在缺口；本轮无真机复测 |
| 逻辑与可靠性 | 20 | **14** | 非桌面 1763 次单测执行全部通过；协议重试、超时、背压、解码恢复与异常兜底设计较充分 | 完整 `check` 三组失败（编译回归、AnimalSniffer、Lint 87 错）；触摸状态拼接与通道切换有边界缺口；更新资产 digest 与签名预检逻辑不严谨 |
| 性能设计 | 20 | **13** | 有帧缓存上限、背压、自适应码率、解码器重建；Release 开启 R8 + 资源压缩后体积约 2.05 MiB | 日志泵逐行写文件并立即 `flush()` 且重复编码统计字节；无可复现性能基线、无长稳内存/音频 underrun 验证 |
| 工程专业性 | 20 | **11** | GitHub Actions 在 Ubuntu + Temurin 17 跑公开树检查和 `check assembleDebug`；云 AK/SK 不入 git；更新有 SHA256 + 签名检查；`apksigner` 确认 v1+v2 完整 | 完整 `check` 当前为红；本机默认 `JAVA_HOME` 为不可用的 GraalVM 且项目 `gradle.properties` 配置被注释；Qiniu 长期 AK/SK 实测打进 Release DEX；上传存在 TLS 宽松重试；原始日志在 API 18–22 落公共目录且未脱敏；README/TODO 仍写 0.0.7，`dist` 混入最高 0.2.0 的 APK |
| **合计** | **100** | **70** | **协议与工程基础扎实** | **不满足对外正式发布门禁** |

### 发布结论（区分使用场景）

- **对外正式发布 / 面向车主公开推送升级：不通过。** P0 门禁三组失败未清零，触摸状态机、Wi‑Fi 全局副作用、日志隐私与云凭据暴露问题未关闭，`dist` 目录还混有比当前源码版本号更高的历史 APK。
- **内部真机联调包：可有条件出包。** `:app:packageDebug` / `:app:packageRelease` 实测可以成功构建且签名满足覆盖安装；但若用于验证多指手势或长时间车主使用，需先明确当前触摸状态机缺陷与启动关 Wi‑Fi 的影响范围。

---

## 4. 缺陷清单总表（按实际情况重新定级与编号）

编号说明：将原 `LOG-001`（多指触摸）改名为 **`TCH-01`**，避免与“日志（Log）”混淆；门禁拆为三个可独立提交的项；云 TLS 风险按“上传”和“更新”拆开定性。

| 编号 | 等级 | 缺陷 | 对应旧编号 | 状态 |
|---|---|---|---|---|
| BLK-01 | P0 | 桌面工具编译回归：`SessionEvent.NavigationFocus` 未在穷尽 `when` 中处理 | BLK-001（子项） | ✅ **已完成**（本地工作区已修复 + 2 个回归测试通过，未提交） |
| BLK-02 | P0 | `HardwareManagementReply.Outcome` data class 触发 `Boolean.hashCode(boolean)`，API 19 签名校验失败 | BLK-001（子项） | ✅ **已完成**（本地工作区已修复 + 3 个契约/协议测试通过，AnimalSniffer 通过，未提交） |
| BLK-03 | P0 | `platform` Lint 87 错误（86 `NewApi` + 1 `MissingPermission`），阻塞完整 `check` | BLK-001（子项） | ✅ **已完成**（平台 Lint 0 错误、29 警告，完整 `check` 本地全绿；警告治理归 MNT-01，未提交） |
| TCH-01 | P1 | 多指触摸快照转换逻辑不完整，且存在手势中途静默切换通道/回退状态残留缺口 | LOG-001 | ✅ **已完成**（本地工作区已修复 + 12 个状态机/通道路由测试通过，未提交；真机手势验证待做） |
| FUN-01 | P1 | `Application.onCreate()` 无条件关闭整机 Wi‑Fi，副作用超出无线建链范围 | FUN-001 | ✅ **已完成**（按项目方指定口径：已彻底移除启动关 Wi‑Fi，改为开启时弹窗提醒用户手动关闭，未提交；真机弹窗验证待做） |
| SEC-01 | P1 | 原始日志未脱敏且在 API 18–22 写入公共 Download；导出脱敏仅遮 MAC，业务敏感字段入库并随上传/导出扩散 | SEC-001 | 待修复 |
| SEC-02 | P1 | 七牛长期 AK/SK 经 `BuildConfig` 打进 APK（实测 DEX 可提取），且诊断上传启用证书失败宽松重试 | SEC-002（上传部分） | 待修复 |
| UPD-01 | P2 | 更新资产 digest 匹配顺序错误（仅在正文无 SHA256 时触发）；签名预检用 `any` 而非完整集合 | UPD-001 | 待修复 |
| CMP-01 | P2 | `minSdk = 18` 产品契约未闭环：README 写 API 19、86 个 `NewApi` 未清零、AnimalSniffer 签名基线与 4.3 声明的关系未说明 | CMP-001 | ✅ **已完成（静态契约层，本地工作区）**：`minSdk = 18`、README/注释已统一为 Android 4.3 起，`NewApi` 已清零，AnimalSniffer 已切到 API 18 签名并全过；Android 4.3 实机运行验证归入阶段 4 真机矩阵待做 |
| REL-01 | P2 | Release 固定本机 debug.keystore：满足覆盖安装，但密钥保管、跨机一致性与 CI Release 签名未闭环 | REL-001（重新定性） | 需保管与流程治理（**不换钥**） |
| UPD-02 | P2 | 更新链路在严格证书链失败时可降级为仅校验主机名（保留 SHA256 + 签名兜底） | SEC-002（更新部分） | 产品策略确认项 |
| MNT-01 | P2 | 多个千行大类职责过重；日志逐行写盘立即 flush；Lint 警告量大（含 121 个未使用资源） | MNT-001（修正数据） | **部分完成（本地工作区）**：日志批量缓冲写盘与 Lint 警告治理**已完成**（121 个未用资源清零；平台 47→1 警/0 错，app 154→26 警/0 错）；大类已分两批抽离 7 个纯职责组件并配特征单测，但 `WirelessController` 等主类主体仍过千行，剩余拆分留待后续迭代 |
| QLT-01 | P2 | 无 `androidTest`、无性能与长稳基线；触摸状态机测试原缺失（现已补齐）；`:tools:desktop:test` POSIX 测试不具备 Windows 可移植性 | QLT-001（补充） | **部分完成**：触摸状态机/路由测试与 POSIX 文件系统 `assumeTrue` 前提已完成；`androidTest`、真机矩阵与性能基线仍待补齐 |
| DOC-01 | P2 | 版本与交付目录严重不一致：README/TODO 写 `0.0.7`，源码为 `0.1.4`，`dist` 保留 `0.0.1`～`0.2.0` 大量混批 APK | DOC-001 | **部分完成**：`dist` 已于 2027‑01‑02 清空（全部 43 项含 42 个 APK + 1 个日志目录，共约 227 MB，完整移存到项目外归档目录 `D:\DeveloperProject\ai-test\AI-CHAT\dist-archive-20270102-000522`，未直接删除可找回）；README/TODO 的 `0.0.7` 字样仍待更新 |

---

## 5. 重点缺陷证据与技术分析

### 5.1 BLK-01：桌面工具编译回归（P0）— ✅ 已完成（本地工作区，2027-01-01）

- **修复记录**：`Main.kt` 为 `SessionEvent.NavigationFocus` 增加显式分支（桌面无仪表卡片，仅记录模块号、焦点状态与是否 `HICAR_STOP`，不落正文 JSON 以防泄露导航应用包名）；`onEvent` 改为 `internal` 以便测试调用。新增 `DesktopEventDispatchTest`（2 个用例）验证新事件及原有控制/媒体事件分发。
- **位置（修复前）**：`tools/desktop/src/main/kotlin/io/github/gcbond/openhc/tools/desktop/Main.kt:175-218`（`when` 起始在第 176 行）。
- **实测编译错误**：`'when' expression must be exhaustive. Add the 'is NavigationFocus' branch or an 'else' branch.`
- **准确类型**：`onEvent(event: SessionEvent)` 处理的是 **`SessionEvent.NavigationFocus`**（`core/session/.../SessionOutput.kt:233`），不是 `DmsdpOutput.NavigationFocus`。`DmsdpEvent.NavigationFocus` 已在 `ReceiverSession.kt:773-774` 转换为 `SessionEvent.NavigationFocus`，app 侧 `ConnectionController.kt:707` 和 `WirelessController.kt:1445` 已处理（用于 503 `HICAR_STOP` 清除仪表导航卡片）。
- **业务建议**：桌面接收端没有仪表盘 DIM 卡片，合理的产品行为是显式记录一条导航焦点日志（或明确识别 `HICAR_STOP` 记日志），不要写无说明的 `else -> Unit` 吞掉未来所有新增事件。

### 5.2 BLK-02：DMSDP AnimalSniffer 兼容错误（P0）— ✅ 已完成（本地工作区，2027-01-01）

- **修复记录**：`Outcome` 改为普通类，显式实现 `equals`/`hashCode`/`toString`，哈希值用 `if (recognized) 1231 else 1237`（与原 data class 哈希值一致，不再生成 `Boolean.hashCode(boolean)` 调用），相等性语义与原实现完全一致。新增 `HardwareManagementReplyTest`（3 个用例：相等/哈希契约、cmdId 1/2 单次回复与去重、未知/异常报文不识别）。`:core:dmsdp:animalsnifferMain` 与 `:core:dmsdp:test` 均通过。
- **位置（修复前）**：`core/dmsdp/src/main/kotlin/io/github/gcbond/openhc/core/dmsdp/HardwareManagementReply.kt:30`：`data class Outcome(val reply: Pair<String, ByteArray>?, val recognized: Boolean)`。
- **实测报告**：`core/dmsdp/build/reports/animalsniffer/main.text` 内容为 `Undefined reference: int Boolean.hashCode(boolean)`。
- **原因**：Kotlin data class 自动生成的 `hashCode()` 对 `Boolean` 属性调用了静态方法 `java.lang.Boolean.hashCode(boolean)`（该方法在 Android 高版本 API 才加入，不在 API 19 签名中）。
- **注意**：不要改成破坏 `equals`/`hashCode` 契约的写法。若仍想保留值对象语义，可显式实现 `hashCode()` 用 `if (recognized) 1 else 0` 或 `java.lang.Boolean.valueOf(recognized).hashCode()`（需编译验证不生成该静态调用），或让 `recognized` 用 Int 状态表示，并补相等性/哈希一致性单测。另外当前根 `build.gradle.kts:30-38` 用的是 **API 19** 签名，若坚持 `minSdk 18`，需评估是否补充 API 18 签名检查。

### 5.3 BLK-03：平台 Lint 87 错误（P0）— ✅ 已完成（本地工作区，2027-01-01）

- **修复记录**（平台 Lint 从 87 错/47 警降至 **0 错/29 警**，未建 baseline、未加全局 suppress）：
  - `gradle/libs.versions.toml` 与 `platform/build.gradle.kts` 增加 `compileOnly(libs.androidx.annotation)`（`1.6.0`），仅用于 `@RequiresApi` 契约声明，不进 APK 运行时。
  - 在原有隔离边界上补 `@RequiresApi` 并让 Lint 校验调用链：`TunInterface` 类及 `VpnTunnel.openModernTun`（21+）、`WiredVpnService.configureModern`（21+）、`MediaKeySession.ModernSession`（21+）、`AudioUsage.trackAttributes`/`attributes`（21+）、`VideoDecoder.CodecCallback`（23+，`by lazy` 内补显式 `SDK_INT >= M` 守卫）。其中 `TunInterface` 上 `@TargetApi` 无法覆盖 `catch (ErrnoException)`（方法校验阶段即解析异常类型），改用类级 `@RequiresApi(21)` 后全部消除。
  - **顺带修复真实 API 18–20 崩溃隐患**：`WifiDirectGroup.holdCellular` 原无版本判断直接创建 `NetworkCallback`（API 21 类），现拆入内部类 `CellularHold`（类标 `@RequiresApi(21)`），仅在 `SDK_INT >= LOLLIPOP` 分支实例化，`releaseCellular` 的 `close()` 亦加版本守卫。
  - `RfcommServer.openServer` 的 `MissingPermission` 采用局部带注释的 `@SuppressLint("MissingPermission")`（调用方经 `WirelessPermissions` 校验运行时权限，方法内已 catch `SecurityException`）。
  - Windows 本地 `check` 前提：`FileTrustStoreTest` 与 `VideoFileSinkTest.writesFramesAndCounts` 的 POSIX 权限断言加文件系统 `assumeTrue`，Windows 跳过 5 个用例，Linux CI 仍全量执行。
- **剩余边界**：MNT‑01 治理后 `platform` 仅剩 1 个非阻断警告（`PrivateApi` 热点反射）、`app` 剩 26 个警告（详见 5.11）；远端 CI 需推送后再确认，Release 打包本轮未跑。
- **分布核实（修复前）**：
  - `TunInterface.kt`：33 个 `NewApi`
  - `AudioUsage.kt`：20 个 `NewApi`
  - `MediaKeySession.kt`：15 个 `NewApi`
  - `WifiDirectGroup.kt`：9 个 `NewApi`
  - `VideoDecoder.kt`：6 个 `NewApi`
  - `WiredVpnService.kt`：3 个 `NewApi`
  - `RfcommServer.kt:128`：1 个 `MissingPermission`（`listenUsingInsecureRfcommWithServiceRecord` 需要 `BLUETOOTH_CONNECT`）
- **实际风险判断**：
  - 当前 `minSdk = 18`，因此 Lint 报 `NewApi`（提示 `current min is 18`）是在检验 **Android 4.3** 兼容承诺，不是 API 19 下的误报。抽查 `AudioUsage.kt:45-49` 直接使用 API 21 的 `AudioAttributes.Builder`，说明该文件内部调用点未向 Lint 证明外层有版本隔离。逐项确认“已有外层版本判断”还是“缺少 API 18 legacy 分支”非常重要。
  - `RfcommServer.kt:128` 下方 **129–131 行已经 catch 了 `SecurityException`** 并给出友好失败回调（“没有蓝牙权限（安卓 12 起要「附近的设备」权限）”），app 侧也有 `WirelessPermissions` 与 `ContextCompat.checkSelfPermission` 权限链。因此这 1 个 `MissingPermission` 属于可在核实权限调用链后**局部、带注释理由抑制或加注解声明**的误报，不是必然崩溃。
- **整改纪律**：禁用全局 Lint baseline、禁用无差别模块级 `@SuppressLint("NewApi")`，通过 `@RequiresApi(21)` 类型隔离或补充 API 18 分支让 Lint 静态可证。

### 5.4 TCH-01：多指触摸转换与通道回退缺口（P1）— ✅ 已完成（本地工作区，2027-01-01）

- **修复记录**：
  - 新增纯状态机 [TouchTransitionReducer.kt](file:///d:/DeveloperProject/ai-test/AI-CHAT/OpenHC-4.4/core/session/src/main/kotlin/io/github/gcbond/openhc/core/session/TouchTransitionReducer.kt)：统一处理多增、多删、同时增删（先补 `POINTER_DOWN` 再补 `POINTER_UP`，杜绝完全换指时出现 POINTER_UP 后 0 触点的非法中间态）、结构变化后的最终 `MOVE`、最后 1 指 `UP` 以及孤立 `UP` 忽略。
  - 修复 [MotionEventParcel.kt](file:///d:/DeveloperProject/ai-test/AI-CHAT/OpenHC-4.4/core/session/src/main/kotlin/io/github/gcbond/openhc/core/session/MotionEventParcel.kt)：`POINTER_UP` 的 pressure/size 只对 `actionIndex` 处正抬起的手指清零（原实现先未掩高 8 位索引导致比较失效，且原逻辑会清零全部触点）。
  - [ReceiverSession.kt](file:///d:/DeveloperProject/ai-test/AI-CHAT/OpenHC-4.4/core/session/src/main/kotlin/io/github/gcbond/openhc/core/session/ReceiverSession.kt) 通道锁定与回退：`DOWN` 时选定 `touchChannel`，加密状态中途变化不再静默切 UIBC；DMSDP 在 `DOWN` 阶段失败则清理状态后从干净起点回退 UIBC；DMSDP 在 `MOVE/UP` 中途失败时只做尽力抬起并丢弃本组剩余事件，**不向未收到 DOWN 的 UIBC 编码器回放孤立 MOVE/UP**；会话 `finish()` 在 `ended = true` 前尽力发送 DMSDP 触点释放并清空本地状态。
  - `Motion` 改为普通类并显式实现 `hashCode()`（`31 * action + ...`），避免 data class 生成 API 24 才有的 `Integer.hashCode(int)` 触发 AnimalSniffer 违规（本轮实测被 AnimalSniffer 拦截并已修正）。
  - **测试**：新增 `TouchTransitionReducerTest`（7 个用例，逐动作回放校验）与 `ReceiverSessionTouchTest`（5 个用例，驱动真实 `ReceiverSession` 验证通道锁定、DOWN 失败回退 UIBC、中途失败不回放 UIBC 且下一手势恢复、断连释放触点、UIBC 快照路径）。`core:session` 共 **138 个测试全通过**，AnimalSniffer 通过。
  - **未关闭的验证项**：地图双指缩放/旋转、三指交替、断线时多指按下等需实车验收。
- **位置（修复前）**：`core/session/src/main/kotlin/io/github/gcbond/openhc/core/session/ReceiverSession.kt:445-488`（分发与回退）、`494-547`（`sendDmsdpTouch`）。
- **经代码逐行确认的问题**：
  1. **同帧多个新增触点丢失**（506–510 行）：`added` 非空时只对 `added.first()` 计算一次 index 并加入一个 `ACTION_POINTER_DOWN`，其余新增触点没有对应 DOWN。
  2. **同时增删触点拼接集合不一致**（509 行 vs 513–518 行）：新增事件使用当前全集 `touch.points`，移除事件使用 `prev` / 递减后的 `remaining`，在同一事件流里前后指针列表不同，会产生不合法 action index 或坐标错位。
  3. **新增触点分支漏发最终 MOVE**（520–524 行）：`else if (touch.points.isNotEmpty() && added.isEmpty())` 导致只要本帧有新增触点，就不补最终 `MOVE`，当前快照位置未完整应用。
  4. **DMSDP 失败回退 UIBC 的状态断层**（466–475 行）：catch 中直接 `touchPoints = emptyList()` 并立即用 UIBC 发送当前 `input`。若此前 DOWN 已通过 DMSDP 发给手机，手机端保留着已按下触点，车机侧却清空状态改走 UIBC，容易出现触点残留或后续 UP 错位；日志写着“本次手势回退 UIBC”，但下一事件 `touchViaDmsdp` 已是 null，实际后续手势也全走 UIBC。
  5. **本次复核新发现——加密状态中途变化会静默切通道**（447–455、477–479 行）：MOVE 分支 `useDmsdp = touchViaDmsdp == true && layer != null && layer.isEncrypted`。若 `layer` 变为 null 或 `isEncrypted` 中途变 false，`useDmsdp` 为 false 后代码**直接落到 479 行 UIBC 发送**，既不清 `touchViaDmsdp` 也不清 `touchPoints`，直接违反项目“单次手势 DOWN/MOVE/UP 必须固定同一通道”的硬约束。
- **测试缺口**：现有 `MotionEventParcelTest` 仅 3 个字节布局测试，无状态机测试。
- **整改方向**：提取纯函数/纯状态机 `TouchTransitionReducer(prevPoints, currentTouch)`，输出有序 `(action, actionIndex, snapshotPoints)` 序列；统一生命周期内的 pointer id 与列表 index 映射；规定手势开始后锁定通道（`touchViaDmsdp` 一经决定不因 `isEncrypted` 中途抖动切换，失败回退必须先清理远端/本地触点或等本手势结束后切换）。需补 0→1→2→3→…→0、同帧多增、同帧多删、同时增删、非首指移动、DMSDP 中途失败、会话断开清理等组合测试，并做地图双指缩放/旋转真机回归。

### 5.5 FUN-01：启动时无条件关闭整机 Wi‑Fi（P1）— ✅ 已完成（按项目方指定口径，本地工作区，2027-01-01）

- **项目方决策说明**：不采用原计划「移到无线建链阶段自动关闭并恢复」的方案，而是：**启动时检查车机 Wi‑Fi 是否开启，若开启则弹窗提醒用户「开启 Wi‑Fi 会造成（无线）连接失败」，绝不自动关闭 Wi‑Fi**。
- **修复记录**：
  - 从 [OpenHcApp.kt](file:///d:/DeveloperProject/ai-test/AI-CHAT/OpenHC-4.4/app/src/main/kotlin/io/github/gcbond/openhc/OpenHcApp.kt) 删除 `turnOffWifiIfEnabled()` 调用和方法实现（`OpenHcApp` 中已无任何 `setWifiEnabled` 调用），启动不再修改全局网络状态。
  - 新增 [WifiStartupReminder.kt](file:///d:/DeveloperProject/ai-test/AI-CHAT/OpenHC-4.4/app/src/main/kotlin/io/github/gcbond/openhc/startup/WifiStartupReminder.kt)（通过 `ActivityLifecycleCallbacks` 在首个前台 Activity 恢复时检查）：Wi‑Fi 开启时弹出 `AlertDialog` 说明单射频车机开着 Wi‑Fi 可能导致无线热点/连接失败，提供「知道了」和「去 Wi‑Fi 设置」按钮；每个进程冷启动最多弹一次，Wi‑Fi 关闭时不弹。`WifiManager` 用 `applicationContext` 获取，避免 API 24 以下 `WifiManagerLeak`（app Lint 实测 0 错误、154 警告，未新增警告）。
  - 口径说明：有线连接启动时只要车机 Wi‑Fi 开着也会弹一次该提示（弹窗文案已写明「如果使用有线连接，可直接忽略」）。
  - **测试**：`WifiStartupReminderPolicyTest`（3 个用例）通过；app Debug 共 **235 个测试全通过**。
  - **未关闭的验证项**：实车弹窗显示、点击跳系统 Wi‑Fi 设置及手动关闭后的交互需真机确认。
- **位置（修复前）**：`app/src/main/kotlin/io/github/gcbond/openhc/OpenHcApp.kt:73-74`（调用）、`94-104`（`turnOffWifiIfEnabled` 实现）。
- **确认行为**：任何进程启动（有线模式、设置页、开机自启等）只要 `wifi.isWifiEnabled` 为 true 就调用 `wifi.setWifiEnabled(false)`，不区分连接方式，不记录原状态，也不做恢复。
- **实际业务背景**：单射频车机自身 Wi‑Fi 已连网时开热点会失败（拿不到地址），因此“无线建链前确保 Wi‑Fi 关闭”有现实必要性。问题不在“关 Wi‑Fi”本身，而在**时机放在 Application 启动**且**无恢复边界**。
- **补充技术事实**：Android 10（API 29）起普通应用调用 `setWifiEnabled` 对非设备所有者一律返回 false，这不是“缺某个运行时权限”能解决的，旧车机（API 18–22）反而是该 API 仍能生效的主要场景。
- **整改方向**：从 `OpenHcApp.onCreate()` 移除；移到无线热点建链状态机中“准备开启热点前”的明确阶段，只执行一次；记录操作前开关状态与本次是否由本应用关闭，定义成功/失败/取消/超时/进程重启恢复策略（注意：热点仍开启期间不能提前把 Wi‑Fi 开回去导致单射频冲突）；API 29+ 无法直接关闭时给出明确 UI 引导或回退到热点可用性检测，不静默假设已关。

### 5.6 SEC-01：诊断日志脱敏、存储位置与授权边界（P1）

本次核查推翻了旧报告的部分引用，但确认了比旧报告描述更具体的存储与脱敏缺口：

1. **原始日志落盘不脱敏，脱敏只在导出/上传时做且仅遮 MAC**：
   - `LogRecorder.write()`（`LogRecorder.kt:227-239`）把 logcat 读到的原始行原样写入文件。
   - `DiagnosticsExport.copy()`（`DiagnosticsExport.kt:110-117`）在导出或生成上传 gzip 时逐行调 `DiagnosticsReport.redact(line)`。
   - `DiagnosticsReport.redact()`（`DiagnosticsReport.kt:28-35`）的正则只匹配冒号分隔的 MAC 地址并保留首尾，不处理 IP、SSID、设备序列号、token 或业务文本。
2. **核心目标系统（API 18–22）持续把未脱敏原始日志写入公共下载目录**：
   - `LogRecorder.downloadsFolder()`（`LogRecorder.kt:88-96`）判断条件是 `SDK_INT < Build.VERSION_CODES.M`（即 **API 23 以下**，含 Android 4.3 API 18、4.4 API 19、5.0/5.1 API 21–22）就返回 `Environment.getExternalStoragePublicDirectory(DIRECTORY_DOWNLOADS)/OpenHC`。
   - `LogRecorder.logFolder()`（第 99–104 行）优先使用该公共目录。这意味着主力车机（如 API 19 CS11、API 22 MX4）的**未脱敏完整 logcat 落盘文件**位于公共 `Download/OpenHC`，其他有存储权限的应用可读取。
3. **`DiagnosticsExport` 的注释与实现自相矛盾**：
   - 类注释（第 31–32 行）称“更早的系统写公共下载目录要存储权限，所以存进本应用的外部目录”。
   - 但 `saveToAppFolder()`（第 82–91 行）在 API 23 以下同样调用 `LogRecorder.downloadsFolder()` 优先写公共 `Download/OpenHC`，导致带存储权限的旧系统上导出文件也落在公共目录，而不是注释承诺的应用目录。同时 `DiagnosticsExport` 在 API 23–28 走 `app.getExternalFilesDir`（第 85 行），在 API 29+ 走 MediaStore 公共下载目录（第 50、59 行），行为分了三档但注释未写清。
4. **业务敏感内容确实进入日志**（`HiCarMediaWatcher.kt` 实测行号）：
   - 第 82 行：打印解析后的歌名、歌手、专辑、时长与播放状态（并非旧报告说的“记录完整媒体 JSON”，但属于个人媒体行为数据）。
   - 第 122–128 行：打印路名 `streetName`、下一动作距离、全程距离、剩余时间。
   - 第 110 行：导航解析失败时打印原始报文 `text.take(300)`；第 60–64、140、143 行：打印能力 JSON 或 503 导航焦点原文（分别截断 300/200 字符）。
   - 桌面工具 `Main.kt:209-212` 也会原样打印媒体、导航、消息元数据 JSON。
5. **授权与 UI 提示的实际情况**：
   - 上传和导出**都是用户在设置页手动点击按钮触发**（`SettingsSections.kt:1125、1148、1193-1212`），不存在后台自动上传。但点击上传后**立即执行，无二次确认弹窗**，UI 上只有一行提示文案。
   - `strings_diagnostics.xml:6、12` 的文案宣称“不含连接密钥和 WiFi 密码，地址只保留首尾”“一键传给开发者（与导出相同的脱敏规则）”。本次未在已查日志路径发现打印 Wi‑Fi 密码，但“地址只保留首尾”的表述没有提示用户报告还包含**歌曲名、歌手、路名等行程与媒体隐私**，且原始本地日志文件并未享受这一脱敏。

**整改建议（务实版）**：
- 日志统一写应用私有/应用专属目录（`getExternalFilesDir` 或内部 `filesDir`），去掉 `downloadsFolder()` 在 `LogRecorder` 常驻记录中的优先权，修正 `DiagnosticsExport` 注释与目录选择逻辑的一致性。
- 把敏感策略移到**写文件前**（或在导出与落盘共用同一过滤管道），除 MAC 外覆盖 IPv4/IPv6、热点 SSID/口令样式、设备唯一标识与常见 token 键值。
- 默认不记录媒体歌名/歌手/专辑和路名原文（改为长度/内容哈希，或仅在 Debug 包记录；如车主需要媒体排障可设临时开关）。
- 上传按钮点击后弹一次确认框，明示“将上传最近运行日志（含设备型号、系统日志片段，已做脱敏处理）”，车主确认后再上传。

### 5.7 SEC-02：云长期凭据入 APK 与上传 TLS 宽松重试（P1）

- **凭据来源与实测暴露**：
  - 源码中没有硬编码 AK/SK，而是 `app/build.gradle.kts:58-77` 从 `local.properties` 读入并生成 `BuildConfig` 字段；`local.properties` 不入 git，`check_public_tree.py` 通过。
  - 但本机 `local.properties` 已配置 `openhc.qiniu.*` 四项，本次构建的 **Release APK DEX 中实测包含 AK 与 SK 明文字符串**。任何拿到 APK 的人都可以反编译提取。
  - `DiagnosticsUploader.kt:112-121` 生成的单次上传 token 确实限制了 `scope = bucket:key` 和 1 小时 `deadline`（但没有在 policy 中设置 `fsizeLimit`，只在本地 `MAX_BODY_BYTES` 检查）。**然而持有提取出的 SK 的人可以自行签发任意 policy**（任意 key、任意有效期、不限大小），单 token 限制对攻击者无效。若该 AK/SK 是七牛主账号或拥有多 bucket 权限的主密钥，影响面会扩大到整个账号存储。
- **上传 TLS 宽松重试**：
  - `DiagnosticsUploader.formUpload()`（`DiagnosticsUploader.kt:133-140`）：第一次 `lenient = false` 失败且 `CarHttps.isTlsProblem(e)` 为 true 时，第二次用 `lenient = true` 重传。
  - `CarHttps.kt:70-72、161-168` 的 `TrustAllManager` 不校验证书链，但 `HttpsURLConnection` 默认仍校验主机名（注释与代码一致），所以风险定性是“可接受任意证书链（防不住自签证书链伪造，但受主机名限制）”，而非完全无校验。
  - 代码注释“报告不含密钥，拦不到什么要紧东西”（`DiagnosticsUploader.kt:131`）判断不周：报告里有个人媒体/位置相关信息，且 **multipart 请求头里携带了刚签发的上传 token**，中间人可直接截获该 token 在有效期内重放上传覆盖同名文件。

**整改建议（按投入产出排序）**：
1. 立即确认当前七牛 AK/SK 是否为**仅绑定该收件 bucket、仅允许上传（无读取/删除/管理权限）的受限子账号密钥**；若为主账号密钥，**立即在七牛后台禁用并轮换**。
2. 中期改为服务端（或云函数）签发短期上传 token，客户端不再放 SK。若短期必须保留本地签名作为过渡，至少在 policy 中加 `fsizeLimit`（如 40 MB）和 `insertOnly: 1`（防覆盖同取件码文件），并删除 `formUpload` 的 `lenient = true` 自动重试（上传失败就明确报错，让车主改用本地导出）。
3. 更新链路的 TLS 策略（`UPD-02`）单独评估：它已有 SHA256 + APK 签名双重兜底，与上传风险等级不同，不要在上传改造中顺手一刀切改死更新导致 4.4 老车机无法检查更新。

### 5.8 UPD-01 与 UPD-02：更新链路两项边界问题

- **资产 digest 选择（UPD-01，P2）**：
  - 正确位置：`UpdateManager.kt:238-255`（不在 `UpdateModels.kt`）。第 239 行先从发行说明 `body` 解析 `sha256:`；仅当 `sha == null` 时，第 247–250 行在 `assets` 循环里取**第一个带 `digest` 的资产**，第 251 行才判断 `asset.name == UpdateVersions.assetName(version)`。
  - 触发条件：当 Release 正文按约定写了 SHA256 时不会触发该 bug（项目发布约定正是“正文写一行 SHA256”），因此属于**正文漏写/格式不符时的兜底路径缺陷**。修复方式：先找到名称匹配的 APK asset，再读它自己的 `digest`；多 APK、缺 digest 或格式非法时明确报错。
- **签名预检 `any`（UPD-01 子项，P2）**：
  - 位置：`UpdateManager.kt:371`：`archiveDigests.any { it in installedDigests }`（`signerDigests` 在 381–393 行）。
  - 影响：多签名包只要有一个证书相同就提示一致。最终安装仍由 Android PackageManager 强制校验签名匹配，不会因此安装上不同签名的 APK，故属于预检结论不准（误放行的包最终会被安装器拒绝并报安装失败），定 P2 合适。改为 `archiveDigests == installedDigests`（非空集合相等）并补签名子集/超集测试即可。
- **更新 TLS 降级（UPD-02，策略确认项）**：`CarHttps` 在 `lenient = true` 时信任任意证书但保留主机名校验，更新下载后强制校验 SHA256 和 APK 签名。该策略与之前“4.4 老车机证书库不全不能导致更新完全失效”的产品决策一致，建议在报告中作为**已知并接受的风险**记录，除非后续决定改用固定 CA/私钥钉扎替代降级。

### 5.9 REL-01：Release 签名与可重现构建（P2，不换密钥）

- **事实**：
  - `app/build.gradle.kts:13-21、86-95` 已经写好从环境变量 `OPENHC_SIGNING` 或 `local.properties` 的 `openhc.signing` 读取独立 release 签名配置的代码。
  - 但第 108–110 行按项目要求强制 `signingConfig = signingConfigs.getByName("debug")`，使前面的 `release` signingConfig 成为未使用代码。
  - 本次实测 Release APK 使用 `CN=Android Debug` 证书签名，v1+v2 均为 true，证书 SHA‑256 为 `5f9630558dada0b0d9b07a5435d043235be260623bd09a91f2a63c3e396d951a`，与 Debug 包相同，可直接覆盖安装现有版本。
- **实际风险**：
  1. 换一台机器或重装系统导致 `~/.android/debug.keystore` 重新生成，新包签名就会变化，车机无法覆盖安装（代码注释已自知）。若原 keystore 丢失，用户只能卸载重装，丢失配对记录和设置。
  2. debug keystore 默认密码通常是公开常见的 `android`，安全性完全依赖 keystore 文件本身的保密；若只在自己车机上小范围使用属于可接受取舍，若作为公开分发应用则不达行业发布规范。
  3. CI 若按旧计划加入 `assembleRelease`，在没有配置 debug keystore 一致性的 Ubuntu runner 上会用 **CI 机器自动生成的另一把 debug 密钥**签名（或按未配置情况产出不同指纹），不能用于给现有车机覆盖升级。
- **整改建议（不破坏现有升级链）**：**不要换新密钥**。找到本机当前实际使用的 debug.keystore（记录其位置并做离线安全备份），在发布清单中固定记录上述证书 SHA‑256 指纹，并在构建/发布脚本里加一步“APK 证书指纹必须等于基准指纹”的检查。`signingConfigs` 中那段未被引用的 `release` 死配置要么删掉保持整洁，要么真正接入同一受控 keystore。CI 若跑 `assembleRelease` 仅作为“可编译性检查”，产物不对外分发。

### 5.10 CMP-01：`minSdk = 18` 契约闭环（P2）— ✅ 已完成（静态契约层，本地工作区，2027-01-01）

- **修复记录**（统一按最低支持 Android 4.3 / API 18）：
  - `gradle/libs.versions.toml`：`minSdk = "18"` 不变；`app` 与 `platform` 的 `minSdk` 均引用该值。AnimalSniffer 签名从 `android-api-level-19:4.4.2_r4` 切换为 **`android-api-level-18:4.3.1_r3`**（`androidApi18Signature` / `libs.android.api18.signature`），并在根 `build.gradle.kts` 注释说明分工：JDK 接口兼容性由 AnimalSniffer API 18 签名强制检查，Android SDK 接口兼容性由 platform/app 的 Lint `NewApi`（`min = 18`）强制检查。
  - `README.md` 最低版本声明改为「最低支持 Android 4.3（API 18），主力适配/测试目标为 Android 4.4（如吉利 CS11）」，安装包命名规则 `openhc-android4.4-<版本>.apk` 保持不变。
  - `app/build.gradle.kts` 中“androidx.core 支持 minSdk 19”的旧注释更正为 `coreKtx 1.12.0（minSdk 14 世代）兼容最低 API 18`；`HardwareManagementReply.kt` 注释同步为「在 Android 4.3/4.4（API 18/19）上均不存在」。
  - `CHANGELOG.md` 顶部新增 `## 未发布` 段，记录最低版本统一 API 18、AnimalSniffer API 18 签名及近期 P0/触摸/Wi‑Fi 变更（0.1.4 历史段落保留当时原记录）。
  - **验证**：Temurin JDK 17 下完整 `check` **BUILD SUCCESSFUL**——下载 API 18 签名后全部 6 个 `core` 模块的 `animalsnifferMain` 零违规，平台与 app Lint 均 0 错误，全部 JVM 测试通过。AnimalSniffer API 18 签名覆盖了纯核心 JDK 调用面，`platform`/`app` 的 API 18 限制由 Lint `NewApi` 强制保证。
  - **边界（仍需真机）**：API 18 签名 + Lint 属于静态证明，不能替代 Android 4.3 实机/模拟器的类加载、Dalvik 校验与运行时回归（归入第 7 节阶段 4 真机矩阵）。
- **原始记录（修复前）**：当前 `gradle/libs.versions.toml:6` 设 `minSdk = "18"`，`app` 与 `platform` 模块均引用该值；`CHANGELOG.md` 0.1.4 明确记录了 API 18 适配项。抽查 `WifiStatus.kt:32-36、56-58` 等位置已有正确的 `Build.VERSION.SDK_INT >= LOLLIPOP` 守卫。
- 不一致点：`README.md:7` 仍写“面向 API 19 起的老车机”；`app/build.gradle.kts:150` 注释写“androidx.core 用仍支持 minSdk 19 的版本”（引用的 coreKtx 1.12.0 实际 minSdk 14/19 世代注释不统一）；核心 AnimalSniffer 仍用 API 19 签名（主要检查 JDK 接口可用性）；platform 86 个 `NewApi` 在 `min = 18` 下报错说明 API 18 路径尚未全部被静态证明安全。
- **建议**：继续走 `minSdk = 18`（方案 B 的轻量版，而非退回 API 19），同步 README 和注释，把 86 个 `NewApi` 清零，并在 API 18/19 真机或模拟器上验证启动、蓝牙/Wi‑Fi、音视频、TUN/VPN 与仪表主流程。

### 5.11 MNT-01、QLT-01、DOC-01

- **大类与性能（数据已纠正）**：
  - 大类真实行数：`WirelessController.kt` 1876、`VideoDecoder.kt` 1524、`HomeScreen.kt` 1399、`SettingsSections.kt` 1248、`ReceiverSession.kt` 1151、`ConnectionController.kt` 1134、`LocalHotspot.kt` 954。`ProjectionView.kt` 只有 245 行，**不属于千行大类**（旧报告把 `VideoDecoder` 的行数错记到了它头上）。
  - 日志 I/O：`LogRecorder.write()` 每行执行 `w.write` + `w.flush()`，随后又做一次 `line.toByteArray(Charsets.UTF_8).size` 重复编码统计字节。写操作在后台泵线程而非主线程，但频繁 flush 会增加存储磨损与 IO 开销。改为按缓冲批量 flush（保留崩溃/导出前显式 `flush()`），统计字节复用编码结果或按字符近似控制滚动上限。
  - 静态警告：app 的 121 个 `UnusedResources` 集中在历史遗留 `strings_*.xml`（如 `strings_home2.xml` 35 个、`strings_wireless_auto.xml` 18 个等），Release 已开 `isShrinkResources = true`，因此主要影响源码维护与 Lint 信噪比，不必夸大成 Release 包体积问题。
- **MNT‑01 治理结果（2027‑01‑01，本地工作区）**：
  - **① 日志批量写盘 — ✅ 已完成**：
    - 新增纯 JVM 组件 [DiagnosticLogWriter.kt](file:///d:/DeveloperProject/ai-test/AI-CHAT/OpenHC-4.4/app/src/main/kotlin/io/github/gcbond/openhc/diagnostics/DiagnosticLogWriter.kt)（内部用 32 KB `BufferedOutputStream`），并在 [LogRecorder.kt](file:///d:/DeveloperProject/ai-test/AI-CHAT/OpenHC-4.4/app/src/main/kotlin/io/github/gcbond/openhc/diagnostics/LogRecorder.kt) 中替换原先逐行 `w.write` + `w.flush()` + 二次编码统计字节的实现。
    - 落盘条件：每行只做一次 UTF‑8 编码（字节数直接取数组长度，字节计数零重复编码）；累计未落盘字节达 16 KB 或距上次落盘满 1 秒时写盘；另有守护周期线程 `OpenHC-LogFlush` 每 1 秒兜底 `flush()`，确保日志静默期最多 1 秒内落盘（进程被强杀最多丢 ≤1 秒日志）。
    - 导出/上传前调用 `LogRecorder.flush()` 的行为完全保留（`DiagnosticsExport.export` 第 46 行照常显式 flush）；文件满换卷时先 flush + close 旧文件再改名，换卷未落盘尾部不丢。
    - **I/O 对比单测**（`DiagnosticLogWriterTest` 4 个用例）：20 条约 40 字节的中文短日志在显式 `flush()` 前底层 `flush` 次数为 **0**、底层写盘次数为 **0**（原实现为 20 次 flush / 20 次写盘 + 40 次编码）；调用显式 `flush()` 后仅产生 **1–2 次**底层写盘，且落盘内容逐行一致。
  - **② Lint 警告清理与豁免说明 — ✅ 本轮目标已完成**（未建 Lint baseline，未做全局抑制）：
    - `UnusedResources`：确认全仓 `getIdentifier` 仅用于 `"android"` 包的 `dimen`（无字符串动态查找）后，删除 9 个 `strings*.xml` 里的 **121 个**未使用 `<string>`（git diff 纯删 121 行），`UnusedResources` 清零。
    - 连带清理 `InlinedApi`、`ObsoleteSdkInt`、`UseRequiresApi`、`WrongConstant`、`WifiManagerPotentialLeak` 全部归零（同值字符串/位常量字面量或内联表达式替代跨版本常量名；去掉 `minSdk=18` 下 `<18` 不可达分支；`WifiDirectGroup` 多余 4 个 `@TargetApi(Q)` 移除并改为精确的 `@RequiresApi` 或直接调用；`WifiManager` 改用 `applicationContext` 避免 API 24 以下泄漏）。
    - **顺带修掉的 3 个真实低版本问题**（非单纯消警告）：① 去掉 `WifiDirectGroup` 的 `@TargetApi(Q)` 后暴露出 `m.createGroup(ch, config, listener)` 三参重载（API 29）在 <29 被调（原先靠 catch `NoSuchMethodError` 异常兜底），改为显式 `SDK_INT >= Q` 分支让 API 18–28 直接调安全的两参 `createGroup`；② `AudioFocusController` 在 API 18 上给 `AudioService` 传 API 19 才有的 `AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE`（值 4），低版本改为退回 `AUDIOFOCUS_GAIN_TRANSIENT`；③ 媒体格式键（`priority`/`operating-rate`）与 MIME 用同值字面量，4.3 老编解码器忽略未知 key 的行为不变。
    - **最新实测结果**：平台 Lint **0 错误、1 警告**（评审基线为 87 错 / 47 警）；app Lint **0 错误、26 警告**（评审基线为 154 警）。
    - 剩余 27 条警告分类与理由：

      | 类别 | 数量 | 位置 | 处置与依据 |
      |---|---:|---|---|
      | `TrustAllX509TrustManager` | 8 | `bctls-jdk18on-1.79.jar` 内第三方类 | 第三方 BC TLS 库字节码（4.4 上连接 GitHub TLS1.2 的既有依赖）触发，非项目自写代码；不在本项目源码层抑制 |
      | `CustomX509TrustManager` | 2 | `CarHttps.kt:162,170` | 兼容信任管理器，归属 **SEC‑02** 安全决策处理，**故意不抑制**以免掩盖安全风险 |
      | `PrivateApi` | 2 | `HotspotInfoWatcher.kt:58`、`DeviceInfo.kt:57` | 4.3/4.4 老车机无公开 API，需反射读取热点网卡/系统属性，均有异常兜底；属兼容设计豁免 |
      | `HardwareIds` | 1 | `DeviceInfo.kt:76` | 读取蓝牙真实地址生成配对二维码/寻呼地址，是 HiCar 无线连接核心功能，必须保留 |
      | `ViewConstructor` | 7 | `HomeScreen`/`ProjectionScreen`/`SettingsScreen`/`Widgets` 等 | 纯代码动态创建、从不走 XML inflate 的自定义 View；缺 XML 构造器不影响运行，暂记为已知风格豁免 |
      | `UseKtx` | 6 | `BrandIcon`/`DimMediaClient`/`DisplayArea`/`QrBitmap`/`SvgIcon`/`UpdateManager` | KTX 写法风格建议，无行为差异，不为此扩大 diff |
      | `SetTextI18n` | 1 | `HomeScreen.kt:922` | 纯数字车速/状态拼接展示，非本地化句子，风险低（后续可顺手加 `Locale.US`） |
  - **③ 大类职责拆分 — ⚠️ 两轮共抽离 7 个职责组件，主类主体仍待后续迭代**：
    - **第一批抽离**（外加 TCH‑01 抽出的 `TouchTransitionReducer`）：
      - `HicarMetadataPolicy`：合并了 `WirelessController` 与 `ConnectionController`（由 1134 行降到 1116 行）里**完全重复的两份** 514 元数据能力重试节奏、次数上限、`MODULES` 与请求 JSON 构造（0/2/5s + 15s × 37、40 次覆盖 562s ≈ 9.4 分钟窗口口径不变），并去掉了重试时把完整 JSON 打进日志的冗余。
      - `VideoSizingPolicy`：从 `VideoDecoder` 抽出解码输入缓冲尺寸增长（1/4 余量翻倍、上限 16 MB）和 SPS 换解码器判定，保留现有 `levelIdc` 不触发换解码器的口径。
      - `DiagnosticLogWriter`：从 `LogRecorder` 抽出文件缓冲写入与换卷职责（LogRecorder 由 342 行降到 313 行）。
    - **第二批结构精简与死代码清理（2027‑01‑02）**：
      - `WirelessBitratePolicy`：从 `WirelessController` 抽出码率阶梯（5M/4.5M/3M/2M）与升降规则为纯函数状态迁移（SharedPreferences 读写与日志留在控制器），另抽 `WirelessRetryBackoff`（音频死重连 5/15/40/80s 封顶 80s；静默回连 4s 起步翻倍封顶 60s）。
      - 顺手清除 `WirelessController` 内此前已迁走但未删干净的 **514 元数据常量/重试 JSON 死常量**和 `BITRATE_STEPS` 重复数组声明。
      - `HomeScreen`（由 1399 行降到 **1288 行**）底部的无线状态/提示/结束原因文案函数并入同包的 `StatusTexts.kt`（与有线文案映射集中管理）；删除无任何调用方的死函数 `wirelessPhaseTitle` 及其独占引用的孤儿字符串 `wireless_phase_auto`（保持 `UnusedResources = 0`）并清理未用 import。
      - `LocalHotspot`（由 954 行降到 **933 行**）的热点状态判定与 SSID/口令去引号逻辑移入已有的纯规则对象 `LocalHotspotRules`，补齐中文映射说明（标准 AOSP 10–14 与老 ROM 1–4 并存、14 是失败而非过渡态的原因）和纯单测。
      - 同步修正 `LogRecorder` 类头注释中“逐行立即写盘”的旧描述为批量缓冲口径。所有新抽组件均配非显而易见的业务约束备注，不对自解释代码堆砌注释；新 data class 含 Int 字段时显式实现 `hashCode` 以满足 API 18 AnimalSniffer。
    - **验证数据**：累计新增策略测试 `WirelessBitratePolicyTest`（5）、`WirelessRetryBackoffTest`（2）、`LocalHotspotStateRulesTest`（2）及前两批测试。Temurin JDK 17 下完整 `check` **BUILD SUCCESSFUL**；app Debug **249** 个测试全过、platform Debug **350** 个测试全过、API 18 AnimalSniffer 全过；Lint 维持**平台 0 错/1 警、app 0 错/26 警（`UnusedResources = 0`）**，公开树检查通过。
    - **仍保留未拆完的部分**：`WirelessController`（HEAD 1876 → 现 1832 行）、`VideoDecoder`（1520 行）、`HomeScreen`（1288 行）、`SettingsSections`（1248 行）主体仍过千行；连接状态机主体、Wi‑Fi/蓝牙协同与 UI 生命周期属于高风险核心链路，应在真机回归验证本轮已修功能后按阶段 5 继续小步拆，不与本轮纯策略抽离混在一起。
- **质量验证缺口（QLT-01）**：触摸状态转换已有 12 个 JVM 测试覆盖；仍缺 `androidTest`、真机矩阵与性能/长稳基线。本地 Windows `check` 已通过 `assumeTrue` 处理 desktop POSIX 权限测试前提，实测完整 `check` 可全绿。
- **文档与交付目录（DOC-01）**：
  - `README.md:10` 标题仍为 `## 0.0.7`，`docs/TODO.md:11` 仍写 `0.0.7 (versionCode 7)`，源码已是 `0.1.4 (104)`。
  - `dist/` 目录存有从 `0.0.1` 到 `0.2.0` 几十个 APK，其中**版本号高于当前源码 `0.1.4` 的包就有 `0.1.5`～`0.2.0` 共 6 个版本（含 debug/release）**，还混有 `qiniu-logs-20261207-20261214` 日志目录。从该目录取包发布或发给车主测试，极易拿错非当前源码构建的包。
  - **清理记录（2027-01-02）**：经检查 `dist` 内仅有 42 个 `.apk` 和 1 个日志子目录（无 keystore 或配置文件），已将全部 43 项（约 227 MB）移动到项目目录外的 `D:\DeveloperProject\ai-test\AI-CHAT\dist-archive-20270102-000522` 备份，`dist/` 现为完全空目录。下次执行打包时，`copyDebugApkToDist`/`copyReleaseApkToDist` 只会写入当次新构建的 APK，不会再混入历史包；若需找回历史包可从上述归档目录拷回。

---

## 6. 分场景发布门禁建议

不采用“一刀切，任何包都禁止出”的方式，而是按用途分级：

### 6.1 内部真机联调包（开发自测）

- 构建时显式使用 Temurin 17（用户级 `~/.gradle/gradle.properties` 配置好 `org.gradle.java.home`）。
- 只取当次构建刚生成的 `app/build/outputs/apk/...` 或单独干净目录中的包，不从混杂的 `dist/` 挑包；记录该包对应的源码 diff 说明（因为当前有 39 项未提交修改）。
- 已知限制提前告知测试者：多指同时增删触点可能异常；启动会自动关车机 Wi‑Fi；车机诊断日志目录可能包含未脱敏媒体/导航日志，勿随意外传。

### 6.2 对外正式版 / 公开 Releases 发布

必须全部满足：

1. Linux CI（Temurin 17）完整 `check assembleDebug` 通过；P0 的 BLK‑01/02/03 清零（**BLK‑01/02/03 本地代码修复与 `check` 已完成，待提交并推送验证远端 CI**）。若 CI 增加 `assembleRelease`，需明确产物仅做构建验证或配置一致的受控签名。
2. P1 的 TCH‑01、FUN‑01、SEC‑01、SEC‑02（至少上传部分）关闭并有回归测试；多指缩放/拖拽与无线建链完成至少一轮真机验证。
3. 七牛长期密钥轮换或确认收窄权限，上传不再自动使用 Trust‑All。
4. Release 签名证书 SHA‑256 与基准 `5f963055…951a`（或迁移方案中明确的新指纹）一致，保证目标车机可覆盖安装。
5. 使用全新干净的交付目录（仅含本次 APK），`README`、`CHANGELOG`、`versionName` 一致，附版本号、commit、APK SHA‑256 和证书 SHA‑256 清单。

---

## 7. 修正后的整改顺序（替代旧优化计划冲突项）

| 阶段 | 范围 | 关键要求与验收 | 明确不做什么 |
|---:|---|---|---|
| 0. 环境固化 | 固定用户级 Temurin 17，记录当前 dirty worktree 差异说明 | 裸跑 `gradlew --version` 显示 Temurin 17；测试结果能对应到明确的 diff | 不清理现有未提交修改，不动 `dist` 历史文件 |
| 1. P0 门禁 — ✅ **本地已完成** | PR‑1 修桌面 `SessionEvent.NavigationFocus`；PR‑2 修 `Outcome` 的 `Boolean.hashCode`；PR‑3 清零平台 Lint（均已于 2027‑01‑01 完成，未提交） | 本地 Temurin 17 `check` 已 `BUILD SUCCESSFUL`、平台 Lint 0 错误；未用 lint baseline 或全局 suppress；Windows POSIX 测试前提已处理。**待办**：提交代码、远端 CI `check assembleDebug` 验证 | 不混入触摸重写、Wi‑Fi 策略变更（已遵守） |
| 2. 触摸与 Wi‑Fi — ✅ **本地已完成** | 提取 `TouchTransitionReducer` 并修复 TCH‑01；FUN‑01 按项目方决策改为「启动检测 Wi‑Fi 开启则弹窗提醒，绝不自动关 Wi‑Fi」 | 多指组合与通道固定/回退单测 12 个、Wi‑Fi 提醒纯策略单测 3 个已全过，本地完整 `check` 全绿。**待办**：真机地图多指手势、断线多指、热点启动与提醒弹窗交互验证；代码提交 | 单射频车机无线建链前需关 Wi‑Fi 的要求改为提醒用户手动处理；不静默中途切通道（已遵守） |
| 3. 隐私与云安全 | 日志默认私有目录、落盘/导出统一脱敏、减少歌名/路名原文、上传确认弹窗；七牛受限密钥 + policy 限制或临时 token，去掉上传 Trust‑All 重试 | API 19/22 上公共 Download 不产生常驻未脱敏日志；构造含 IP/SSID/歌名/路名日志导出与落盘均不泄露；Release APK 不含 SK（或仅剩明确受控的过渡子密钥） | 不强制换 Release 签名密钥；不盲目关闭更新 SHA256+签名兜底 |
| 4. 契约与真机矩阵 — **契约部分 ✅ 已完成** | `minSdk = 18`、README、注释、AnimalSniffer API 18 签名及 86 个 NewApi 清理均已完成；剩余仅 API 18/19、22、29/30、31+ 与目标车机/手机真机验证 | API 18 设备主流程无 `NoSuchMethodError`；记录首帧、帧率、音频 underrun、重连与 2～8 小时长稳基线 | 不默认退回 API 19（除非真机证明 4.3 维护成本不可承受） |
| 5. 结构/性能与交付卫生 — **部分完成** | **已完成**：日志批量写盘、121 个未使用资源清零与平台/app Lint 警告大幅压降（至 1/26 个）；**部分完成**：大类已抽离 4 项纯职责组件；**待做**：主类主体继续按职责拆分、README/TODO `0.0.7` 与交付目录治理（DOC‑01） | 本地完整 `check` 已绿、特征单测通过；发布目录清理与清单仍需执行 | 不把仅 245 行的 `ProjectionView` 当作千行大类优先拆（已遵守） |

---

## 8. 附：与旧两份文档的关键差异对照

方便交叉阅读旧文档时快速避坑：

| 事项 | 旧文档说法 | 本次实测结论 |
|---|---|---|
| 桌面未处理的事件类型 | `DmsdpOutput.NavigationFocus` | 是 `SessionEvent.NavigationFocus`（`Main.kt:176`） |
| `Outcome` 所在行 | `HardwareManagementReply.kt:13` | 第 30 行（13 行在注释里） |
| 启动关 Wi‑Fi 位置 | `OpenHcApp.kt:33-35、49-56` | 调用在第 74 行，方法在 95–104 行 |
| 触摸位置与测试 | `ReceiverSession.kt:546-570` | 实际在 445–488、494–547 行；额外发现 454 行加密状态变化导致静默落 UIBC；`MotionEventParcelTest` 只有 3 个布局测试 |
| 媒体/导航日志证据 | `HiCarMediaWatcher.kt:208-210` 记录完整媒体 JSON | 82 行记录歌名/歌手/专辑，110/122–128/140/143 行记录路名、导航原文或 503 原文（截断） |
| 日志脱敏与公共目录 | `LogRecorder.kt:145-159、196-199` | 脱敏在 `DiagnosticsReport.kt:32-35`（仅 MAC）且只在导出/上传时执行；公共目录在 `LogRecorder.kt:88-104`（API<23） |
| 云密钥证据 | `DiagnosticsUploader.kt:26-28` 源码内置 | 源码无硬编码，来自 `local.properties` 注入 `BuildConfig`；但实测 **Release DEX 内含 AK/SK** |
| 上传宽松 TLS | `DiagnosticsUploader.kt:47` | 实际在 133–140 行，仅对 TLS 异常重试一次，保留主机名校验 |
| Release 签名 | `app/build.gradle.kts:77-80`，要求换独立新密钥 | 实际在 108–110 行；系用户明确决策，实测 v1+v2 通过、证书一致，**不应换新密钥** |
| 更新 digest 位置 | `UpdateModels.kt:67-75` | 在 `UpdateManager.kt:238-255`（247–250 行），且仅正文无 SHA256 时触发；`any` 在 `UpdateManager.kt:371` |
| 千行大类名单 | `ProjectionView.kt` 约 1524 行、`LocalHotspot` 约 1379 行 | `ProjectionView` 仅 245 行；1524 行是 `VideoDecoder.kt`；`LocalHotspot` 实际 954 行 |
| minSdk 建议 | 建议退回 API 19 | `minSdk 18` 是 CHANGELOG 明确声明的 0.1.4 决策，建议闭环 4.3 契约而非简单退回 |
| 1190 个测试口径 | 作为完整 `check` 测试总数 | 只是 Debug + core 子集；非桌面含 Release 变体实跑共 1763 次，`tools:desktop:test` 未计入且 Windows 下受 POSIX 测试影响 |
