# y700-pilot · 项目操作手册（给所有后续编码 Agent / 开发者）

> **开工前硬性要求**：第一次进入本仓库，先完整读完本文件与 `docs/architecture-v0.1.md`、`docs/roadmap.md`。
> 需要参考旧实现时，**只读**查阅兄弟目录 `../y700-desk`（重点读它的 `AGENTS.md` §12/§18/§21 与 `HomeKeyDaemon` / `PointerEngine`）和 `../y700-extend-cast`。禁止把旧项目的桌面替代思路带回来。

## 0. 新窗口从这里开始（2026-12-30 交接状态）

**当前进度（2026-12-30 更新）**：架构原型 `ui/architecture.html`、App UI 设计稿 `ui/app-design.html`（v0.2）已定稿；**M1（工程骨架/最小守护，commit `4174176`）、M2（模拟鼠标+角标，commit `5d8eeb1`）、M3（第一版极简 App UI：`MainActivity` + `Widgets` 横竖屏双布局）均已完成本地编译与真机装机联调**：触屏开关/透明度滑杆热加载、物理遥控器注入与长短按、模拟鼠标（光标移动/点击/拖动锁/滚动锁/横滑/5s 空闲隐藏）、横竖屏布局、生命周期四铁律与异常态「重新拉起」均已实测通过。后续已完成：除自家 App 外全应用（含桌面/SystemUI）可自由切换操控方式、方向键点按/长按移动手感优化、外接屏桌面自由窗口真全屏入口、**息屏挂机一次性触发**（`PowerOps` + `PowerMonitor`，调用厂商 `IWindowManager.enableShortPressOnPowerBehaviorToToggleScreenOnOff(true,true)`，只触发不做状态反显）与**旁路充电开关**（`ZuiBatteryManager.setBypassChargingStatus` + root 读取 `dumpsys zuibattery` 与 `power_supply` 节点，反显旁路状态、充电状态与当前功率）。真机已验证横竖屏 UI、新卡片触控/反显/功率读取与 D-pad 焦点；新系统上电源键策略由厂商接口直调后的自动恢复行为见 `docs/architecture-v0.1.md` §11 说明。
- **外接屏窗口布局盘（2026-12-30 新增，设计稿 `ui/layout-palette.html` v0.2 蓝白）**：目标屏为外接屏且前台是 freeform App 时，长按房子呼出 3×3 布局盘 HUD（`LayoutPalette` + `LayoutRenderer` + `LayoutAssets`，预渲染贴图 `app/assets/layout/` 由 `tools/gen_layout_assets.py` 生成，运行时只用 `drawBitmap`）：方向键选格、OK 应用、返回取消、盘内房子=全屏↔还原、长按 ≡/长按 ‹ 盘内禁用、音量/静音/电源全局透传、5 秒无操作自动收起；非中心 8 格通过 `am task resize <taskId> <l> <t> <r> <b>` 直接设置外接屏 freeform 任务 bounds（2560×1440 安全区 `(5,34)-(2555,1379)`），沉浸态先 `Win+↓` 退出再 resize，中心格复用桌面沉浸全屏↔还原；内置屏/非 freeform 窗口长按房子保持旧全屏切换。详见 `docs/architecture-v0.1.md` §5.3。
- 推荐编码推进顺序（已完成，记录如下）：
1. **M1 工程骨架与最小守护（本地可编译先行）**：
   - 先实现无 Gradle 的 `build.bat`（JDK17 `D:\dev\tools\jdk17` + SDK `D:\dev\tools\android-sdk` build-tools `35.0.0`：javac + aapt2 + d8 + apksigner），产出 `out/y700-pilot.apk`。
   - `app/AndroidManifest.xml` 只声明普通 `MAIN`/`LAUNCHER` 入口与必要普通权限（**绝不声明 HOME / SECONDARY_HOME**），自绘启动图标（蓝底小遥控+箭头，Path/矢量生成）。
   - 写守护核心 `PilotDaemon`（主入口带 `main` 打进同一 `classes.dex`）+ 拉起/停止封装（复刻 `HomeKeyMonitor` 的 `su 0 -c` + `setsid nohup app_process` 模式）+ 配置文件/状态文件读写（`config.properties`、`modes/<pkg>`、`daemon_status.properties`，全部 tmp+rename 原子写）+ 内部 keymap（物理键 → 逻辑动作）。
   - 落地 §5 固定按键动作：长按 `≡`（约 520ms）切 `targetDisplayId`（无外屏或拔掉回落 0）；方向/OK/返回/`MENU` 定向注入目标屏；房子短按回目标屏主页（真机验证注入路径）；**房子长按 = §5.1 全屏↔非全屏切换（先聚焦目标 App，非全屏注 `Win+↑`、已全屏注 `Win+↓`，桌面/SystemUI 忽略）**；语音键本地消费留空；音量/电源全局透传。长按 `‹`（约 0.6s）切模式接口在 M1 预留动作桩，M2 接鼠标。
