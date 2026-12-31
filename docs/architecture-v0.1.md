# y700-pilot 总体架构设计 v0.1（思路对齐稿，代码未动）

> 日期：2026-12-30 ｜ 状态：初始化思路文档，待用户审阅拍板后进入交互与 UI 设计。

## 1. 设计原点：把“稳定的控制”与“不稳定的显示替代”彻底解耦

旧项目已证明两件事：
1. 替代 ZUI 桌面（`HOME`/`SECONDARY_HOME`）、干预 HDMI/投屏拓扑、隐藏白条、处理窗口模式，会深度踩进 ZUI 闭源定制的显示/窗口状态机，投屏稳定性与闪屏问题无法靠外部 App 根治。
2. 基于 `EVIOCGRAB` 的小米遥控器独占、守护内定向按键注入（`InputManagerGlobal` + `setDisplayId`）、守护内模拟鼠标（`PointerEngine`）与 `SurfaceControl` 角标/光标，**独立可用且成功率很高**——因为它们不依赖我们的桌面在前台，甚至不依赖我们的桌面被安装。

`y700-pilot` 只把第二部分做成一个边界极小、职责单一的产品：**ZUI 负责它最擅长的原生投屏与两块屏桌面，Pilot 负责让用户手里的遥控器舒服地控制这两块屏。**

## 2. 明确的范围边界

| 维度 | 包含（In Scope） | 明确不做（Out of Scope） |
| --- | --- | --- |
| 桌面 | 原生使用 ZUI 平板桌面与外屏桌面 | 声明 `HOME`/`SECONDARY_HOME`、禁用 ZUI launcher、画自己的桌面 |
| 投屏 | 被动感知“当前有没有物理外接逻辑屏”以决定能否切去外屏 | 切镜像/扩展、写 `pc_mode`、拦截 HDMI、创建 VD、投送画面 |
| 遥控器路由 | grab 小米遥控节点；主屏/外屏目标切换；按键定向注入目标屏 | 改蓝牙协议、全局断蓝牙改键位、监听但不独占节点 |
| 模拟鼠标 | 方向移动光标、OK 点击/长按拖动锁、`≡` 滚动锁/横滑、按 App 记忆、TV/非 TV 自动默认 | **手柄第一版功能（后续阶段接入）、改系统指针设置** |
| 视觉反馈 | 右上角双形态小图标（原生遥控 / 鼠标组合图标）、自绘三态光标；图标样式/透明度/大小可配 | 底部情境提示长条（那是自家桌面 UI，不再做）、大悬浮窗 HUD |
| 快捷键 | 长按 `≡` 切目标屏、长按 `‹` 0.6s 切模式为基础默认，映射可在 App 配置 | 劫持电源/音量、语音键默认留空（后续可配置） |

## 3. 进程与模块划分

### 3.1 App 进程（`com.y700.pilot`，普通应用）
- 唯一 Activity：`MainActivity`（`MAIN` + `LAUNCHER`，无 `HOME` 类别），负责：
  - **首页总览**：守护运行状态、是否已持有 grab、当前总开关、当前目标屏（平板 / 外接屏）、Root 授权引导（提示去 KernelSU 管理器给 `com.y700.pilot` 开权限）。
  - **路由与按键设置**：总开关、目标屏策略（手动锁定 / 触屏跟随）、长按/短按映射配置（首批开放已验证的安全项）。
  - **鼠标与模式规则**：默认策略（`auto`：Leanback TV 默认原生、其余 App（含桌面）默认鼠标；或全原生 / 全鼠标）、按应用查看与修改单独覆盖（列表页可直接点 App 改“跟随默认 / 强制原生 / 强制鼠标”）。
  - **角标与光标外观**：角标开关、透明度滑杆、大小档位、显隐时机（常显 vs 仅遥控活跃时显示）、光标速度倍率/空闲隐藏时间。
  - **诊断与维护**：一键启动/停止守护、一键释放遥控器（紧急恢复原生输入）、查看最近 N 行守护日志、导出诊断信息。
- **App 不做的事**：不自己画角标或光标悬浮窗（统一由守护画，保证压在第三方 App 之上且不依赖 App 存活）；不持有 grab；不跑投屏/抓帧逻辑。

### 3.2 Root 守护进程（`PilotDaemon`，独立 `app_process` 常驻，uid=0）
- 入口 `public static void main(String[] args)`，从 APK `classes.dex` 加载（`CLASSPATH=<sourceDir>`），与 App 共享同一份字节码但完全独立进程运行。
- 核心子模块：
  1. **`GrabLoop`（遥控节点读取）**：动态扫描名字含「遥控 / remote」的输入节点 → `EVIOCGRAB` → 阻塞读 `input_event`。拔出/蓝牙休眠重连（`ENODEV` 或 read 异常）时关闭 fd、清按键状态与定时器，低频重扫重 grab。
  2. **`KeyRouter`（路由状态机）**：处理长短按计时（`≡` 520ms、`‹` 600ms、房子短按/预留长按），维护 `targetDisplayId`，决定每个内核键走“原生定向透传 / 鼠标引擎 / 本地消费 / 全局透传”。
  3. **`PointerEngine`（精简复用）**：光标插值移动、加速步进、滚轮、横滑分段、拖动锁、触点安全 `UP` 复位、`modes/<pkg>` 模式判定。删除所有与自家 `DeskView`/`MainActivity`/`monitor_full`/`ModeController` 相关的耦合分支。
  4. **`OverlayLayers`（角标与光标图层）**：`SurfaceControl` 纯几何绘制 + `TRUSTED_OVERLAY`（光标）+ SF `linkToDeath` 隔离 + 8s 熔断 + 惰性事务。
  5. **`ConfigWatcher`（配置热加载）**：每 500ms 检查配置文件 `mtime` 与 per-app 覆盖目录变更，原子读取最新快照应用到内存（透明度、快捷键等热加载）。总开关 OFF 由 App 直接走停止守护进程流程，守护不进入 OFF 待命态。
  6. **`LifecycleLock`（单实例锁）**：`mkdir` 原子锁 + pid 文件（核对 `/proc/<pid>/cmdline`）+ stamp（APK mtime）。锁目录消失时主循环 1.5s 内自检并优雅退出（便于脚本安全停守护）。

