<div align="center">

<img src="docs/icon.png" width="112" alt="元气健康" />

# 元气健康 · Vitality

**把睡眠、心率、步数、血氧、压力与专注，收进一块每日元气分。**

一款自用的个人健康 App：单文件网页前端 + Capacitor 原生壳，跑在 iPhone 与 Android 上；<br>
另有一个小米手表 / 手环端「元气」（小米 Vela 快应用，支持圆屏、矩形与胶囊手环），可独立使用，也可与手机联动。

<br>

<img alt="version" src="https://img.shields.io/badge/version-2.9.5-0fa37c?style=flat-square">
<img alt="iOS" src="https://img.shields.io/badge/iOS-13%2B-000000?style=flat-square&logo=apple&logoColor=white">
<img alt="Android" src="https://img.shields.io/badge/Android-6.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white">
<img alt="Vela" src="https://img.shields.io/badge/Redmi%20Watch%205-Vela%20快应用-ff6900?style=flat-square">
<img alt="Capacitor" src="https://img.shields.io/badge/Capacitor-6.2-119EFF?style=flat-square&logo=capacitor&logoColor=white">
<img alt="license" src="https://img.shields.io/badge/license-MIT-8C7BF7?style=flat-square">

<br>

[下载安装包](https://github.com/david1a21/vitality-health/releases)　·　[iOS 云端构建产物](https://github.com/david1a21/vitality-health-ios/releases)　·　[问题反馈](https://github.com/david1a21/vitality-health/issues)

<br>

<sub>元气分 = 睡眠 45% + 心率 20% + 活动 20% + 血氧与压力 15%　·　数据只留在本机，云同步与 AI 都用你自己的账号和 Key</sub>

</div>

<br>

<table align="center">
<tr>
<td align="center"><img src="docs/screenshots/phone-today.png" width="200"><br><sub>今日 · 元气分与行动清单</sub></td>
<td align="center"><img src="docs/screenshots/phone-analysis.png" width="200"><br><sub>分析 · 洞察</sub></td>
<td align="center"><img src="docs/screenshots/phone-trends.png" width="200"><br><sub>分析 · 趋势实验室</sub></td>
</tr>
<tr>
<td align="center" colspan="3"><img src="docs/screenshots/phone-calendar.png" width="200"> <img src="docs/screenshots/phone-me.png" width="200"><br><sub>分析 · 节律日历　　｜　　我的 · 健康档案与个性化</sub></td>
</tr>
</table>

<div align="center"><sub>界面截图来自 2.5–2.9 版本，与当前 2.9.5 同属「晨露」视觉系统。</sub></div>

---

## 这是什么

市面上的健康 App 大多把数据锁在自家云端，分析也只是一张折线图。元气健康是给自己写的一套东西：

- **数据来自你自己的设备**：通过「小米运动健康」授权读取 Redmi Watch 5 同步到云端的数据（iPhone 与 Android 都支持），iOS 也可以直接读取 **Apple 健康**；授权凭据只保存在本机。
- **分析在本地算**：**昨日睡眠分析**（单日评分构成、睡眠结构、近 7 天对比与本地洞察，不接 AI 也能完整使用）、周对比、数据关联、睡眠规律性、精力时段、节律日历、30 天健康日历——全部基于你的真实记录计算，数据不够就明确告诉你「还需要几天」，不编造。
- **AI 用你自己的 Key**：AI 复盘、健康教练、昨日睡眠深度解读、周报月报都走用户自己填的模型 API Key；AI 会结合近 7 天睡眠与健康档案分析单晚表现，Key 在端侧用 AES-GCM 加密后才随同步数据传输，不明文上传。
- **同步用你自己的网盘**：跨设备同步走坚果云 WebDAV，不经过任何第三方服务器。
- **纯 JS/CSS 的改动可以热更新**：换一份 `index.html` 即可，不用重装；涉及原生的改动才重新打包。

## 能做什么

| 模块 | 内容 |
|---|---|
| **今日** | 元气分（0–100）与状态解读、今日概览 / 行动 / 数据 / 时间线四个分段、根据当天数据动态生成的「今日行动清单」、快捷记录（饮水 / 心情 / 学习专注 / 呼吸放松） |
| **分析** | **洞察**：本周 vs 上周 8 项指标对比、5 组数据关联发现、睡眠规律性（入睡波动 ± 分钟）、精力时段画像、30 天健康日历；**趋势**：元气分 / 睡眠 / 静息心率 / 步数 / 血氧 / 压力 / 专注的 7 天与 14 天趋势；**节律**：入睡时间轴与近 30 天节律记录；**护航**：透支账本、睡眠债与预警 |
| **记录** | 睡眠分期、心率、血氧、压力、步数、热量、运动记录；**昨日睡眠分析**（今日概览与趋势页入口，单日评分构成 / 睡眠结构 / 近 7 天对比 / 本地洞察 / 可选 AI 深度解读）；饮水、心情、学习专注、呼吸放松；支持手动补录与数据导入导出 |
| **计划 / AI** | 健康档案驱动的 AI 健康教练（多种深度分析模式、可追问）、AI 周报 / 月报、报告工坊（多套海报模板与分享长图） |
| **我的** | 健康档案、坚果云 WebDAV 同步（含同步诊断）、导入「专注一下 Ultra」的专注时长、主题（晨露 / 深色 / 跟随系统）、应用更新与关于 |
| **手表端「元气」** | 小米 Vela 手表 / 手环端：今日、心率、睡眠、血氧压力、趋势、护航、学习专注计时（番茄钟）、呼吸放松、设置；手环另有精简概览页；手机在旁时可通过 `interconnect` 联动 |

## 手表端

<table align="center">
<tr>
<td align="center"><img src="docs/screenshots/watch-today.png" width="210"><br><sub>今日 · 元气分与关键指标</sub></td>
<td align="center"><img src="docs/screenshots/watch-focus.png" width="210"><br><sub>学习专注 · 番茄计时</sub></td>
<td align="center"><img src="docs/screenshots/watch-sleep.png" width="210"><br><sub>睡眠分期与近 7 天</sub></td>
</tr>
</table>

手表端是一个 Xiaomi Vela 快应用（源码在 `watch-app/src`），从 1.4.0 起支持多种屏幕形态：

| 屏幕形态 | 代表机型 | 支持情况 |
|---|---|---|
| 432×514 矩形 | Redmi Watch 5 | 已实机验证 |
| 466×466 圆屏 | Xiaomi Watch S1 Pro / S3 / S4 / S5 | 圆屏布局已适配，并在 466×466 圆屏模拟器上渲染验证 |
| 480×480 圆屏 | Xiaomi Watch 系列 480×480 圆屏机型 | 同一套圆屏逻辑自动适配，未逐一实机验证 |
| 390×450 矩形 | Redmi Watch 4 | 按矩形布局自动适配，未实机验证 |
| 336×480 矩形 | 小米手环 8 Pro / 9 Pro | 自动识别为手环，进入精简概览页，未实机验证 |
| 192×490 / 212×520 胶囊屏 | 小米手环 9 / 手环 10 | 自动识别为胶囊手环，进入精简概览页，未实机验证 |

启动时会通过 `@system.device` 的 `device.getInfo` 读取屏幕宽高与形状（兼容带单位字符串），再把页面设计宽度统一到 432 基准并按圆屏 / 矩形 / 胶囊手环分别收窄卡片、留出安全区；手环只保留今日元气概览与同步入口。手表的元气分权重与手机端一致；学习专注计时结束后会把时长与心率一并记录，供手机端导入分析。

## 项目结构

```
.
├── phone-app/                 手机端（iOS + Android 共用一个前端）
│   ├── www/index.html         唯一前端源码：单文件 HTML + CSS + JS（约 700 KB，无框架、无外部依赖）
│   ├── capacitor.config.json
│   ├── ios/App/App/           Swift 原生插件与壳
│   │   ├── AppleHealthPlugin.swift         Apple 健康（HealthKit）读取与授权
│   │   ├── MiFitPlugin.swift / MiLoginViewController.swift  小米运动健康授权与数据拉取
│   │   ├── AiBridgePlugin.swift            原生侧 AI 请求转发
│   │   ├── HotUpdatePlugin.swift           热更新：快照目录 + serverBasePath 切换 + 回滚
│   │   └── VitalityBridgeViewController.swift  原生底部导航 / 玻璃 TabBar 宿主
│   └── android/app/src/main/java/com/zhu/vitality/
│       ├── HealthBridgePlugin.java / MiFitPlugin.java / MiLoginActivity.java
│       ├── HotUpdatePlugin.java
│       └── MainActivity.java
├── watch-app/                 小米手表 / 手环端（Vela 快应用）
│   ├── src/*.ux               今日 / 心率 / 睡眠 / 血氧压力 / 趋势 / 护航 / 专注 / 放松 / 设置
│   ├── src/band/band.ux       手环精简概览页
│   └── src/common/store.js    屏幕形态探测（圆屏 / 矩形 / 胶囊手环）与跨页状态
│   └── src/common/store.js    本地存储与跨页状态
├── tools/hot-worker.js        热更新清单的 UA 版本门禁（Cloudflare Pages Worker）
└── docs/                      图标与界面截图
```

## 架构备注

### 前端

整个 App 只有一份 `phone-app/www/index.html`：样式、脚本、页面都在里面，没有构建步骤，也没有 npm 运行时依赖。改完直接用浏览器打开就是网页版；塞进 Capacitor 壳就是原生 App。原生能力通过统一的桥接层暴露给网页，网页侧根据平台（iOS / Android / 浏览器）自动分流。iOS 端底部的固定导航由 `VitalityBridgeViewController.swift` 承载的原生 UIKit TabBar（液态玻璃外观）提供，网页只负责内容区；Android 端沿用网页内导航。

### 热更新（纯 JS/CSS 改动不用重装）

1. 前端 `index.html` 顶部有 `APP_VER`，发布脚本据此生成 `/hot-update.json` 清单（`version`、`sha256`、`size`、`url`）并连同页面一起上传到 Cloudflare Pages；
2. App 启动后在「我的 → 关于元气健康 → 应用更新」或自动检查时拉取清单，对比版本后下载新页面并校验 SHA-256；
3. 校验通过后写入本地快照：Android 用 Capacitor 的 `setServerBasePath`，iOS 写入 `Library/NoCloud/ionic_built_snapshots/hot-v<ver>/index.html` 后切换 `serverBasePath` 并带版本参数重载入口；
4. 新页面加载后回报 `markOk` 确认版本，才清理旧快照；若重载后仍跑着内置旧版本或用时过长，看门狗会回滚到内置版本，不会白屏；
5. `tools/hot-worker.js` 按 User-Agent 里的原生热更新器版本做门禁：旧版 iOS 壳（热更新链路有缺陷的版本）拿到的清单会被改写成 `1.0.0`，提示去装完整 IPA。

热更新只替换网页层。新增插件、改权限、改原生 UI 仍需重新打包安装。

### 数据与隐私

- 健康数据、手写记录、AI 报告与复盘默认**只保存在本机**；
- 连接「小米运动健康」或「Apple 健康」后读取的数据同样只存本机，授权凭据只存本机；
- 云同步是可选项，走**用户自己的坚果云 WebDAV**（App 内填 WebDAV 账号与应用密码）；同步密码衍生出的密钥在端侧加密 AI Key 等敏感字段；
- AI 请求由用户自带 API Key 发起，仓库代码中不含任何密钥；
- 没有自建后端、没有埋点、没有统计上报。

## 构建

### 手机端 · 前端验证

直接用浏览器打开 `phone-app/www/index.html` 即可预览（无原生能力时会自动降级到本机演示数据 / 手动记录）。

### 手机端 · Android

```bash
cd phone-app
npm install
npx cap sync android
# 小米穿戴 SDK：仓库不附带第三方闭源 AAR，需从小米穿戴开放平台获取 xms-wearable-lib_1.4_release.aar，
# 放到 phone-app/android/app/libs/ 后再构建；不接手表联动可删去 app/build.gradle 中对应 implementation 行。
# 用 Android Studio 打开 phone-app/android，或：
cd android && ./gradlew assembleRelease   # 需自备签名（keystore / keystore.properties 不入库）
```

### 手机端 · iOS

```bash
cd phone-app
npm install
npx cap sync ios
cd ios/App && xcodebuild -workspace App.xcworkspace -scheme App -configuration Release archive   # 需 macOS + Xcode + CocoaPods
```

HealthKit（`com.apple.developer.healthkit`）需要带该能力的签名证书；用免费 Apple ID 自签时 iOS 端仍可使用手动记录、AI 分析、周报、分享图与热更新，只是不能自动读取 Apple 健康。仓库里的 [vitality-health-ios](https://github.com/david1a21/vitality-health-ios) 提供 GitHub Actions 云端构建未签名 IPA 的工作流。

### 手表端

```bash
cd watch-app
npm install
aiot build        # 开发构建
aiot release      # 产出 .rpk（需自备 Vela 签名，签名材料不入库）
```

`.rpk` 通过小米运动健康 / 手表安装器侧载到手表或手环（设备需支持安装第三方 Vela 快应用）。

## 下载

| 平台 | 产物 | 位置 |
|---|---|---|
| iOS | 未签名 IPA（需自行签名安装） | [vitality-health-ios Releases](https://github.com/david1a21/vitality-health-ios/releases) |
| Android | APK | 本仓库 [Releases](https://github.com/david1a21/vitality-health/releases) |
| 小米手表 / 手环 | `.rpk`（1.4.0 起多机型） | 本仓库 [Releases](https://github.com/david1a21/vitality-health/releases) |

## 免责声明

本应用仅用于个人日常健康管理与自我观察，评分、分级与建议仅供参考，**不是医疗器械，不能替代医生的专业诊断**。若出现持续胸闷、心悸、血氧偏低等不适，请及时就医。小米运动健康相关接口并非官方开放接口，可能随官方调整而失效。

## License

[MIT](LICENSE) © 2026 david1a21