2. **M2 模拟鼠标与右上角角标**：精简迁移旧 `PointerEngine`（保留 `SOURCE_TOUCHSCREEN` 短点点击、拖动锁、滚动锁、`TRUSTED_OVERLAY` 光标、auto TV 判定）与 `SurfaceControl` 双图标角标（白线遥控 / 遥控+箭头组合图标，`setAlpha` 调透明度），完整带 SF `linkToDeath` 隔离、8s 熔断、惰性事务。长按 `‹` 切换并写 `modes/<pkg>` 记忆。
3. **M3 第一版极简 App UI（严格按 `ui/app-design.html` 视觉实现）**：建议延续白蓝自绘 View 风格（主色 `#2B6BFF`，白/浅蓝卡片，圆角），实现大开关卡、守护状态卡（存活/目标屏/模式三指标 + `重启守护`/`重新拉起`）、角标卡（两图标 Path 预览 + 透明度滑杆，默认 90%，范围 20%～100%）、底部虚线「更多配置（后续开放）」预留卡，以及顶部 `Root` 和「外屏已连接」只读胶囊。横竖屏两套排布按宽高比或屏幕方向切换，支持触屏与 D-pad 蓝框焦点。严格执行第 5 节生命周期四铁律。

**真机联调前的环境确认（重要）**：平板是新刷系统，无线调试配对/IP、USB 连接与 KernelSU 授权状态都可能与旧记录不同（`192.168.124.9:5555` 仅为历史值）。**本地写代码和 `build.bat` 编译不依赖真机，可先推进；首次向平板安装/部署前，必须先向用户确认当前 adb 连接方式、设备序列号，以及遥控器是否已配对连接**，一次给 1～3 小步操作并等用户反馈，禁止反复 `adb connect` 死等。首次 KernelSU 给 `com.y700.pilot` 授权 Root 后需提醒用户彻底关掉 App 重开一次使 `su` 可见。

## 1. 不可动摇的产品红线（与旧仓库规则相反的地方尤其注意）

1. **ZUI 桌面与投屏神圣不可侵犯**：
   - 本项目 App 的 Manifest **严禁声明 `android.intent.category.HOME` 或 `SECONDARY_HOME`**；App 只是带普通 `LAUNCHER` 入口的配置应用。
   - **严禁** `pm disable` / `pm disable-user` `com.zui.launcher` 或 ZUI 投屏相关组件（如 SystemUI `ProjectionService` 也不得由本项目去禁用）。
   - **设备现状（2026-12-30 用户确认）**：平板已由用户重刷全新系统，旧项目 App、守护、系统禁用项与残留锁**全部不存在**。不要按旧项目记录去执行旧包清理、旧锁清理或恢复 `pm enable`；只需保证 Pilot 自身永不改这些系统项。
   - **严禁**把 `com.y700.pilot` 设为默认 HOME 或修改 HOME role 持有者；HOME role 必须属于 `com.zui.launcher`。
   - **严禁**写 `zui_dp_display_pc_mode`、`projection_mode_last_value` 等投屏模式键值；严禁调用 `setWindowingMode` / `applyTransaction` 干预窗口拓扑；严禁 `wm size` / `wm density` 改主屏参数。
