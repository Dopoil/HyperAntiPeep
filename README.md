# 澎湃防偷窥 Pro (HyperAntiPeep)

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![LSPosed API](https://img.shields.io/badge/libxposed-API%20101%20%2F%20102-brightgreen.svg)](https://github.com/libxposed/api)
[![HyperOS](https://img.shields.io/badge/HyperOS-3%2B-orange.svg)](#兼容性说明)
[![Package](https://img.shields.io/badge/Package-io.github.dopoil.hyperantipeep-informational.svg)](https://modules.lsposed.org/module/io.github.dopoil.hyperantipeep)

面向 **小米澎湃 OS（HyperOS 3+）** 的防偷窥隐私保护增强 LSPosed 模块。

由 **酷安 @Aharon（[@Dopoil](https://github.com/Dopoil)）** 面向小米澎湃 OS 原生设计并构建，完整提供 **系统 2D 人脸 + 端侧 YuNet FP16 广角多人脸双检引擎**、**极暗光柔光补光与自适应曝光增强**、**悬浮通知防偷窥与 120Hz 软弹展开动效**、**锁屏人脸展开通知（无需解锁）**、**悬浮来电与超级岛焦点来电防偷窥**、**分应用白/黑名单** 以及 **纯 Miuix 澎湃液态玻璃 4 栏控制面板**。

---

## 核心特性

- **悬浮通知防偷窥（120Hz 软弹弹簧动效 + 连发防吞 + 原生设置联动）**
  - 锁屏外收到受保护应用横幅通知时默认以防偷窥态降落（零明文泄露帧），验证机主单独在位后以 120Hz 阻尼弹簧曲线平滑展开；视线移开或检测到旁人凑近时迅速弹性收起。
  - 深度拦截修复 HyperOS 原生 `onHeadsUpStateChanged` 在连发/收回中途提前解绑导致的吞通知缺陷，并增加异步视图绑定在途保护与同 key 更新追踪，连发消息不漏弹、不闪烁。
  - 自动解锁系统 **「设置 → 通知与状态栏 → 智能显示悬浮通知」** 原生开关入口，全机型均可联动使用。
  - 严格区分系统应用锁隐藏状态，不干扰原本已加锁的通知。
- **锁屏人脸展开通知（无需解锁 · 息屏零延迟回遮）**
  - 在未开启系统锁屏人脸解锁的情况下，锁屏敏感通知默认保持隐藏；机主注视屏幕通过核验后原地弹性展开详情，不意外解锁桌面。
  - 支持两种守护模式：
    - **亮屏解锁一次（省电推荐）**：验证通过后即刻关闭前摄，保持展开直至息屏。
    - **持续离屏回遮**：展开后持续低频复检视野，机主移开或旁人靠近时立刻回遮。
  - 内置完备安全护栏：自动避让系统原生锁屏人脸解锁、严格遵守小米应用锁、空锁屏 / AOD / 息屏状态下 **0% 前摄唤醒**，息屏时零动画瞬间重藏；支持 **锁屏超时休眠窗口三段可选（5 秒 / 8 秒 / 10 秒）**，休眠后轻触锁屏（内置双击息屏防抖）或收到新消息时自动重新扫描；Android 16 / 17（澎湃 OS 4+）支持独立控制是否在锁屏注视时同步展开系统敏感验证码通知。
- **悬浮来电防偷窥（标准横幅 + 超级岛焦点来电）**
  - 完整覆盖 `com.android.incallui` 标准悬浮来电与澎湃 OS 焦点 / 超级岛来电视图（含澎湃 OS 4 AI 来电摘要/联系人画像与黄页 AI 快捷回复防护）：未确认机主前自动脱敏隐藏来电信息，验证通过后毫秒级刷新显示；接听、挂断或滑走立即释放相机。
- **端侧 YuNet AI + ISP 硬件多人脸双检 & 极暗光系统级优化**
  - 机主 2D 人脸验明正身后，分时启用前置 4:3 全视野 Camera2 流，结合硬件 ISP 人脸计数与纯 Kotlin 多线程 **OpenCV YuNet FP16** 端侧模型（`~100KB` 权重，MIT 协议，详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)）进行跨检测器融合判定，有效拦截侧脸、远距及暗光旁窥。
  - 提供两种策略：**严格双检（默认）** 与 **极速优先（机主通过即刻展开，后台紧接 YuNet 复查并百毫秒内回遮旁人）**；前摄若被相机/视频通话占用则自动礼让回退，绝不抢占。
  - **极暗光零妥协识别优化**：按需监听环境光传感器（仅验证期间激活，待机 0% 耗电）与系统人脸 HAL 暗光回调，自动延展暗光曝光 Watchdog（与补光顶点平台期错峰对齐）、启用 Camera2 `+1.5 EV` 硬件补偿与长曝光帧率区间、升级 YuNet 为自适应 Gamma + 防噪点百分位对比度拉伸；同时提供可选的 **恒定感知速度渐进屏幕补光与同心屏幕 R 角暖白柔光环**：
    - 仅 `< 5 lux` 极暗环境或轻触暗屏时从本机真实亮度按 Gamma 2.4 梯形速度曲线平滑爬升至 1% 精调上限（`20%–100%`，默认 `40%`，超过 `65%` 显示护眼提醒），可选 `10–50 dp` 物理宽度四边贴合屏幕 R 角暖白柔光环（默认 `24 dp`），不篡改系统亮度设置，始终严格核验机主，无免密降级；
    - 支持 **Stage 1 命中即刻冻结亮度**、**缓降期晚拿起即时刹停抢救**、**阅读期低眩光维持与移开屏幕 1 秒级快速回遮**、**韦伯定律低亮微步长超丝滑缓降（无暗区阶梯与尾帧跳变）**，以及 **锁屏暗光展开单次 `userActivity` 亮屏协同**（零 WakeLock，不与系统 10 秒强制暗屏冲突）。
- **纯 Miuix 澎湃原生风格与液态玻璃 4 栏界面**
  - 基于开源组件库 [compose-miuix-ui/miuix](https://github.com/compose-miuix-ui/miuix)（Apache-2.0 协议）重构，采用 **总览 / 调优 / 诊断 / 设置** 4 栏悬浮底栏架构与折叠大标题。
  - 支持在「设置」中实时自定义：**悬浮底栏风格（液态玻璃 / 磨砂玻璃 / 纯色悬浮）**、**主题模式（跟随系统 / 浅色 / 深色 / 纯黑 OLED）**、**强调色与莫奈壁纸动态取色**、顶栏渐进玻璃模糊与澎湃超椭圆圆角。
- **分应用白/黑名单与跨版本多重兜底架构**
  - 支持「全部应用 / 仅保护所选（白名单）/ 排除所选（黑名单）」，同步作用于悬浮通知与锁屏人脸展开，修改通过 `RemotePreferences` 实时广播生效。
  - 面向后续澎湃 OS 与 Android 16 / 17 演进预置多重兜底：
    - R8 免疫通知元数据提取器（同时兼容 `NotificationEntry`、`EntryAdapter`、`StatusBarNotification`、键名解析与混淆字段反射）；
    - `needsRedaction` / `getRedactionType`、`BaseHeadsUpManager` / `HeadsUpManagerImpl`、`StatusBarNotifier` 与 `FaceManager.authenticate` 全重载自适应及参数动态匹配；
    - 系统级 `KeyguardManager`、`ACTION_SCREEN_OFF` / `ACTION_USER_PRESENT` 兜底、悬浮条目弱引用防泄漏巡检与 `system_server` 中继异常自动放行机制；
    - 无 ISP 多脸计数能力的前摄自动降级纯 YuNet 推理；
    - 诊断页内置 **零 Root 同链路模块冲突风险检测与运行期自诊断**（基于标准 APK 作用域与 DEX 符号指纹 + SystemUI 运行期自观测，自动规避隐藏列表盲区；无冲突时完全隐藏，检出关联通知 / 超级岛 / 锁屏 / 来电接口的模块时列出名称与排查提示）。

---

## 兼容性说明

| 环境 | 支持状态 | 说明 |
| :--- | :---: | :--- |
| **小米澎湃 OS 3（Android 15）** | 已实机验证 | 悬浮通知、锁屏人脸展开、悬浮/超级岛来电、YuNet 多人脸双检、分应用过滤与系统原生开关均实测通过 |
| **小米澎湃 OS 4（Android 16–17）** | 双轨深度适配 | 全面适配 `SystemUIApplicationImpl`、R8 内联悬浮通知链路、TEE `MiuiFaceManager`（含安全相机异步释放冷却与瞬态重试）、`PreparationCoordinator`、`notifyHeightChanged` 双签名、ViewModel 状态同步及 OS4 焦点来电新视图 |
| **国际版 / 欧版（Global / EEA / xiaomi.eu）** | 支持 | 核心功能全量可用，并已可选解锁 `com.miui.notification` 原生「通知防偷窥」系统开关 |
| **机型覆盖（有无硬件 AON 均可）** | 全机型统一支持 | 全部机型统一采用 **系统 2D 人脸 + 端侧 YuNet 多人脸双检引擎**，完整支持分应用黑白名单、悬浮横幅动态回遮与严格机主核验；「诊断」页保留只读的原生硬件 AON 能力探测供参考 |
| **LSPosed 框架** | 必需 API 101+ | 需使用支持 `libxposed` API 101 / 102 与 `RemotePreferences` 的现代 LSPosed（如 LSPosed 1.9.3+ / 2.x） |

> **前置条件**：请先在系统 **设置 → 指纹、人脸与密码** 中录入至少一张系统人脸数据。

---

## 安装与使用

1. 从 [GitHub Releases](https://github.com/Dopoil/HyperAntiPeep/releases) 或 [LSPosed 官方模块仓库](https://modules.lsposed.org/module/io.github.dopoil.hyperantipeep) 下载并安装最新正式版 APK（包名 `io.github.dopoil.hyperantipeep`）。
2. 打开 **LSPosed 管理器 → 模块 → 澎湃防偷窥 Pro**，启用模块并确认勾选以下 **4 个作用域**：
   - `系统框架 (system)`（必需）
   - `系统界面 (com.android.systemui)`（必需）
   - `电话 / 来电界面 (com.android.incallui)`（必需）
   - `通知管理 (com.miui.notification)`（推荐，用于解锁系统原生防偷窥开关）
3. **重启一次设备**（首次启用 `系统框架` 作用域或版本涉及 `system_server` 改动后需完整重启一次以激活安全中继通道与硬件探测）。
4. 打开 **澎湃防偷窥 Pro** 应用，在「总览」「调优」「诊断」「设置」4 个分页按需开启防护场景、极暗光柔光补光、分应用名单与液态玻璃主题外观，所有功能配置实时同步生效。

---

## 功耗说明与使用建议

本模块不会常驻占用前置摄像头：待机、熄屏、AOD 及无受保护通知期间前摄占用为 **0%**，仅在受保护悬浮通知/来电显示期间或锁屏出现隐藏通知并亮屏时按需唤醒。

- 推荐在「总览」中配置 **仅保护所选（白名单）**，只勾选微信、QQ、短信、金融等高敏应用，可大幅降低无效唤醒。
- 锁屏展开日常推荐使用 **亮屏解锁一次**；对旁窥防护要求极高时再切换为 **持续离屏回遮**。
- 在「调优」页可一键切换 **极速响应 / 均衡推荐 / 省电优先** 预设，或单独微调复检周期与宽限时间。
- 追求来电/悬浮通知秒开体验，可在多人脸策略中选择 **极速优先**；追求绝对零提前曝光请选择 **严格双检**。

---

## 自行构建与签名发布

### 本地编译与测试

```bash
git clone https://github.com/Dopoil/HyperAntiPeep.git
cd HyperAntiPeep

# 运行全部单元测试
./gradlew testDebugUnitTest

# 构建 R8 压缩 Release APK（未配置 keystore.properties 时自动回退 debug 签名）
./gradlew assembleRelease
```

### 配置正式发布签名

1. 复制 `keystore.properties.example` 为 `keystore.properties`（已在 `.gitignore` 中排除，切勿提交到仓库）。
2. 使用 `keytool` 生成签名密钥并填入 `keystore.properties`：
   ```bash
   keytool -genkeypair -v -keystore release.jks -alias hyperantipeep -keyalg RSA -keysize 2048 -validity 10000
   ```
3. 也支持通过环境变量 `KEYSTORE_FILE`、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD` 在 CI 中自动签名构建。

---

## 开源协议与第三方声明

- 本项目以 **GNU General Public License v3.0 (GPL-3.0)** 协议开源，详见 [LICENSE](LICENSE)。
- 内置端侧人脸检测权重基于 OpenCV Zoo `face_detection_yunet_2023mar`（MIT 协议）FP16 重打包，UI 基于 [compose-miuix-ui/miuix](https://github.com/compose-miuix-ui/miuix)（Apache-2.0 协议），详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