## 4. 目标屏（操控权）模型——不需要感知投屏也能准确工作

### 4.1 三种概念分开
- **外接屏在线与否**：`DisplayManager.getDisplays()` 动态枚举 `displayId != 0` 且非 `FLAG_VIRTUAL` 的物理外接屏。找不到则当前只有 `0`（平板屏）可操作；找到则外屏 `extId` 为该值。镜像模式下若不产生独立非 0 外屏，则自然只有 `0`。
- **系统输入焦点屏（`FocusedDisplayId`）**：从 `dumpsys input` 读取，**只作参考**，不作硬路由依赖（弹窗、音量条、插线动画都可能临时改变它）。
- **守护操控目标屏（`targetDisplayId`）**：Pilot 的核心状态，默认 `0`（平板）或按用户上次设置恢复；**长按 `≡`（≥520ms）在 `0` 与外屏 `extId` 之间来回切换**。按键定向注入、光标绘制、右上角角标全部以 `targetDisplayId` 为准。

### 4.2 为什么以“守护目标屏”为主而不是“系统焦点屏”为主
- 定向注入的按键带 `setDisplayId(targetDisplayId)`，落点是**目标屏当前的焦点窗口**。只要目标屏上有正常前台窗口，键就会准确落到那块屏，不受另一块屏上的短暂系统提示影响。
- **角标位置 = 操控权可视契约**：角标在哪块屏右上角，方向/OK/返回和光标就在哪块屏生效。切换时角标立即跳到另一块屏（可配短暂高亮反馈），用户零学习成本。

### 4.3 外屏消失与异常保护
- 发现外屏 `extId` 离线而 `targetDisplayId == extId`：先 `PointerEngine.resetTransientExternal("ext_lost")` 补 `UP` 释放触点/退出子态 → `targetDisplayId` 回落 `0` → 角标/光标立即切到平板右上角。
- 手动切目标屏前同样先调用 `resetTransientExternal("target_switch")`，防止拖动锁/横滑中途换屏造成触点粘死。

### 4.4 目标屏策略（App 可配，默认 `manual`）
- **`manual`（默认，推荐）**：目标屏只由长按 `≡`（或 App 上的目标屏切换按钮）改变；手指触屏不打乱目标屏，只隐藏光标与角标（角标若设常显则只隐藏光标）。
- **`follow_touch`（可选）**：只读监听内屏触摸节点 `BTN_TOUCH`（不 grab，纯旁路只读）时，若手指触屏则将目标屏同步回 `0`（或读取到的 `FocusedDisplayId`），方便“手点平板、遥控立刻管平板”的混合使用习惯。

### 4.5 首批需要真机实测确认的输入问题（M1 验收项）
1. 对 display `0` 和外屏 `extId` 分别 `setDisplayId` 注入方向/OK/返回：ZUI 原生两屏桌面与第三方 App 的焦点框是否都正常响应。
2. display `0` 弹出系统权限/确认对话框并占住全局焦点时，发往 `extId` 的按键是否会被截走；若会，缓解策略为：检测到系统弹窗包（`packageinstaller` / `permissioncontroller`）短暂占据全局焦点时临时把 `targetDisplayId` 指向弹窗所在屏并在日志/角标提示，或房子/返回提供兜底。
3. 房子键短按：在原生 ZUI 下对 `KEYCODE_HOME(3)` 做 `setDisplayId(targetDisplayId)` 注入，验证 ZUI 是否回到**目标屏**自己的桌面；若 ZUI 把 HOME 强制路由回 display 0，则备选 `input -d <target> keyevent KEYCODE_HOME` 或按目标屏显式拉起系统 ZUI 桌面组件（**绝不拉起自家 Activity**）。
4. 原生模式下 `InputTracker` / ZUI 焦点变暗问题：旧项目发现部分桌面根 View `focusable=true` 时退出 touchMode 会叠黑纱；原生 ZUI 桌面若出现类似变暗，记录现象，属于 ZUI 自身行为不在 Pilot 内强行改 View 属性。

## 5. 按键默认映射与逻辑动作解耦（下表仅为当前遥控器默认配置，不写死进架构）

**架构原则（2026-12-30 用户强调）**：架构与 KeyRouter 核心**不硬绑特定遥控器型号或物理键码**。输入层读到物理按键码后先经可配置的 `keymap` 映射成**逻辑动作**（`SWITCH_TARGET` 切目标屏、`TOGGLE_POINTER` 切原生/鼠标、`HOME` 回主页、`BACK`、`MENU` 等），KeyRouter 只对逻辑动作做状态机处理。以后调整快捷键或适配其他遥控器，只需在 App 里改映射配置，不改路由核心代码。下表仅是首版小米遥控器的默认映射：