2. **职责边界**：
   - 守护只做：遥控器 `EVIOCGRAB` 输入路由、原生按键定向透传、模拟鼠标、右上角模式角标、自绘光标。
   - App 只做：配置 UI、拉起/停止守护、状态与日志展示、读写配置。**不做**抓帧回显、小窗监视、任务栏、投屏模式切换、跨屏任务搬运。
   - 不为“切换焦点”注入假触摸点击（会误点图标或 App 按钮）。切操控权走守护内目标屏状态 + `setDisplayId` 定向注入。
3. **只保留一个遥控节点 grab 者**：
   - 同一时刻，小米遥控器物理 evdev 节点只能有**一个**守护 grab。平板已是全新刷机系统，正常不存在旧守护；依靠守护单实例锁（pid/lock 文件 flock）与进程 cmdline 校验防重复拉起。若意外发现非本实例的守护进程，先核对身份再处理，绝不重装老 `Injector` / `com.y700.probe` / `y700ext`。
   - `EVIOCGRAB` 失败或读取异常退出时，必须立即 `Os.close(fd)` 并退出 grab 线程，**绝不降级成“只读旁路监听”**（否则遥控器双触发或吞死）。
4. **第一版优先实现小米遥控器，手柄属于后续阶段规划（不是永久不做）**：产品整体面向外设（遥控器 + 手柄）。第一版守护只扫描并 grab 遥控器节点，代码中**不监听、不 grab、不模拟手柄输入**，App 设置页也只需支持触屏与遥控器 D-pad；但路由核心只处理逻辑动作、按键映射走配置层，**架构上必须为后续手柄输入适配预留干净的接入边界**。撰写对外说明、UI 文案或架构文档时使用「外设」统称，标注第一版优先遥控器、后续补充手柄图例与适配，严禁写成「不考虑手柄 / 永久不支持手柄」。此外，面向公开阅读的架构图/设计说明使用中性客观表述，不使用「你」这类对话口吻。
5. **音量/电源行为不劫持**：
   - 由于节点级 grab 会拦下遥控器所有键，守护对音量±、静音、电源键必须**原样定向无关地重新注入**（`setDisplayId` 不设置，走系统全局默认路由，保留 down/up/连发语义），确保手感和原生一致。
   - 语音键第一版不触发系统助手（本地消费留空），后续是否开放快捷键由用户拍板。
   - **房子长按全屏切换是合法的输入注入边界**：内置屏或非桌面自由窗口向目标屏注入联想官方 `Win+↑` / `Win+↓` 组合 `KeyEvent`（`metaState` 必须带 `META_META_ON|META_META_LEFT_ON`，时序见 `docs/architecture-v0.1.md` §5.1）；外接屏桌面自由窗口按 §5.2 定向点击 ZUI 标题栏官方「全屏/桌面沉浸」按钮（`SOURCE_TOUCHSCREEN` 短点）进入 `onImmersiveOrRestore` 桌面沉浸，沉浸态用 `Win+↓` 退出。只调用官方入口/端点，**不等于**允许调用 `setWindowingMode` / `applyTransaction` 改窗口拓扑，也不用于跨 App 焦点切换或点击应用内容。房子长按只做手动触发，不做打开默认全屏。外接屏 freeform 目标 App 时房子长按改为呼出窗口布局盘（§0 / `docs/architecture-v0.1.md` §5.3）：中心格复用上述全屏逻辑，其余 8 格通过系统 `am task resize` 直接设置 freeform 任务 bounds，同样不调用 `setWindowingMode`/`applyTransaction`。
6. **不改默认输入法，不破坏 `FLAG_SECURE`，不做无记录的系统改动**。所有涉及系统设置的基线恢复（如导航模式、被禁用的系统组件）必须先记录当前值、可逆恢复。

