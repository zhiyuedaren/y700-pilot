# y700-pilot · 项目操作手册（给所有后续编码 Agent / 开发者）

> **开工前硬性要求**：第一次进入本仓库，先完整读完本文件与 `docs/architecture-v0.1.md`、`docs/roadmap.md`。
> 需要参考旧实现时，**只读**查阅兄弟目录 `../y700-desk`（重点读它的 `AGENTS.md` §12/§18/§21 与 `HomeKeyDaemon` / `PointerEngine`）和 `../y700-extend-cast`。禁止把旧项目的桌面替代思路带回来。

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
   - 同一时刻，小米遥控器物理 evdev 节点只能有**一个**守护 grab。部署/启动 Pilot 守护前，必须检查并停止旧项目守护（`com.y700.desk` 的 `HomeKeyDaemon` 等）；若发现老 `Injector` / `com.y700.probe` / `y700ext` 复活，停止并报告用户（**绝不主动重装它们**）。
   - `EVIOCGRAB` 失败或读取异常退出时，必须立即 `Os.close(fd)` 并退出 grab 线程，**绝不降级成“只读旁路监听”**（否则遥控器双触发或吞死）。
4. **本期仅做小米遥控器，完全不考虑手柄**：守护只扫描并 grab 小米遥控器节点；**不读取、不 grab、不注入适配手柄**（App 设置页也只需遥控器 D-pad/触屏操作，无需专门的手柄适配逻辑）。
5. **音量/电源行为不劫持**：
   - 由于节点级 grab 会拦下遥控器所有键，守护对音量±、静音、电源键必须**原样定向无关地重新注入**（`setDisplayId` 不设置，走系统全局默认路由，保留 down/up/连发语义），确保手感和原生一致。
   - 语音键默认不触发系统助手（本地消费留空），后续是否开放快捷键由用户拍板。
6. **不改默认输入法，不破坏 `FLAG_SECURE`，不做无记录的系统改动**。所有涉及系统设置的基线恢复（如导航模式、被禁用的系统组件）必须先记录当前值、可逆恢复。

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

## 5. 守护生命周期与装机安全纪律

1. **守护不依赖 App 存活**：Pilot 不是 HOME，`am force-stop com.y700.pilot` 或滑掉最近任务后，系统不会像对桌面那样自动重启 App。守护必须由 `setsid nohup` 独立常驻（uid=0），App 关闭/被杀不影响路由；App 重新打开时若「守护启用」开着则负责自检并补拉守护。
2. **原子锁与 stale 清理**：锁目录 `/data/local/tmp/.y700_pilot.lock`（位于 `/data`，重启不会自动清空）。启动时发现锁已存在，必须读 pid 并核对 `/proc/<pid>/cmdline` 确实含 `PilotDaemon` 且进程存活才认定冲突；死 pid 残留锁可安全清理后重建。
3. **装机 / 更新防自杀竞态（吸取旧项目两次“守护神秘消失”教训）**：
   - **绝不在 `am force-stop` 之后 sleep 再按 pidfile `kill` 守护**（那可能杀掉刚被补拉的新守护）。
   - 正确顺序：① 先停旧守护并确认进程退出、锁释放；② 再 `adb install -r`（若 force-stop App 放在同一步更早处完成，此后绝不再按 pidfile 杀进程）；③ 再写无障碍等配置（本项目 v0.1 默认不依赖无障碍服务；若后续引入才按「install/force-stop 之后再写 enabled_accessibility_services」纪律执行）；④ 拉起守护并等 ≥2s 验证进程、锁、grab 日志三项齐全。
   - 守护记录 APK `sourceDir.lastModified()` 到 stamp 文件，App 每次启动校验 stamp 与 pid 存活，APK 升级后先停旧再起新。
4. **卸载/退出兜底**：App 设置「关闭路由」或停止守护时，走优雅退出（释放所有 grab fd、取消定时器、给未抬起触点补 `UP`、本地释放 Surface、删锁退出），进程意外死亡则由内核关闭 fd 自动释放 grab，SF 自动回收图层。

## 6. 测试、进度与 Git 纪律

- **模拟真实遥控按键测试**：守护 grab 物理节点后，必须用 root `sendevent /dev/input/eventX 1 <code> 1; sendevent /dev/input/eventX 0 0 0; sleep ...; sendevent /dev/input/eventX 1 <code> 0; sendevent /dev/input/eventX 0 0 0` 写物理节点（直达 grab 者守护）。普通 `input keyevent` 是虚拟设备事件，绕过 grab，**不能用来验证守护拦截链路**（但可用于单独测目标 App 对某按键的响应）。
- 真机测试后清理现场：临时 push 脚本、测试配置、临时覆盖文件清理干净；测试改动的用户设置恢复原值；不要顺手改 `collect_still.ps1` 等旧仓资产。
- **进度汇报**：任务进行中至多每 10 分钟向用户简短汇报一次（做到哪、下一步）；同一错误连续失败 2 次或卡权限/环境/下载超过 10 分钟无实质进展，主动停下说明现象、已尝试内容和所需协助，禁止死循环重试。GUI 刷机/工具操作若需用户代点，一次只给 1~3 小步并停下等截图。
- **下载分工**：大文件/网盘/慢速文件若用户帮忙下载，一次性划清独占分工，不要两边同时下或来回切换。
- **Git**：每个阶段验收完成后 `git add <本任务相关文件>` → `git commit` → `git pull --rebase`（必要时 `--autostash`）→ `git push`。只提交源码、构建脚本与文档/正式设计稿，`out/`、`tmp/` 不入库。改行为/协议/配置项时同步更新 `README.md`、`AGENTS.md` 和 `docs/` 对应文档。