| 实体键 | 原生模式（默认） | 模拟鼠标 · 普通态 | 鼠标 · 滚动锁 | 鼠标 · 拖动锁 |
| --- | --- | --- | --- | --- |
| 方向环（103/108/105/106） | DPAD 定向注入目标屏 | 移动光标（点按步进、按住加速） | 上下滚页面、左右横滑当前行 | 按住触点移动/拖拽 |
| OK 短按（28） | ENTER 定向注入目标屏 | 左键点击（触摸短点 + 涟漪） | 不点击（防误触） | 放下（补触点 UP） |
| OK 长按（0.45s） | 透传系统长按或 ENTER（沿用旧原生行为实测微调） | 进入拖动锁（保持触点 DOWN） | 不进入 | — |
| 返回 `‹` 短按（158） | BACK 定向注入目标屏 | BACK（普通态） | 退出滚动锁（不触发返回） | 取消拖动（补 UP/CANCEL） |
| 返回 `‹` 长按（0.6s） | **切换当前前台 App 的原生/鼠标模式并记忆** | 同左（切回原生） | 同左（先安全复位） | 同左（先安全 UP） |
| `≡` 短按（127） | `KEYCODE_MENU` 定向注入目标屏 | 切换滚动锁定 | 退出滚动锁定 | 忽略（防拖半截误切） |
| `≡` 长按（0.52s） | **切换操控目标屏（平板 ↔ 外屏）** | 同左（先安全复位鼠标子态） | 同左 | 同左（先安全 UP） |
| 房子短按（102/172） | 回目标屏桌面（具体注入路径见 §4.5-3 实测） | 同左（先复位鼠标子态） | 同左 | 同左（先安全 UP） |
| 房子长按 | **外接屏自由窗口呼出窗口布局盘**（3×3 预设：半屏/四分之一屏/全屏↔还原）；内置屏或非 freeform 窗口保持「切全屏 ↔ 非全屏」：先将焦点落回目标屏前台 App，非全屏注入官方 `Win+↑`，已全屏注入 `Win+↓`（只注入官方组合键，不改窗口参数/不重启任务）；桌面与 SystemUI 忽略 | 同左（先安全复位鼠标子态再执行） | 同左（先退出滚动锁） | 同左（先安全取消拖动） |
| 音量± / 静音 / 电源 | **原样注入，不设 `displayId`，走系统全局默认** | 同左 | 同左 | 同左 |
| 语音键（63） | 第一版留空（本地消费，不弹系统助手，后续在「更多配置」开放） | 同左 | 同左 | 同左 |

### 5.1 房子长按全屏切换（`Win+↑` / `Win+↓` 官方快捷键复用说明，2026-12-30 拍板）

来源：旧仓 `../y700-desk/src/com/y700/desk/ExtAppLauncher.java`（`injectFullscreenShortcut`）与 `../y700-desk/AGENTS.md` 第 122～125 行真机已验证结论。

- **场景边界**：外屏第三方 App 仍由 ZUI 原生方式打开，Pilot **不做打开默认全屏、不接管启动**（不用 `am start --windowingMode`、不 `removeTask`、不 `force-stop`、不调 `setWindowingMode` / `applyTransaction`）。用户需要时**手动长按房子键**切换。
- **为什么是 `Win+↑` 与 `Win+↓` 两个键**：联想官方在 `PhoneWindowManager.interceptSystemKeysAndShortcuts` 中拦截 **左 Meta（117）+ 方向键（19/20）**（条件 `action==DOWN`、`isMetaPressed() && !isCtrlPressed()`、`enableOvBase`），走 `StatusBarManagerInternal.moveFocusedTaskToFullscreen(getTargetDisplayIdForKeyEvent(event))` → SystemUI 内部 `enterFullscreen(actionType=2)` 链路。
  - **`Win+↑`（117 + 19）是单向进全屏且幂等**：freeform 小窗按一次铺满全屏；已全屏窗口再按一次仍保持全屏，**不会弹回小窗**。因此单靠 `Win+↑` 无法来回切换。
  - **`Win+↓`（117 + 20）是配套切回非全屏（小窗）的快捷键**（`../y700-desk/AGENTS.md` 明确记录）。二者同属联想官方 Win+方向键窗口布局组合键族（内部功能码 `800~804` 也可对应，首版优先用已验证的 `117+19/20`）。
