# y700-pilot · 双屏遥控领航

Y700（联想 ZUI，平板 + 外接显示器）专用的**纯输入路由与遥控增强**项目。

> **一句话定位：ZUI 管显示和桌面，Pilot 只管外设控制（第一版优先遥控器，手柄后续接入）。**

## 1. 为什么做这个项目

前两个项目 `y700-extend-cast` 与 `y700-desk` 尝试替代 ZUI 桌面（`HOME` / `SECONDARY_HOME`）、接管或干预 HDMI 输出与投屏模式后，反复撞上联想 ZUI 在投屏/桌面/窗口管理层深度定制带来的系统性问题：

- 投屏稳定性、切模式 Watchdog、SurfaceFlinger / 高通 HWC 崩溃；
- 内外屏闪屏、ZUI 白条 `Taskbar_dp`、freeform 52px 标题栏、手势 Quickstep 失效；
- 跨屏任务错位、窗口层级与焦点互相干扰。

这些问题根子在 ZUI 闭源系统链路，投入大量尝试后无法根治。与此同时，**基于实体遥控器的输入拦截、跨屏定向路由与模拟鼠标却非常成功**。

因此 `y700-pilot` 重新划定边界：

- **不取代** ZUI 桌面（不声明 `HOME` / `SECONDARY_HOME`）；
- **不拦截、不接管** HDMI / 投屏输出，不改 `pc_mode` / 镜像扩展键值，不做 VD 二次投送；
- **不抓帧回显**，不做小窗监视、任务栏、跨屏窗口管理；
- **外设输入控制**：守护独占当前启用外设的输入节点（第一版为遥控器），把按键/模拟鼠标准确路由到目标屏；App 只负责统一配置。手柄作为规划内的第二类外设预留输入适配边界，后续阶段接入。

## 2. 架构概览（App + 单 root 守护 两步走）

```text
┌──────────────────────────────────────────┐
│  Pilot App (com.y700.pilot)              │
│  普通 LAUNCHER 应用，不是 HOME            │
│  - 遥控器路由总开关                        │
│  - 守护存活状态、外屏连接只读胶囊            │
│  - 图标透明度滑杆（20%～100%）             │
│  - 息屏挂机一次性触发（不做状态反显）        │
│  - 旁路充电开关（反显旁路/充电/功率）        │
│  - 拉起/停止 root 守护、异常态重新拉起       │
└───────────────┬──────────────────────────┘
                │ ① root 拉起/停止守护（setsid app_process）
                │ ② 原子写配置文件（App 写 / 守护只读）
                ▼
┌──────────────────────────────────────────┐
│  PilotDaemon（root app_process 常驻）     │
│  - EVIOCGRAB 独占小米遥控器 evdev 节点     │
│  - 目标屏管理：长按 ≡ 切换主屏 / 外屏       │
│  - 外接屏窗口布局盘：长按房子呼出 3×3 布局   │
│  - 原生透传：定向 setDisplayId 注入按键     │
│  - 模拟鼠标：PointerEngine + 自绘光标      │
│  - 右上角双形态角标：原生遥控 / 模拟鼠标     │
│  - SurfaceControl 图层：SF linkToDeath 隔离│
└───────────────┬──────────────────────────┘
                ▼
       ZUI 原生平板桌面 + ZUI 原生外屏桌面 / 第三方 App
```

## 3. 当前状态

