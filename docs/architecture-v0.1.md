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
| 模拟鼠标 | 方向移动光标、OK 点击/长按拖动锁、`≡` 滚动锁/横滑、按 App 记忆、TV/非 TV 自动默认 | 手柄模拟鼠标（留后续）、改系统指针设置 |
| 视觉反馈 | 右上角双形态小图标（原生遥控 / 鼠标组合图标）、自绘三态光标；图标样式/透明度/大小可配 | 底部情境提示长条（那是自家桌面 UI，不再做）、大悬浮窗 HUD |
| 快捷键 | 长按 `≡` 切目标屏、长按 `‹` 0.6s 切模式为基础默认，映射可在 App 配置 | 劫持电源/音量、语音键默认留空（后续可配置） |

## 3. 进程与模块划分

### 3.1 App 进程（`com.y700.pilot`，普通应用）
- 唯一 Activity：`MainActivity`（`MAIN` + `LAUNCHER`，无 `HOME` 类别），负责：
  - **首页总览**：守护运行状态、是否已持有 grab、当前总开关、当前目标屏（平板 / 外接屏）、Root 授权引导（提示去 KernelSU 管理器给 `com.y700.pilot` 开权限）。
  - **路由与按键设置**：总开关、目标屏策略（手动锁定 / 触屏跟随）、长按/短按映射配置（首批开放已验证的安全项）。
  - **鼠标与模式规则**：默认策略（`auto`：Leanback TV 默认原生、普通 App 默认鼠标；或全原生 / 全鼠标）、按应用查看与修改单独覆盖（列表页可直接点 App 改“跟随默认 / 强制原生 / 强制鼠标”）。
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
  5. **`ConfigWatcher`（配置热加载）**：每 500ms 检查配置文件 `mtime` 与 per-app 覆盖目录变更，原子读取最新快照应用到内存；发现 `route_enabled=false` 立即优雅释放 grab（关闭所有 grab fd）进入待命态，重新开启时重新扫描 grab，无需重启进程。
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

## 5. 按键默认映射（进入 UI 设计前的基线，后续可在 App 配置）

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
| 房子长按 | 预留可配置（默认无动作/同短按，避免误触旧任务栏） | 同左 | 同左 | 同左 |
| 音量± / 静音 / 电源 | **原样注入，不设 `displayId`，走系统全局默认** | 同左 | 同左 | 同左 |
| 语音键（63） | 默认本地消费留空（不弹助手，后续可配） | 同左 | 同左 | 同左 |

## 6. 配置与数据协议（解决多进程读写竞争）

**原则：App 配置与守护学习记忆分开存；一律原子写（写同目录 `.tmp` 后 rename），守护只读 App 配置，不用 SharedPreferences 跨进程共享。**

### 6.1 App 拥有的全局配置：`files/config.properties`
- 路径：`/data/user/0/com.y700.pilot/files/config.properties`（App 用自己的进程直接写，无需 root；写后确保文件权限守护 root 可读即可，root 天然可读）。
- 守护 `ConfigWatcher` 每 500ms 检查 `mtime`，变化则整体读入不可变快照 `PilotConfig` 替换 volatile 引用；解析失败的键保留上一次有效值并打日志。
- 初始字段（具体命名编码时可微调，文档同步）：

| 键 | 默认值（草案） | 说明 |
| --- | --- | --- |
| `route_enabled` | `true` | 总开关。`false` 时守护关闭所有 grab fd（释放内核独占）、复位触点与定时器、隐藏角标与光标，进程保留待命低频读配置；切回 `true` 重新扫描 grab |
| `target_policy` | `manual` | `manual` / `follow_touch` |
| `pointer_default_mode` | `auto` | `auto`（Leanback TV 原生、普通 App 鼠标）/ `all_native` / `all_pointer` |
| `pointer_extra_native_pkgs` | `""` | 用户额外指定的强制原生包名（逗号分隔）。代码内建强制原生：`com.zui.launcher`、`com.zui.desktoplauncher`、`com.android.systemui`（前缀）、`com.y700.pilot`（自家设置页默认原生 D-pad 导航） |
| `back_long_action` | `TOGGLE_POINTER` | `TOGGLE_POINTER` / `NONE`（预留 `TOGGLE_TARGET` 等可配置快捷键） |
| `menu_long_action` | `SWITCH_TARGET` | `SWITCH_TARGET` / `NONE` |
| `menu_short_native_action` | `MENU` | 原生模式短 `≡`：`MENU`（默认） |
| `house_short_action` | `HOME_TARGET` | `HOME_TARGET` / `NONE`（房子键行为后续可按需扩展） |
| `pointer_speed_scale` | `1.0` | 光标移动速度倍率（0.5~2.0） |
| `cursor_idle_hide_ms` | `5000` | 光标空闲隐藏毫秒（只藏光标不改模式） |
| `badge_enabled` | `true` | 是否显示右上角模式角标 |
| `badge_opacity` | `0.92` | 0.2~1.0，`Transaction.setAlpha` 直接调，不重绘位图 |
| `badge_scale` | `1.0` | 0.7~1.5 缩放系数（基准位图 112px，物理像素按目标屏尺寸缩放） |
| `badge_visibility` | `remote_active` 或 `always` | **待设计阶段与用户拍板默认值**：`always`=常显当前目标屏模式图标（触屏时可调暗）；`remote_active`=仅遥控活跃时显示、触屏隐藏（旧行为） |