- **长按房子键执行步骤（守护本地动作 `TOGGLE_FULLSCREEN`，全程吞掉原始房子键长按、不透传 home 事件）**：
  1. 只在 `route_enabled=true` 且守护存活时响应（OFF 时守护不存在，房子键本来就是原生）；目标屏取当前 `targetDisplayId`。
  2. 查目标屏当前顶层非系统任务（`ActivityTaskManager.getService()` → `getAllRootTaskInfosOnDisplay(target)`，root 下可用，老代码 `findPkgTasks`/`taskPkg`/`isFullscreen` 直接复用）。若顶层是 ZUI 桌面 / SystemUI / Pilot 设置页或任务为空 → **忽略，不执行全屏快捷键**（保护桌面窗口不被误改）。
  3. **焦点落到该 App**：对该 task 调用 `ActivityManager.moveTaskToFront(taskId, 0)`（同屏置顶聚焦，不跨屏搬动），短延时约 120～150ms 让窗口焦点就绪。若当前模式是鼠标滚动锁/拖动锁，先安全复位并补 `UP`。
  4. **判断当前窗口模式**：读取该 task 的 `configuration.windowConfiguration.mWindowingMode`（`1` = `WINDOWING_MODE_FULLSCREEN`，老代码 `isFullscreen` 已有反射实现）。
     - 非全屏（如 freeform）→ 注入 **`Win+↑`**
     - 已全屏（`windowingMode == 1`）→ 注入 **`Win+↓`**
     - 读取模式异常时兜底：发 `Win+↑`（保证常用诉求「变全屏」优先，后续真机微调兜底策略）。
  5. **组合键注入细节（必须严格按时序成组发送，不可 `input keyevent 117 19` 拆成两次单按）**：`InputManagerGlobal.getInstance().injectInputEvent(ev, 0)`，每个 `KeyEvent` 反射 `setDisplayId(targetDisplayId)`、`source = InputDevice.SOURCE_KEYBOARD`、`deviceId` 选非虚拟且 `supportsSource(SOURCE_KEYBOARD)` 的真实键盘设备：
     - `117 ACTION_DOWN`（`metaState = META_META_ON | META_META_LEFT_ON`）→ 延时 40ms
     - `19`（或 `20`）`ACTION_DOWN`（同 metaState）→ 延时 70ms → `ACTION_UP`（同 metaState）→ 延时 40ms
     - `117 ACTION_UP`（`metaState = 0`）。节流防抖：500ms 内重复长按只执行一次。
- **M1 真机验证点**：① `Win+↓`（20）在新刷系统的当前 ZUI 版本上是否确实切回 freeform 小窗（老代码注释记录快捷键映射，需在本次新系统上实拍确认）；② 注入后从 focus 到窗口铺满/缩回的耗时与有无闪屏（预期只由 SystemUI 内部 transits 执行，不应出现旧桌面替代那种闪屏）；③ 平板内置屏 `displayId=0` 在非 `enableOvBase` 状态下是否忽略该组合键（忽略则无副作用）；④ 若鼠标模式下长按房子键，确认光标不被误点或残留触点。

### 5.2 外接屏桌面模式真全屏（Desktop Immersive，2026-12-30 补充）

ZUI 外接屏处于桌面模式时，应用以 freeform 窗口运行；`Win+↑` 只会进入 maximized freeform（仍保留标题栏 / 顶部状态栏 / 底部任务栏），并非无上下条的真全屏。反编译 `ZuiSystemUI` 确认：

- 真全屏由 `DesktopImmersiveController` 管理，唯一进入状态改动是 `DefaultWindowDecorationActions.onImmersiveOrRestore(task)`：`setIsDesktopImmersiveChange(true)` + `Transitions.startTransition(6, wct, DesktopImmersiveController)`；进入后任务 bounds 铺满整块外接屏，标题栏/状态栏/任务栏全部隐藏。
- 键盘手势 `Win+↑ / Win+↓` 对应的 `DesktopModeWindowDecorViewModel` 分支在非沉浸态只调用 `onMaximizeOrRestore`（不会进入桌面沉浸）；沉浸态下 `Win+↓` 可触发退出。
- 与用户点击标题栏右上角「全屏/桌面沉浸」按钮等效的守护实现（不修改系统源码/ZUI 桌面，也不调用 `setWindowingMode` / `applyTransaction`）：
  - 仅当 `targetDisplayId != 0` 且该屏顶层任务 `mode=freeform` 时启用：守护解析 `dumpsys activity activities` 中该 Display 段顶层任务（taskId、`mode`、`mBounds`）与 Display 实际像素尺寸/densityDpi。
  - 任务 bounds 未覆盖整屏（标题栏可见）：按任务 bounds 右上角相对坐标（ZUI 标题栏按钮自右向左为关闭/最大化/桌面沉浸/最小化，桌面沉浸按钮中心约在右边界 - 98dp、上边界 + 20dp，按 densityDpi/160 换算像素）向目标屏注入一次 `SOURCE_TOUCHSCREEN` 短点（DOWN 55ms UP），点击 ZUI 官方标题栏全屏按钮进入桌面沉浸。
  - 任务 bounds 已覆盖整屏（沉浸态）：向目标屏注入 `Win+↓` 退出桌面沉浸，回到带上下条的 freeform 窗口。
  - 该触摸仅用于点击 ZUI 窗口标题栏系统按钮，不用于跨 App 切换焦点或点击应用内容；桌面/SystemUI/Pilot 自身仍忽略。其他场景（内置屏、非 freeform 任务或顶层任务解析失败）保持原 `Win+↑` / `Win+↓` 逻辑。

### 5.3 外接屏窗口布局盘（2026-12-30 新增，设计稿 `ui/layout-palette.html`）