- **UI 设计稿**：`ui/app-design.html`（在线预览：https://4mtkyj3s5fqg5.doubao.link/app/app_17mya2hb81u ，`app_id=app_17mya2hb81u`，更新用 `lark-cli html +publish --file-path ./app-design.html --app-id app_17mya2hb81u`）。v0.2 范围：跨屏路由大开关、守护存活、角标透明度、息屏挂机触发、旁路充电开关（旁路/充电/功率反显）+「更多配置」预留区；遥控器按键固定不做自定义界面。
- **2026-12-30**：仓库初始化完成；用户拍板默认规则与「外设含遥控器与手柄、第一版优先实现并稳定遥控器（手柄后续接入）、全新刷机环境」边界。架构原型浏览页：`ui/architecture.html`（App ↔ 守护协作与路由开/关动作），**架构与 UI 设计稿均已定稿**。
- **2026-12-30 编码进展**：M1 工程骨架与最小守护（commit `4174176`）、M2 模拟鼠标与右上角角标（commit `5d8eeb1`）、M3 第一版极简 App UI（`MainActivity` + `Widgets`，横竖屏双布局，按 `ui/app-design.html` 实现）均已完成本地 `build.bat` 编译与真机装机联调；后续完成操控方式全应用自由切换（桌面不再特殊处理）、鼠标方向键点按/长按手感优化、外接屏桌面自由窗口真全屏入口，以及 v0.2 的**息屏挂机一次性触发**与**旁路充电开关（旁路/充电/功率反显）**，均已在真机验证。
- **外接屏窗口布局盘（2026-12-30 新增）**：目标屏为外接屏且前台是 ZUI 桌面 freeform 窗口时，长按房子呼出 3×3 布局盘（设计稿 `ui/layout-palette.html`）：方向键选格、OK 应用、返回取消、盘内房子=全屏↔还原、5 秒无操作自动收起；可把前台自由窗口直接设置为半屏 / 四分之一屏等 8 个预设区域（中心格为桌面沉浸全屏↔还原），盘内长按 ≡ / ‹ 不响应，音量/电源仍全局透传。内置屏或非 freeform 窗口长按房子保持原全屏切换行为。
- **隔空手势（2026-12-31 新增，正式 App 集成）**：主界面新增「隔空手势」卡片（设计稿 `ui/gesture-pause-design.html` v0.2，在线预览 `app_17n0eezmhq4`）：一个总开关 + 同一前置摄像头，支持①张开手掌保持约 0.6 秒 → 媒体播放/暂停、②食指绕指根顺时针/逆时针约一圈 → 媒体音量 ±1 档。由 `GestureControlService` 前台服务承载（`gesture_enabled` 持久化），App 退出后后台持续识别；右上角悬浮状态胶囊空闲隐藏，仅在真正进入手势（张掌连续命中约 160ms 或食指累计旋转约 0.10rad）与触发时短暂出现并自动消失，胶囊按内容收窄贴右上角；音量触发后显示数字音量卡片，音量走 `flags=0` 不弹系统音量条，避免投屏画面变暗。
- 架构原型在线浏览页（app_id `app_17my8zcyqe6`）：https://4mtkyj3s5fqg5.doubao.link/app/app_17my8zcyqe6
- 下一步：用户审阅架构原型确认配合逻辑 → 进入交互与 UI 设计评审 → 编码。

## 4. 文档导航

- [`AGENTS.md`](AGENTS.md)：后续所有开发/Agent 必须遵守的硬约束、工具链、已验证输入机制与红线。
- [`docs/architecture-v0.1.md`](docs/architecture-v0.1.md)：详细架构、目标屏模型、按键映射、配置协议、守护生命周期。
- [`docs/upstream-assets.md`](docs/upstream-assets.md)：从 `y700-desk` / `y700-extend-cast` 复用哪些类与结论、删掉哪些耦合。
- [`docs/roadmap.md`](docs/roadmap.md)：分阶段推进计划与每阶段验收标准。

## 5. 代码与仓库约定

- 包名：`com.y700.pilot`
- 本地仓库：`D:\WORK\Y700\module\y700-pilot`
- 远端仓库：`git@github.com:zhiyuedaren/y700-pilot.git`（HTTPS：`https://github.com/zhiyuedaren/y700-pilot`）
- 姊妹仓库（**只读参考，不再修改、不再装机运行**）：
  - `D:\WORK\Y700\module\y700-desk`
  - `D:\WORK\Y700\module\y700-extend-cast`
