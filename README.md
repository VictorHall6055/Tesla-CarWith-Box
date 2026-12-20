# ⚡ Tesla CarWith Box

<p align="center">
  <img src="https://img.shields.io/badge/Version-v5.3.11.2-blue.svg?style=flat-square" alt="Version">
  <img src="https://img.shields.io/badge/Platform-Xiaomi%20HyperOS%20%2F%20MIUI-orange.svg?style=flat-square" alt="HyperOS">
  <img src="https://img.shields.io/badge/Vehicle-Tesla%20Model%203%2FY%2FS%2FX-red.svg?style=flat-square" alt="Tesla">
  <img src="https://img.shields.io/badge/Require-LSPosed%20Only-purple.svg?style=flat-square" alt="LSPosed Only">
  <img src="https://img.shields.io/badge/Cost-0%20Hardware%20Cost-brightgreen.svg?style=flat-square" alt="Cost">
  <img src="https://img.shields.io/badge/License-GPL--3.0-blue.svg?style=flat-square" alt="License">
</p>

> **0 硬件成本 · 0 投屏盒子 · 0 电脑依赖 · 0 KSU 模块**
> 将小米手机（澎湃 HyperOS / MIUI）的 **CarWith 原生车联系统**无缝串流至 **特斯拉车机浏览器**，享受高帧率双向触控与澎湃OS 原生声音流转体验。

---

## 🔥 v5.3.11.2 重大更新

> [!IMPORTANT]
> **从 v5.3.11 起，只需要 LSPosed，不再依赖 KSU / Magisk / APatch 模块！**
> 旧版的 `tesla_carwith_box.zip` 刷机模块、`tesla_java_bridge` 守护进程以及 `CarLifeVehicle`（百度 CarLife 车机端）**全部移除**，现在只需安装 **一个 APK** 并在 LSPosed 中激活即可。

### 1. 架构重构：单 APK + LSPosed，彻底告别 KSU 模块
- 移除 KSU 模块中的 `service.sh` / `hotspot_monitor.sh` / `server.py` / `tesla_bridge.jar` 等全部脚本与守护进程。
- 串流服务端（HTTP / WebSocket / DNS / 音频）全部内置到 APP 的前台常驻服务 `TeslaBridgeService` 中，切后台、息屏不中断。
- 端口重定向（80 → 8080）、DNS 劫持（`t.carwith.com` → `101.200.208.6`）改由 APP 内 `RootController` 申请一次授权后自动完成，不再需要刷模块、重启生效。
- 不再需要安装百度 CarLife 车机端（CarLifeVehicle），减少一个常驻进程，也不会再出现"桌面 CarLife 打开自动退出"之类的问题。

### 2. 纯原生 ICCOA 虚拟车机 + 虚拟 AOA 有线通道
- 通过 Hook `UsbManager` 虚拟出 **AOA 有线车联通道**（`127.0.0.1:20245`），让 CarWith 以为插上了 USB 车机，直接走原生有线车联流程。
- 内置纯净 ICCOA 服务端（Auth 57209 / Control 57219 / UIBC 4321 / RTSP 视频），不再借道百度 CarLife 转发。
- Hook `CarlinkService` 自动确认连接，**无需手动点弹窗**；阻止 `CastingActivity` 在切后台或被弹窗遮挡时过早断开。
- 移除受保护广播调用，修复 `SecurityException (Permission Denial)` 导致的连接失败。

### 3. ✅ 解决了流畅度问题
- 画面直接取自 CarWith 原生 `VirtualDisplay`，由 **PixelCopy 单路抓帧推流**，ImageReader 不再重复编码，解决旧版**双路抓帧导致的画面抖动、卡顿**。
- 抓帧/编码全程**零内存分配**（复用 Bitmap / Canvas / 输出缓冲），大幅减少 GC 卡顿。
- 停用旧版 `TouchDaemon` 守护进程，触控改由原生 a2 通道 + `TouchInject` 多屏多点直接注入，**触控延迟显著降低**。
- 修复触控与连接问题：单点、惯性滑动、双指缩放更跟手。