### 6.2 每 App 模式覆盖：`files/modes/<包名>` 小文件
- 目录：`/data/user/0/com.y700.pilot/files/modes/`。
- 内容一行：`pointer`（强制鼠标）或 `native`（强制原生）；**文件不存在 = 跟随全局默认策略**。
- **为什么一 App 一个文件而不是共用一个 `pointer_apps.txt`**：App 设置页改某个 App、守护长按 `‹` 改另一个 App 时，各写各的小文件（原子 rename），**彻底避免两个进程 read-modify-write 同一个大文件互相覆盖**。守护维护内存 `ConcurrentHashMap` 缓存并监听目录 mtime 刷新。
- 守护长按 `‹` 写入逻辑与旧版一致：若切换结果等于当前自动默认值 → 删除该文件（回归自动默认）；否则写 `pointer` 或 `native` 文件并 `chown` 为 App uid（方便 App 直接读取展示，App 本身读自己的 files 目录无需 chown 也能读，chown 保持整洁一致）。
- 迁移旧记忆：如用户需要，可在首次启动时提供“从旧 y700-desk 导入 `pointer_apps.txt`”按钮（可选，不默认自动导）。

## 7. 守护生命周期与保活策略

- **启动入口**：
  1. App 启动/回前台时，若 `route_enabled=true` 或用户开启了「保持守护运行」，通过 `RootExec` 检查 `PilotDaemon` 存活与 stamp，缺失则按 `HomeKeyMonitor` 已验证模板 `setsid nohup app_process` 拉起。
  2. 若 `route_enabled=false`，App 可让用户选择「仅释放路由（守护待命）」或「彻底停止守护进程」。日常建议总开关只做“释放 grab 待命”，恢复最快（500ms 内）。
- **开机自启（可选开关，不默认偷装）**：因为 Pilot 不是 HOME，重启后系统不会拉起 App。若用户开启「开机自动运行守护」，App 通过 root 写一个极简脚本到 `/data/adb/service.d/y700-pilot.sh`（KernelSU 开机 late_start 执行目录，落地前真机确认目录存在且被执行），脚本内完成 stale 锁检查与 `app_process` 拉起；关闭开关时删除该脚本并停止守护。
- **升级自更新**：stamp 记录 `sourceDir.lastModified()`。App 每次启动比对当前守护 stamp，不一致则走“先停旧守护并确认退出 → 清锁 → 起新守护”流程。
- **Root 未授权时的体验**：App 明确显示“未获得 Root 授权，守护无法启动”，给出 KernelSU 管理器操作说明（打开管理器 → 超级用户 → 找到 y700-pilot → 开启 → 回 App 点重试）；不弹无意义的死循环 `su` 申请。

## 8. 视觉与 UI 基调（留给设计阶段细化）
- 沿用用户此前拍板的白蓝审美：浅色 `#2B6BFF` 主色白蓝清透，深色午夜海军蓝 `#5EA2FF`；原生图标保持白线遥控器，鼠标态沿用“白实心小遥控（-12°）+ 白箭头蓝描边叠放”组合图标（已有实拍认可基础）。
- 右上角角标视觉本身与旧版保持连续，新增透明度/缩放由 `Transaction.setAlpha` 与位图重绘缓存控制。
- App 内页面所有设置项支持触屏与遥控器 D-pad 焦点导航（自绘或标准 View 焦点均可，但注意自家设置页根容器避免 `focusable=true` 触发 ZUI 黑纱变暗——App 内可直接 `setFocusable(false)` 自绘或验证标准控件），同时支持手柄基本方向/OK。

## 9. 待用户在“设计阶段”拍板的问题清单（先不用现在回答）
1. 右上角角标默认**常显**（随时知道当前模式）还是**仅遥控器操作时显示、触屏隐藏**（旧行为）？我倾向默认常显或常显+透明度调低，因为你这次明确说它是“当前模式提醒”。
2. 目标屏切换快捷键维持 **长按 `≡`**，还是把房子长按/语音键开放做更多自定义？
3. 鼠标默认规则维持旧版已验证的 **TV（Leanback）默认原生、普通 App 默认鼠标**，还是新项目默认全原生、手动切？
4. 是否需要把「房子键回目标屏主页」做成固定行为，房子长按留给“切目标屏”备选？