7. **第一版 App UI 范围上限（2026-12-31 更新）**：在原有 **① 跨屏路由大开关、② 守护存活状态显示、③ 图标透明度滑杆、④ 息屏挂机一次性触发按钮（只触发、不做状态反显）、⑤ 旁路充电开关（反显旁路状态、充电状态与当前耗电功率）** 之外，新增 **⑥ 隔空手势卡片（一个总开关 + 张掌 0.6s 暂停/播放 + 食指转圈媒体音量 ±1 档）**，外加一个**「更多配置 · 后续开放」只读预留卡片区**。隔空手势由 `GestureControlService` 前台相机服务承载，配置项 `gesture_enabled`，设计稿 `ui/gesture-pause-design.html` v0.2；App 退出后服务继续后台识别，关闭开关即停止服务；悬浮胶囊与数字音量卡片跟随守护操控权目标屏渲染（读 `daemon_status.properties` 的 `target_display_id`，切屏时迁移悬浮窗，守护未运行/外屏断开回落内置屏）。音量必须 `adjustStreamVolume(..., flags=0)` 不弹系统音量条，暂停走 `dispatchMediaKeyEvent(KEYCODE_MEDIA_PLAY_PAUSE)`。第一版遥控器按键操作定死（默认映射，逻辑动作映射层保留在代码内），**严禁在第一版加入快捷键自定义 UI、应用模式列表、目标屏手动切换按钮、角标样式/大小选择器**等灵活配置项。App 顶部栏与 `Root 已授权` 并排显示**「外屏已连接 / 未接外屏」只读胶囊**（普通权限 `DisplayManager.getDisplays()` 筛 `displayId != 0` + 插拔回调，只读不改任何设置，允许与总开关状态无关地显示硬件插拔）。UI 设计评审稿：`ui/app-design.html`。
8. **操控方式切换规则（2026-12-30 用户更新）**：除 `com.y700.pilot` 自家 App 强制原生外，其余应用（含 ZUI 桌面、SystemUI）均可长按 `‹` 自由切换原生/模拟鼠标并记忆到 `modes/<pkg>`，桌面不再强制原生特殊处理；`auto` 默认仅按 Leanback 判定（普通 App 与桌面默认鼠标）。房子长按全屏切换对桌面/SystemUI 的忽略仍保留（避免误改系统窗口）。

## 2. 项目身份与目录约定

- 包名：`com.y700.pilot`
- 仓库：本地 `D:\WORK\Y700\module\y700-pilot`，远端 `git@github.com:zhiyuedaren/y700-pilot.git`（SSH 443 已配置）。
- 兄弟参考仓库（只读）：`../y700-desk`、`../y700-extend-cast`。
- 代码独立持有：从旧仓库复用类时**复制精简进本仓库 `com.y700.pilot` 包结构**，去掉桌面/投屏/监视耦合，文件头注明：
  `// 源自 y700-desk @ <commit SHA>：<相对路径>（改动说明）`
  本仓库 clone 后必须独立可构建，不跨仓源码依赖、不用 submodule。
- 规划目录（进入编码阶段时创建）：
  - `build.bat`：无 Gradle 手写构建（`javac` + `aapt2` + `d8` + `apksigner`），APK 输出 `out/y700-pilot.apk`。
  - `src/com/y700/pilot/`：App 与守护 Java 源码（守护 `main` 类打进同一个 APK 的 `classes.dex`）。
  - `app/AndroidManifest.xml`、`app/res/`：Manifest 与资源（图标、字符串、主题）。
  - `tools/`：部署、启停守护、只读基线体检、恢复脚本。
  - `ui/`：UI 交互设计稿（单文件 HTML 优先）与评审/实拍 PNG。
  - `docs/`：架构、设计规范与调研结论文档。
  - `out/`、`tmp/`：构建产物与临时脚本，已 gitignore，不入库。

## 3. 工具链与真机环境（继承自两个旧项目，已验证）

- JDK 17：`D:\dev\tools\jdk17`（设 `JAVA_HOME`）
- Android SDK：`D:\dev\tools\android-sdk`（`ANDROID_HOME` / `ANDROID_SDK_ROOT`），build-tools 用 `35.0.0`（含 `aapt2`、`d8`、`dexdump.exe`、`apksigner`）。
- adb：`D:\dev\tools\android-sdk\platform-tools\adb.exe`。
- 真机连接：历史 Wi-Fi adb 为 `192.168.124.9:5555`（IP 可能变化；连不上时先 `adb devices` 看 USB/已有连接，或请用户确认当前 IP，**不要反复长时间挂起 `adb connect` 死等**）。严禁连接/测试非目标模拟器或错误设备。
- Root 环境：KernelSU / ZygiskSU（管理器包名 `me.weishu.kernelsu`）。**未授权 App 的挂载命名空间内可能不存在 `/system/bin/su`**，所以 App 内 `RootExec` 报 IOException 时不是“没有 root”，而是尚未在管理器给 `com.y700.pilot` 打开超级用户开关。需要用户去管理器授权后 force-stop 重启 App 再测。
- 守护启动模板：参考 `y700-desk` 的 `HomeKeyMonitor.java`（`CLASSPATH=<apk sourceDir>` + `setsid nohup app_process` 脱离会话常驻，stdout/stderr 重定向到日志文件）。由 `su 0 -c "..."` 在 adb shell 下执行 `setsid` 后台拉起可行；在 App 内通过 `su` 拉起时同样必须 `setsid` 脱离会话，防止 `su` 退出清理进程组。