- **呼出条件**：目标屏 `targetDisplayId` 为当前外接屏（`!= 0`）且该屏前台是未忽略的 freeform 任务；内置屏、桌面/SystemUI/Pilot 自身或非 freeform 窗口沿用 §5.1/§5.2 的旧全屏切换/忽略逻辑。
- **盘内按键**：方向键按 3×3 屏幕方位移动高亮（长按连发按 140ms 节流）；OK 应用当前选中格并关闭布局盘；返回取消；盘内再按房子键 = 全屏 ↔ 还原（直接复用 §5.2 全屏逻辑）；长按 `≡` 切目标屏、长按 `‹` 切鼠标模式在盘内禁用（`≡`/语音本地消费并刷新超时计时）；音量/静音/电源键仍由 KeyRouter 全局原样透传；5 秒无操作自动收起。呼出用的长按房子松手 UP 以及盘内按键在关闭盘后的 UP/连发由路由器吞掉，避免向 App 注入孤立事件。
- **3×3 预设**：中心格为全屏 ↔ 还原（复用 §5.2 桌面沉浸/`Win+↓`）；其余 8 格（左上/上/右上/左/右/左下/下/右下）通过系统隐藏调试命令 `am task resize <taskId> <l> <t> <r> <b>` 直接设置外接屏 freeform 任务 bounds，不改窗口拓扑、不调用 `setWindowingMode`/`applyTransaction`。
- **安全工作区**：外接屏 2560×1440 下实测安全区为 `(5,34)-(2555,1379)`；公式按分辨率等比：`side=max(4,round(W*5/2560))`、`top=max(20,round(H*34/1440))`、`bottomInset=max(30,round(H*61/1440))`；半屏取工作区中线对半，四分之一屏取对应半宽半高。
- **沉浸态处理**：ZUI 桌面沉浸态直接 resize 会残留沉浸状态、退出沉浸时 bounds 被恢复，因此选非中心格且原任务为桌面沉浸态时，先注入 `Win+↓` 退出沉浸并轮询确认，再解析实时 taskId 执行 `am task resize`；执行后轮询 `dumpsys activity activities` 校验新 bounds（±12px），首条命令未生效时原地重试 1 次；成功/失败在布局盘底部以 1.5s toast 反馈（预渲染 PNG 文字贴图，由 `tools/gen_layout_assets.py` 生成到 `app/assets/layout/`，运行时仅 `drawBitmap`，不使用 `drawText`/`Typeface`）。
- **图层与生命周期**：布局盘与 toast 为独立 `SurfaceControl` 图层（z 序 3000000/3000001，`TRUSTED_OVERLAY`，仅本地释放句柄、遵循 SF 失效与熔断铁律），所有图层字段只在 overlay 单线程执行器读写；目标屏变化/外接屏丢失/遥控断开/守护退出时自动关闭并隐藏 HUD。

**原则：App 配置与守护学习记忆分开存；一律原子写（写同目录 `.tmp` 后 rename），守护只读 App 配置，不用 SharedPreferences 跨进程共享。**

### 6.1 App 拥有的全局配置：`files/config.properties`
- 路径：`/data/user/0/com.y700.pilot/files/config.properties`（App 用自己的进程直接写，无需 root；写后确保文件权限守护 root 可读即可，root 天然可读）。
- 守护 `ConfigWatcher` 每 500ms 检查 `mtime`，变化则整体读入不可变快照 `PilotConfig` 替换 volatile 引用；解析失败的键保留上一次有效值并打日志。
- 初始字段（具体命名编码时可微调，文档同步）：

| 键 | 默认值（草案） | 说明 |
| --- | --- | --- |
| `route_enabled` | `true`（持久化用户总闸意图） | 由 App 写。`true` = App 打开时应保证守护在跑（死了自动拉起）；`false` = App 拨关时已把守护进程彻底切断，守护不在后台待命。守护启动时读取初始配置，运行期无需靠它自杀 | 
| `target_policy` | `manual` | `manual` / `follow_touch` |
| `pointer_default_mode` | `auto`（用户已拍板 A） | `auto`（Leanback TV 原生、其余 App（含桌面）默认鼠标）/ `all_native` / `all_pointer`；仅 `com.y700.pilot` 自家设置页强制原生（保留 D-pad 焦点导航），ZUI 桌面、SystemUI 等不再强制原生，均可长按 `‹` 自由切换并在 `modes/<pkg>` 记忆 |
| `back_long_action` | `TOGGLE_POINTER` | `TOGGLE_POINTER` / `NONE`（预留 `TOGGLE_TARGET` 等可配置快捷键） |
| `menu_long_action` | `SWITCH_TARGET` | `SWITCH_TARGET` / `NONE` |
| `menu_short_native_action` | `MENU` | 原生模式短 `≡`：`MENU`（默认） |
| `house_short_action` | `HOME_TARGET` | `HOME_TARGET` / `NONE`（房子键行为后续可按需扩展） |
| `pointer_speed_scale` | `1.0` | 光标移动速度倍率（0.5~2.0） |
| `cursor_idle_hide_ms` | `5000` | 光标空闲隐藏毫秒（只藏光标不改模式） |
| `badge_enabled` | `true` | 是否显示右上角模式角标 |
| `badge_opacity` | `0.92` | 0.2~1.0，`Transaction.setAlpha` 直接调，不重绘位图 |
| `badge_scale` | `1.0` | 0.7~1.5 缩放系数（基准位图 112px，物理像素按目标屏尺寸缩放） |
| `badge_visibility` | `always`（用户已拍板 A：常显） | `always`=路由开启时常显当前目标屏模式图标（角标位置即操控目标屏，所见即所得） |

### 6.2 每 App 模式覆盖：`files/modes/<包名>` 小文件
- 目录：`/data/user/0/com.y700.pilot/files/modes/`。
- 内容一行：`pointer`（强制鼠标）或 `native`（强制原生）；**文件不存在 = 跟随全局默认策略**。
- **为什么一 App 一个文件而不是共用一个 `pointer_apps.txt`**：App 设置页改某个 App、守护长按 `‹` 改另一个 App 时，各写各的小文件（原子 rename），**彻底避免两个进程 read-modify-write 同一个大文件互相覆盖**。守护维护内存 `ConcurrentHashMap` 缓存并监听目录 mtime 刷新。
- 守护长按 `‹` 写入逻辑与旧版一致：若切换结果等于当前自动默认值 → 删除该文件（回归自动默认）；否则写 `pointer` 或 `native` 文件并 `chown` 为 App uid（方便 App 直接读取展示，App 本身读自己的 files 目录无需 chown 也能读，chown 保持整洁一致）。
- 迁移旧记忆：如用户需要，可在首次启动时提供“从旧 y700-desk 导入 `pointer_apps.txt`”按钮（可选，不默认自动导）。