### 4. 全新控制中心 APP
- 澎湃 OS 风格的控制中心界面（深色 / 浅色 / 自动）。
- **自动模拟有线连接**：手机蓝牙连上指定的车载蓝牙并开启热点时，自动模拟插入 USB 并连接虚拟车机；断开该蓝牙时自动断开 CarWith。
- 一键 **立即模拟插入有线连接** / **断开 CarWith 车联连接**。
- **声音流转在 APP 内即可切换并永久保存**（车载蓝牙 / CarWith 网页音频 / 手机本机 / 系统自适应），**免重启即时生效**；非澎湃 OS 手机也可以使用。

---

## ⚠️ 已知问题（当前版本仍存在一些 Bug）

本版本已经解决了流畅度问题，但目前仍有以下 Bug，正在逐步修复中：

- [ ] **声音流转切换到网页输出时，部分手机可能出现卡顿**（建议优先使用"车载蓝牙直连"）。
- [ ] **控制中心的播控卡片（声音流转面板）里暂时看不到【虚拟车机】选项**，请先在 APP 内「音频流转」页切换。
- [ ] **设备融合中心可以看到虚拟车机，但点击会闪退**，请暂时不要在设备融合中心点击该设备。
- [ ] 仅在小米澎湃 OS 上测试，其他机型 / 系统版本可能存在兼容性问题。

遇到其他问题欢迎在 [Issues](../../issues) 或 QQ 群反馈（请附上手机型号、系统版本与 LSPosed 日志）。

---

## 📱 运行环境要求

1. **手机端**
   - 小米 / Redmi 手机（Xiaomi HyperOS / MIUI 14，主要在澎湃 OS 上测试）。
   - 已 Root（Magisk / KernelSU / APatch 均可，仅用于运行 LSPosed 和授予 APP 一次 Root 权限）。
   - 已安装并激活 **LSPosed**（Zygisk 模式）。
   - ❌ **不需要**再刷入任何 KSU / Magisk 模块。
2. **车机端**
   - 特斯拉全系车型（Model 3 / Y / S / X），使用车机自带浏览器。

---

## 🚀 快速上手

### 0. 从旧版（v5.2 / v5.3）升级的用户
1. 在 KSU / Magisk / APatch 中 **卸载旧的 `tesla_carwith_box` 模块**。
2. 卸载旧的 **CarLifeVehicle（百度 CarLife 车机端）** 和旧版 **CarWithVirtualizer**。
3. 重启手机后再按下面的步骤安装新版。

### 1. 安装与激活
1. 前往 [Releases 页面](../../releases/latest) 下载 `CarWithVirtualizer-v5.3.11.2.apk` 并安装。
2. 打开 **LSPosed** → 模块 → 启用 **Tesla CarWith Box**，勾选推荐作用域：
   - `com.miui.carlink`（CarWith）
   - `com.android.systemui`（系统界面）、`miui.systemui.plugin`（系统界面组件）
   - `com.milink.service`（互联互通服务）
   - 可选：常用音乐 / 视频 / 地图 APP（用于声音流转）
3. 打开桌面上的 **Tesla CarWith Box**，按提示点击 **[申请授权]** 授予 Root 权限。
4. **重启手机**（或强行停止上述作用域 APP）。

### 2. 车机连接
1. 手机开启个人热点，特斯拉车机 Wi-Fi 连接手机热点。
2. 打开 Tesla CarWith Box：
   - 在「车载中枢」选择你的车载蓝牙，之后手机连上车载蓝牙 + 开着热点时会**自动连接**；
   - 或者直接点击 **🚀 立即模拟插入有线连接**。
3. 特斯拉车机浏览器访问：
   ```text
   http://t.carwith.com
   # 或者
   http://101.200.208.6:8080
   ```
4. 进入页面即可使用小米 CarWith 车联！

---

## 🔊 音频模式说明

可在 APP「音频流转」页切换（永久保存、免重启生效）：