## 4. 已实测铁律（踩坑结论，禁止重试死路）

### 4.1 小米蓝牙语音遥控器与 evdev
- 设备名形如 `小米蓝牙语音遥控器 Keyboard`（`src=0x101`，`isExternal()=true`）。内核节点如 `/dev/input/event10` **每次开机/重连可能变**，必须扫 `/dev/input/event*` 用 `EVIOCGNAME` 匹配名字含「遥控 / remote」动态定位，绝不写死 `event10`。
- 关键内核码：OK=`KEY_ENTER(28)`（Android 映射为 `ENTER` 不是 353）；菜单 `≡`=`KEY_COMPOSE(127)`（映射 `MENU`）；返回 `‹`=`KEY_BACK(158)`；方向=`103/108/105/106`；房子=`KEY_HOME(102)`（另有 172 `KEY_HOMEPAGE`）；音量=`115/114`；电源=`116`；语音内核码=`63`（`KEY_F5`）。
- 独占方式：`Os.ioctlInt(fd, 0x40044590)`（`EVIOCGRAB` 两参签名在本机可用）。**grab 是节点级独占，不能只拦某一个键**；守护进程退出关闭 fd 后内核自动释放 grab。
- 守护内正确初始化顺序：主线程先 `Looper.prepareMainLooper()` → 主线程调 `ActivityThread.systemMain()` 拿 `sysCtx`（子线程未 `Looper.prepare()` 调会崩）→ 用 `android.hardware.input.InputManagerGlobal.getInstance()` + `injectInputEvent(event, 0)` 注入（**不要用旧 `InputManager.getInstance()`**，无 Application 的 `app_process` 里会 NPE）。
- 注入定向按键：`KeyEvent.setDisplayId(targetDisplayId)`（反射或编译期可用方式，保持与旧项目一致）+ **真实遥控器的 Android `deviceId`**（通过 `InputManagerGlobal.getInputDeviceIds()/getInputDevice(int)` 找非 virtual 且支持 `SOURCE_KEYBOARD`/对应来源的设备），这样 `InputTracker` 才认作实体遥控器、正常退出 touchMode 画焦点框。模拟鼠标移动用 `SOURCE_MOUSE`（`deviceId=-1`、`TOOL_TYPE_MOUSE`）做 hover 无系统重影，**左键点击必须改用 `SOURCE_TOUCHSCREEN` 短点注入**（本机 `SOURCE_MOUSE` DOWN/UP 会被 InputDispatcher 拒收/丢弃）。