### 6.3 守护 → App 运行状态回执：`files/daemon_status.properties`
- 方向严格单向：**`config.properties` 只能由 App 写、守护读；`daemon_status.properties` 只能由守护写、App 读**。App 看守护真实状态不靠“猜”，也不靠 SharedPreferences。
- 守护在状态变化时立即写、平稳期每 1s 刷新一次 `heartbeat_ms`（原子 tmp+rename 写入 App `files/` 目录）。
- 字段（草案）：`pid`、`stamp`（APK `sourceDir.lastModified()`）、`heartbeat_ms`、`grab_state`（`GRABBED` / `REMOTE_DISCONNECTED` / `GRAB_FAILED`）、`grab_node`（如 `/dev/input/event10`）、`target_display_id`、`target_pkg`、`pointer_mode`（`native` / `pointer`）、`last_error`。
- App 判定守护健康：读 `daemon_status.properties` 看 `heartbeat_ms` 距当前 < 3s 且 `stamp` 等于当前 APK mtime；不依赖 App 有 root 去读 `/proc`。

## 7. 守护生命周期与开关层级（2026-12-30 用户最终拍板）

### 7.1 核心原则：守护生命周期跟「总开关」走，不跟 App 窗口走
1. **Root 前提（用户负责）**：用户在 KernelSU 管理器给 `com.y700.pilot` 开超级用户授权；首次授权后彻底关闭并重新打开一次 App，使挂载命名空间包含 `/system/bin/su`。App 所有拉起/停止守护操作均通过后台线程执行 `su 0 -c ...`（带超时），不在主线程阻塞。
2. **App 打开自动检测，死了就拉起（限总开关 ON）**：App `onCreate`/`onResume` 检查守护 pid 存活、心跳新鲜度（<3s）与 APK `stamp`。当 `route_enabled=true` 而守护未存活/版本不符时：先核对 cmdline 清残留锁/pid，再以 `su 0 -c` + `setsid nohup app_process` 拉起，等 1.5~2s 通过状态文件心跳与 `grab_state` 验活。最多自动补拉 1~2 次，仍失败在 App 明确展示原因与错误日志，**绝不无限重试**。
3. **关闭总开关 = 切断守护进程**：用户把 `route_enabled` 拨为 `false` 时：
   - App 先原子写 `config.properties` 持久化 `route_enabled=false`（记下用户关意图，防止后续 App 打开误补拉）。
   - App 触发守护优雅退出（移除锁目录/停止标记，守护 1.5s 内自检到），守护退出前取消全部长短按定时器、给未抬起触点与已注入未 UP 的原生键补 `UP`、关闭 grab fd、释放本地图层句柄。
   - 若 ~2s 内仍未退出，App 用 root `kill`（先核对 `/proc/<pid>/cmdline` 含 `PilotDaemon`），随后确认进程消失并清掉 `.y700_pilot.lock` / `.pid` / `.stamp` 残留。
   - **OFF 终态：守护进程不存在、0 grab、0 图层**，系统 100% 原生。
4. **App 自己关闭不影响守护**：只要 `route_enabled=true`，用户关闭 App 窗口、划掉任务卡甚至 `am force-stop com.y700.pilot`，都杀不掉 uid=0 且未注册在 App ProcessRecord 下的守护进程；守护继续 grab、路由与画角标。下次打开 App 只同步真实状态，stamp 一致且健康时**不重启守护**。
5. **守护意外死亡而 App 没打开**：内核在进程死亡关闭 evdev fd 时立即释放 grab，SurfaceFlinger 自动回收角标/光标图层 → 遥控器当下即恢复原生安全可用；等用户下次打开 App 时由第 2 条自动补拉恢复。（v0.1 默认不额外装常驻看门狗 shell；如后续用户要求“不开 App 也自动秒复活”，再作为可选 `service.d` 看门狗单独开启。）
6. **开机自启（可选，默认关）**：若用户开启「开机自动运行守护」，App 用 root 写 `/data/adb/service.d/y700-pilot.sh` 在开机时按 `route_enabled` 配置拉起守护（落地前确认新系统 KernelSU `service.d` 执行机制）。