| 选项 | 声音输出通道 | 特点 | 推荐场景 |
| :--- | :--- | :--- | :--- |
| **车载蓝牙直连** | 特斯拉原厂蓝牙音响 | 音质最佳，方向盘可切歌，挂 D 档不静音 | ⭐ 最推荐 |
| **CarWith 网页音频** | 特斯拉车机网页 Web Audio | 约 50ms 延迟，音画同步（部分手机可能卡顿） | 未配对车载蓝牙时 |
| **手机本机扬声器** | 手机外放 | 车机只做显示与触控 | 车内有人休息时 |
| **系统自适应流转** | 跟随澎湃 OS 控制中心 | 与系统播控卡片同步 | 澎湃 OS 用户 |

---

## 🛠️ 技术架构（v5.3.11.2）

```text
[ 小米手机 HyperOS ]
  ├── CarWith (com.miui.carlink)
  │     └── 原生 VirtualDisplay 独立副屏 (1280x720)
  │
  ├── LSPosed ── Tesla CarWith Box (HookEntry)
  │     ├── UsbManager Hook → 虚拟 AOA 有线通道 (127.0.0.1:20245)
  │     ├── ICCOA 握手 / CarlinkService 自动确认 / 防断开
  │     ├── PixelCopy 单路零分配抓帧推流
  │     └── SystemUI 声音流转注入 (虚拟车机 / 车载蓝牙 / 本机)
  │
  └── Tesla CarWith Box APP (TeslaBridgeService 前台常驻)
        ├── BridgeServer：HTTP/WebSocket 串流 (8080)、Web Audio PCM
        ├── ICCOA 服务端：Auth 57209 / Control 57219 / UIBC 4321 / RTSP
        ├── 内置 DNS (t.carwith.com → 101.200.208.6)
        ├── RootController：iptables 80/53 重定向（一次授权）
        └── TouchInject：多屏多点触控注入
              │
              ▼ Wi-Fi 热点
[ 特斯拉车机浏览器 Chromium ]
  └── http://t.carwith.com (HTML5 + Web Audio API)
```

### 源码目录

```text
CarWithVirtualizer/
├── build_apk.py                      # 无 Gradle 构建脚本 (javac + d8 + aapt2 + apksigner，路径需按本机修改)
├── tools/TouchInject.java            # assets/ti.dex 的源码（app_process 触控注入器）
└── src/main/
    ├── AndroidManifest.xml
    ├── assets/                       # xposed_init、ti.dex、网页端 webroot
    ├── res/                          # LSPosed 作用域、通知布局
    └── java/com/tesla/carwith/
        ├── BridgeServer.java         # 串流 / ICCOA / DNS / 音频服务端
        ├── RootController.java       # Root 授权与 iptables 重定向
        ├── CarlinkAudioCapture.java  # 音频采集
        └── virtualizer/
            ├── HookEntry.java        # LSPosed 入口
            ├── MainActivity.java     # 控制中心
            ├── TeslaBridgeService.java
            └── DisconnectReceiver.java
```

> 旧版（v5.2，KSU 模块 + CarLifeVehicle 方案）的源码仍保留在 Git 历史与 [5.2.2.1 Release](../../releases/tag/5.2.2.1) 中。

---

## ❤️ 支持与赞赏

如果你觉得这个项目好用，为你省下了购买数百元投屏盒子的费用，欢迎自愿打赏作者一杯热咖啡 ☕，支持后续持续维护与更新！

<p align="center">
  <img src="docs/images/sponsor_qr.png" alt="微信赞赏码" width="300"/>
  <br/>
  <sub>"感谢支持😊" —— 一缕微光 的赞赏码</sub>
</p>

- **作者**：一缕微光
- **交流反馈 QQ**：867836055
- **官方交流 QQ 群**：1127899055
- **Bug 反馈**：欢迎在 GitHub Issues 提交问题并附带手机型号、系统版本与日志。

---

## 📄 免责声明

1. 本项目仅供技术研究与交流使用，作者不对任何因使用本软件造成的手机异常、行车事故或车辆质保影响承担连带责任。
2. 行车期间请遵守交通安全法规，切勿在驾驶过程中操作车机屏幕。