### 4.2 自绘角标与光标的铁律（`app_process` + SurfaceControl）
- **严禁在独立 `app_process` 用 WindowManager / `createWindowContext` / `WindowSession.addView` 加悬浮 View**：uid=0 未注册 ProcessRecord，必抛 `IllegalStateException: Unknown pid`。只能走 `SurfaceControl.Builder` 图层。
- `SurfaceControl` 画布用 `new Surface(sc)` 后 `surface.lockCanvas(null)` **软件画布**（绝不 `lockHardwareCanvas` 画跨进程/失效 Surface，会触发 Skia 原生 SIGABRT 打死守护）。
- **严禁 `drawText` / 设置 Typeface**：裸 `app_process` 无字体初始化，`drawText` 必触发 `gDefaultTypeface == nullptr` 断言崩溃。所有图标、徽标全部用 Path/几何线条画。
- 光标 `SurfaceControl` 事务必须 `setTrustedOverlay(sc, true)`，否则 Android 12+ InputDispatcher 以不可信遮挡层丢弃光标下方的触摸点击/拖动。
- 角标/光标位置通过 `setPosition` + `setLayer` + `setLayerStack`（从 `DisplayManagerGlobal.getInstance().getDisplayInfo(dispId).layerStack` 取目标屏真实 layerStack）， opacity 调整用 `Transaction.setAlpha(sc, alpha)`，无需重绘位图。
- **跨 SurfaceFlinger 崩溃/重启硬隔离（必须完整保留旧项目第 21 条机制）**：
  1. `SurfaceFlinger` Binder `linkToDeath` + 定期比对 Binder 实例；一旦死亡或更换，**只在本地释放旧 `Surface` 并清空图层句柄，绝不向旧 `SurfaceControl` 发任何 `Transaction.apply()`（连 `hide` 都不发）**，冷却后再在新 SF 上重建。
  2. 图层异常熔断：5s 内绘制/事务失败 3 次或遇 `DeadObjectException`/`RemoteException`，立即熔断 8s 并本地清句柄；熔断期间按键路由照常工作。
  3. 惰性事务：坐标、layerStack、形态、可见性都没变时不调 `apply()`；隐藏/纯触屏态不创建图层、不发事务。
  4. 图层字段只在单一执行器线程读写；Binder 死亡回调线程只投递清理任务到该线程，不直接跨线程改图层对象。

### 4.3 多屏与目标屏感知
- **严禁用 `dumpsys accessibility` 的 `Top focused display Id`**（ZUI 多屏下恒为 0）。读系统焦点屏用 `dumpsys input` 的 `FocusedDisplayId:`（当前代码 `resolveFocusedDisplayId()` 已验证）。
- 目标屏前台包：解析 `dumpsys activity activities` 对应 Display 段**第一条** `topResumedActivity`（`dumpsys` 按 top-to-bottom 输出，后行不能覆盖顶行）。手动长按切模式前必须强制绕过缓存刷新前台包，避免记错 App。
- 外接屏 `displayId` 每次插拔/重启都会变，一律 `DisplayManager.getDisplays()` 动态枚举（排除 `Display.FLAG_VIRTUAL` 的虚拟屏，只取物理外接屏），绝不写死。
- 主屏 displayId 恒为 `0`。镜像模式下通常没有独立非 0 外屏，`findExternalDisplayId` 返回 -1 时目标屏自动回落 `0`（守护不主动切镜像/扩展，只响应当前存在的屏幕拓扑）。

### 4.4 Windows / PowerShell / adb 操作坑
- 构建用 PowerShell：`Start-Process -FilePath ".\build.bat" -Wait -PassThru -NoNewWindow -RedirectStandardOutput tmp\out_build.log -RedirectStandardError tmp\err_build.log`，必须检查 `$p.ExitCode -eq 0` 且 stdout 含 `BUILD_OK`；不要用管道截断掩盖退出码，验证完删掉临时日志或放 `tmp/`。
- PowerShell 的 `>` 重定向会损坏 `screencap -p` 二进制 PNG；抓屏用 `cmd /c "<adb> -s <dev> exec-out screencap -p > tmp\x.png"`。截完检查大小 ≥10KB 再 Read 看图。
- push 到设备执行的 `.sh` 脚本必须是 **LF 换行**（CRLF 会静默异常），放在仓库 `tmp/` 下 push，用完立刻 `rm` 设备端临时文件。
- KSU 下执行 root 脚本用 `adb shell "su 0 -c 'sh /data/local/tmp/xxx.sh'"`（`su 0 sh xxx.sh` 本机实测静默无输出/不执行）。
- 后台常驻循环/守护必须 `setsid ... </dev/null >/dev/null 2>&1 &` 脱离会话。
- 互斥用**原子 `mkdir` 锁目录**，不要依赖 toybox `flock` 参数兼容性。

## 5. 守护生命周期与装机安全纪律（2026-12-30 用户拍板口径）

**核心：守护生命周期只跟「总开关 route_enabled」走，不跟 App 窗口生命周期走。**