### 7.2 三个概念的映射（简化后）
- **总开关 ON** ⇔ 守护进程应存在且在路由接管 + 画角标；App 负责在打开时保证这一点成立。
- **总开关 OFF** ⇔ 守护进程不存在、无 grab、无图层；App 负责在关闭总开关时把进程彻底停干净。
- **模式 `native` / `pointer`**：只在总开关 ON 时有意义，决定接管后按键怎么翻译；角标在目标屏右上角常显对应图标。
## 8. 视觉与 UI 基调（第一版范围已定，设计稿见 `ui/app-design.html`）
- **第一版 App 单页要素 + 只读状态 + 预留区**：跨屏路由大开关、守护存活状态显示、角标透明度滑杆、**息屏挂机一次性触发按钮**、**旁路充电开关（反显旁路/充电/当前功率）**，底部保留「更多配置（后续开放）」预留卡；第一版遥控器按键操作固定，**不做快捷键自定义、应用模式列表、目标屏手动切换按钮等灵活配置界面**。
- **外屏连接状态只读胶囊（顶部栏与 Root 状态并排）**：App 普通 uid 用公开接口 `DisplayManager.getDisplays()` 枚举并筛选 `display.getDisplayId() != 0`（动态枚举，绝不写死外屏 displayId），配合 `registerDisplayListener` 插拔回调实时刷新；总开关 OFF 时同样显示硬件插拔状态。全程**纯读取、无需 Root、不写 `Settings`、不改投屏模式、不发广播**。若个别 ROM 下普通 uid 读不到非默认屏，开启路由时可叠加守护心跳回报的 `ext_display_id` 作兜底（M1 实测确认普通 uid 枚举可见性）。
- **横竖屏双布局（设计稿 §01/§02 已出双版）**：横屏（16:10）为左列「大开关 + 守护卡」/ 右列「角标透明度卡」+ 底部「更多配置」两栏；竖屏（10:16，对应 Y700 竖握 800×1280 dp）改单列纵向排布：大开关 → 守护状态卡 → 角标透明度卡（两个角标图标预览 + 滑杆）→ 更多配置预留（2 列 chips），顶部外屏与 Root 两胶囊并排。横竖屏旋转实时切布局、不重启守护、配置不丢；根容器用可纵向滚动布局兜底系统超大字体；竖屏 D-pad 焦点顺序为「大开关 → 重启/重新拉起按钮 → 透明度滑杆（左右调透明度）」，最小触控热区 ≥48dp。
- 沿用用户此前拍板的白蓝审美：浅色 `#2B6BFF` 主色白蓝清透，深色午夜海军蓝 `#5EA2FF`；原生图标保持白线遥控器，鼠标态沿用“白实心小遥控（-12°）+ 白箭头蓝描边叠放”组合图标（已有实拍认可基础）。
- 右上角角标在 `route_enabled=true` 时常显在 `targetDisplayId` 右上角；透明度通过 `Transaction.setAlpha` 调节，不频繁重绘位图；缩放或样式改变时才重绘缓存位图。
- App 设置页支持触屏与**小米遥控器** D-pad 焦点导航（自家设置页根容器注意 `setFocusable(false)` 防 ZUI 焦点黑纱变暗，焦点由 App 自绘/管理）。第一版不要求手柄操作适配（手柄交互图例与适配留待后续手柄阶段补充）。

## 9. 已拍板结论（2026-12-30 用户确认）
1. 角标默认**常显**当前目标屏的模式图标（选项 A），作为模式与操控位置提醒。
2. 鼠标默认规则用 **`auto`**（选项 A）：TV（Leanback）默认原生、其余 App（含 ZUI 桌面、SystemUI）默认模拟鼠标，除 Pilot 自家设置页强制原生外均可长按 `‹` 自由切换；仅 Pilot 自家设置页强制原生（2026-12-30 更新：桌面与系统界面不再强制原生特殊处理）。
3. 房子键：**短按 = 回当前目标屏主页**（`KEYCODE_HOME` 定向注入优先，M1 实测验证）；**房子长按 = 目标屏前台 App 全屏 ↔ 非全屏切换**（2026-12-30 拍板，用联想官方 `Win+↑` / `Win+↓` 组合键注入实现，详见 §5 补充）；**语音键第一版留空**（不弹语音助手），后续在「更多配置」开放自定义。
4. **外设范围包含遥控器与手柄，第一版优先实现并稳定遥控器**：手柄是明确规划的第二类外设，只因遥控器更贴合当前操作场景而延后实现。第一版守护仅监听并 grab 遥控器输入源（不读取、不拦截手柄），但架构按「外设源 → 物理输入适配 → 逻辑动作 keymap → 通用路由核心」分层，手柄后续作为新的输入适配器接入，复用同一套路由与配置体系，无需重构。
5. **平板已由用户刷成全新系统**：旧项目包、守护、系统禁用项均已清空，不做旧基线清理或检查；M0 无需碰旧配置。

## 10. 生命周期补充确认（2026-12-30 用户拍板）
上方 §7 已按用户给出的 4 条规则定稿：① 用户给 App KernelSU root；② App 打开自动检测守护死了就拉起（限总开关 ON）；③ 关闭总开关同时切断守护进程（不再保留 OFF 待命进程）；④ App 自身关闭不绑守护生命周期（总开关没关守护就活着）。右上角角标在守护存活且路由 ON 时常显于目标屏，OFF 随守护退出全部消失。

## 11. 电源辅助：息屏挂机与旁路充电（2026-12-30 新增，用户确认 UI 后实现）