1. **Root 前提**：用户在 KernelSU 管理器给 `com.y700.pilot` 开超级用户授权（首次授权后需彻底关一次 App 再重开，使其挂载命名空间出现 `/system/bin/su`）。App 拉起/停守护一律在后台线程执行 `su 0 -c ...` 并带超时，禁止在主线程同步等 `su`。
2. **App 打开自检补拉（仅当 `route_enabled=true`）**：App 启动/回前台检查守护 pid、心跳（`daemon_status.properties` <3s）与 APK stamp。总开关开着而守护死了或版本不对 → 核对 `/proc/<pid>/cmdline` 后清残留锁 → `setsid nohup app_process` 重拉 → 1.5~2s 后验活。最多自动补拉 1~2 次，失败显示原因，禁止无限重试。
3. **关闭总开关 = 切断守护进程（不留待命进程）**：先原子写 `route_enabled=false` 防误补拉 → 优雅停守护（守护退出前取消长短按定时器、给未抬起触点与已注入未 UP 键补 UP、关 grab fd）→ ~2s 未退则 App 用 root 核对 cmdline 后强杀 → 确认进程消失并清 `.y700_pilot.lock`/pid/stamp。终态必须是 0 个 PilotDaemon 进程、0 grab、0 图层。
4. **App 关闭不杀守护**：`route_enabled=true` 时，关闭 App 窗口、划掉任务卡或 `am force-stop com.y700.pilot` 均不应影响 uid=0 守护进程；App 再次打开时若守护健康且 stamp 一致，只同步状态，不重启守护。
5. **守护意外死亡而 App 没打开**：内核自动释放 grab、SF 自动回收图层（天然安全兜底），等下次 App 打开自动补拉。v0.1 不默认装常驻看门狗。
6. **装机 / 更新防自杀竞态**：
   - 正确顺序：① `adb install -r` **之前**先优雅停旧守护并确认 pid 退出、锁释放（若用 `am force-stop` 停 App，绝不在 force-stop 之后 sleep 再按 pidfile 盲杀守护，以免误杀刚补拉的新守护）；② 再安装；③ 之后启动 App 或直接拉起新守护 → 等 1.5~2s 后验证新 pid、锁目录、stamp 与 `GRABBED` 日志四项齐全。
   - 原子 mkdir 锁目录 `/data/local/tmp/.y700_pilot.lock` 在 `/data` 上重启不清空：启动时发现锁已存在，必须核对 pid 存活且 cmdline 匹配才视为冲突，死 pid 残留锁安全清理。

## 6. 测试、进度与 Git 纪律

- **模拟真实遥控按键测试**：守护 grab 物理节点后，必须用 root `sendevent /dev/input/eventX 1 <code> 1; sendevent /dev/input/eventX 0 0 0; sleep ...; sendevent /dev/input/eventX 1 <code> 0; sendevent /dev/input/eventX 0 0 0` 写物理节点（直达 grab 者守护）。普通 `input keyevent` 是虚拟设备事件，绕过 grab，**不能用来验证守护拦截链路**（但可用于单独测目标 App 对某按键的响应）。
- 真机测试后清理现场：临时 push 脚本、测试配置、临时覆盖文件清理干净；测试改动的用户设置恢复原值；不要顺手改 `collect_still.ps1` 等旧仓资产。
- **进度汇报**：任务进行中至多每 10 分钟向用户简短汇报一次（做到哪、下一步）；同一错误连续失败 2 次或卡权限/环境/下载超过 10 分钟无实质进展，主动停下说明现象、已尝试内容和所需协助，禁止死循环重试。GUI 刷机/工具操作若需用户代点，一次只给 1~3 小步并停下等截图。
- **下载分工**：大文件/网盘/慢速文件若用户帮忙下载，一次性划清独占分工，不要两边同时下或来回切换。
- **Git**：每个阶段验收完成后 `git add <本任务相关文件>` → `git commit` → `git pull --rebase`（必要时 `--autostash`）→ `git push`。只提交源码、构建脚本与文档/正式设计稿，`out/`、`tmp/` 不入库。改行为/协议/配置项时同步更新 `README.md`、`AGENTS.md` 和 `docs/` 对应文档。