- **边界**：两项均由 App（普通权限 + 已有 Root 授权）调用系统接口/读取 sysfs，**不属于守护职责**；守护代码不感知、不因它们改变按键路由或生命周期。
- **息屏挂机（一次性触发）**：`PowerOps.java` 作为 root `app_process` 单次执行，反射调用厂商 `IWindowManager.enableShortPressOnPowerBehaviorToToggleScreenOnOff(true, true)`，只熄灭内置屏面板（SDM display=0 mode=0），框架保持 Awake、外接屏不受影响；App 按钮只触发、不做挂机状态反显。**已知行为**：原生 GameHelper 在亮屏后会自行恢复短按电源策略，当前单次直调不携带恢复 watcher，触发后短按电源策略保持在挂机枚举，亮屏后如需恢复需重启系统（或后续若产品确认需要，再补轻量的亮屏后恢复调用，不引入状态镜像）。
- **旁路充电开关**：`PowerOps.java` 调用 `android.hardware.battery.ZuiBatteryManager.getService().setBypassChargingStatus(boolean)` 写入；App 后台调用后轮询重新读取系统实际状态并反显，不对失败做虚假反显。
- **状态/功率读取**：`PowerMonitor.java` 通过一条 root shell 复合命令读取 `dumpsys zuibattery`（`Battery bypass status`、`status:`、`AC/USB powered`）与 sysfs `/sys/class/power_supply/usb/{online,voltage_now,current_now}`、`/sys/class/power_supply/battery/{current_now,voltage_now}`；适配器有效供电时显示适配器输入功率，否则显示电池放电功率；旁路与充电状态用独立胶囊显示（充电中/未充电、旁路已开启/未开启），并做 2.5s 轮询与短时数据兜底避免闪烁。
- **Root 前提**：两卡在 Root 未授权时置灰并提示需要 Root；旁路开关仍可操作但会按系统实际结果提示失败。`PowerOps` 与 App 共享 APK `classes.dex`，无需额外进程常驻。

## 12. 隔空手势（前置摄像头，正式 App 集成，2026-12-31 新增）

- **范围**：App 主界面新增「隔空手势」卡片（横屏两条手势并排、竖屏上下排列），一个总开关共用一颗前置摄像头，同时监听两个手势：① 五指张开、掌心朝向平板保持约 0.6 秒 → 派发 `KEYCODE_MEDIA_PLAY_PAUSE` 播放/暂停；② 食指以指根为轴转圈，顺时针 → 媒体音量 +1、逆时针 → −1，约 330° 一档（每圈一档）。UI 设计稿 `ui/gesture-pause-design.html`（v0.2，蓝白，已预审）。
- **组件**：正式服务 `GestureControlService`（`com.y700.pilot/.GestureControlService`，`foregroundServiceType="camera"`，TAG `PilotGesture`，通知渠道 `pilot_gesture_ctrl`，通知 ID 7304），应用内 `GestureControlService.isRunning()` / `lastError()` 同步状态；App 配置项 `gesture_enabled`（默认 `false`），开关经 `PilotConfig` 持久化。`MainActivity` 开关点击后按需申请 `CAMERA` 运行时权限与 `SYSTEM_ALERT_WINDOW` 悬浮窗权限，成功后 `startForegroundService`；关闭开关 `stopService`。服务独立于 App 窗口生命周期，退出/划掉 App 后继续在后台识别，App 再次打开时若配置开启且服务健康则只同步状态、不重启。
- **识别与触发**：MediaPipe Hands 本地推理（`minHandDetectionConfidence=0.50`、`minHandPresenceConfidence=0.55`、`minTrackingConfidence=0.55`，并丢弃左右手置信度 `<0.50` 的低分结果，减少站在镜头前的人体/杂物误检），前置 Camera2 YUV（1920×1080）按约 8～10fps 处理；悬浮层为 `GestureOverlayView`（非焦点、不可触摸，`TRANSLUCENT`），通过每 500ms 读取守护回执 `daemon_status.properties` 的 `target_display_id` 跟随当前操控权目标屏：目标屏为平板时挂在内置屏，切到外接屏时用 `createDisplayContext()` 重建到外接屏，并移除旧屏窗口；守护未运行、心跳过期或外屏已断开时回落内置屏 0，外接屏添加失败也回落内置屏避免悬浮层丢失；胶囊与数字音量卡片整层一起跟随目标屏。，上方深色状态胶囊空闲时完全隐藏（整层透明不绘制），且必须真正进入手势阶段才出现：张掌需连续命中至少 160ms 才显示（仍保持 600ms 触发），食指需累计旋转 ≥0.10rad 才显示旋转进度，停止转动约 450ms 后自动隐藏；触发后提示约 1.2～1.6 秒自动消失。胶囊按文字宽度自适应收窄并**居中显示在屏幕顶部**（悬浮窗 `TOP|CENTER_HORIZONTAL`，距顶 84dp），数字音量卡片同步居中显示在胶囊下方。张掌保持时显示进度环与触发高亮，食指旋转时显示方向与进度百分比，下方数字音量卡片仅在档位变化后短暂显示方向、当前档位 `X / 15`、进度条与「约转一圈一档」，不调用系统 UI。张掌手势与食指旋转互斥；暂停手势 `PALM_HOLD_MS=600`、`PALM_RELEASE_GRACE_MS=140`、`PAUSE_COOLDOWN_MS=1500`、闪示 1200ms，触发后必须收手超过 140ms 才重新武装；音量步进阈值 `STEP_RAD≈330°`、`STEP_COOLDOWN_MS=140`；旋转逐帧角度死区提高到 `NOISE_EPS_RAD=0.030rad`（约 1.7°，低于死区的静止抖动既不累计也不续期悬浮提示），旋转开始后改用 `vecPalm>=0.50` 相对长度判据保持连续累计。
- **音量与媒体约束**：音量和暂停都通过 App 进程内 `AudioManager` 完成。音量必须 `adjustStreamVolume(STREAM_MUSIC, dir>0?ADJUST_RAISE:ADJUST_LOWER, 0)`，flags=0 不弹系统音量条（否则投屏/外接屏画面整体变暗）；暂停通过 `dispatchMediaKeyEvent(KEYCODE_MEDIA_PLAY_PAUSE)` 对前台媒体通用生效。所有识别仅在内存完成，不保存画面。旧实验组件（`GestureService`、`GestureVolumeActivity`、`GestureVolumeService` 等）保留为实验存档，不接入正式卡片。
