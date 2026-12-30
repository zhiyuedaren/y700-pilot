# 可复用资产清单与迁移边界（源自 y700-desk / y700-extend-cast）

> 原则：**代码复制进本仓库并注明来源 commit SHA，不做跨仓源码引用**；两个旧仓库保持只读参考，不再往上面加功能，也不再作为运行环境依赖。

## 1. 直接迁移的核心资产（修改耦合后复用）

| 来源文件（位于 `../y700-desk/src/com/y700/desk/`） | 复用内容 | 需要删改/解耦的部分 |
| --- | --- | --- |
| `HomeKeyDaemon.java` | `EVIOCGRAB` 两参 ioctl 独占；动态扫描遥控节点与重连；`InputManagerGlobal` 反射初始化与 `injectKeyTo`；带真实遥控器 `deviceId` 注入与 `value=2` 连发转 `repeatCount=1`；`≡` 长短按定时与长按吞 UP；`dumpsys input` `FocusedDisplayId` 读取；SF `linkToDeath` 隔离、图层 8s 熔断、惰性事务、`LAYER_LOCK` | 删除 `MainActivity`/`ExtHomeActivity`/`TaskbarActivity`/`MonitorActivity` 所有跳转；删除 `monitor_full`、`HOME_RESET`、`HANDOFF_CONTROL` 广播给自家桌面、任务栏长按；`control_ext` 改为守护内存态 `targetDisplayId`（或落盘到守护自己的 state 文件）；`onHouseDown` 改为向目标屏注入标准 HOME（实测路径见 architecture §4.5）；角标显隐与透明度、缩放按新配置驱动 |
| `PointerEngine.java` | 方向点按小步进 + 按住 240ms 后 60fps 连续加速、16ms 时间常数插值；滚轮参数与惯性；横滑独立触点 `hzDisp`；拖动锁 `touchDisp` 与长按 OK 0.45s；点击改 `SOURCE_TOUCHSCREEN` 55ms 短点 + 涟漪；三色光标几何绘制；5s 空闲隐藏；`TRUSTED_OVERLAY`；`resetTransientExternal` 安全补 UP；`pollForeground` 强制刷新与取每 Display 第一条 `topResumedActivity`；Leanback 包集合 `pm query-activities` 自动识别 | 删除 `monitor_full` / `ModeController` / `isSystemQuiet` 耦合（`isSystemQuiet` 若保留仅用于配置变更保护，可删或简化）；强制原生名单仅保留 `com.y700.pilot` 自家设置页（2026-12-30：ZUI 桌面、SystemUI 不再强制原生，均可长按 `‹` 自由切换）；记忆文件由 `pointer_apps.txt` 改为 `modes/<pkg>` 目录（App 与守护并发写不冲突）；光标状态不再发广播给自家 `DeskView`（自家 App 若在前台需要提示可直接读文件或本地 Broadcast） |
| `HomeKeyMonitor.java` | `CLASSPATH=<sourceDir>` + `setsid nohup app_process` 拉起守护的已验证命令模板；stamp 校验与升级换旧；mkdir 锁、pid 核对 `/proc/<pid>/cmdline`、停止旧守护流程 | 包名/锁路径/日志路径全部换成 `y700_pilot` / `.y700_pilot.*`；去掉“因 HOME 重启 App 而隐式拉起守护”的假设（Pilot 非 HOME，由 App 显式启动/自检 + 可选 service.d 开机自启） |
| `RootExec.java` | App 内执行 `su` root 命令的轻量封装 | 错误提示补充 KernelSU 未授权场景（`ENOENT /system/bin/su`）友好文案；输出超限注意拆分命令 |
| `Theme.java` 的部分配色/图标几何 | 白蓝 `#2B6BFF` / 深色 `#5EA2FF` 色板、圆角面板与基础矢量图标画法 | 只取 App 设置页需要的颜色与小图标，不搬 `DeskView` 126KB 的桌面绘制 |

## 2. 只参考思路、不搬代码的资产

- `y700-extend-cast` 的 `PointerController.java` / `AppInputRouter.java`：早期模拟鼠标参数与 TV/非 TV 识别思路（已被 `PointerEngine.java` 吸收并超越，优先从 `PointerEngine` 复制）。
- 老项目关于 ZUI `freeform` 52px 标题栏、`Win+↑` 全屏快捷键、`Taskbar_dp` 隐藏、跨屏启动 `taskAffinity` 的调研：在 Pilot 中**一律不需要**，因为窗口和桌面归 ZUI 原生管。仅当未来用户明确重新提出附加功能时才查阅。

## 3. 绝对不带入新项目的东西（明确清单）

1. `MainActivity`（桌面版）、`ExtHomeActivity`、`DeskView`、`AppRepo`、`FocusRingAnim`、`DeskBus`、`InputTracker`（桌面端 touchMode 版）。
2. `ModeController`、`ExtAppLauncher`（`pc_mode` 写入、`Win+↑` 强制全屏、静默标记 `.y700_desk_quiet`）。
3. `MonitorDaemon`、`MonitorBridge`、`MonitorClient`、`ScreenCaptureSource`、`ExtPreviewSession`、`MonitorActivity`、`SmallMonitorView`（抓帧、回显、小窗、Binder 触摸转发全部砍掉——**Pilot 只需要一个守护进程，不需要第二个 root 守护**）。
4. `TaskbarActivity` / `TaskbarView` / `TaskbarData` / `TaskbarOps`（任务栏与跨屏任务搬运；其中 `TaskbarOps` 里通用的 root 小工具片段如需用到可单独提取几行，不整类搬入）。
5. 桌面/游戏工具完整状态镜像与看门狗（`PowerMonitor` 的轮询守护/路由联动、`TaskbarOps` 的窗口管理耦合不搬入）。**2026-12-30 用户要求新增**：在 App 内新增「息屏挂机」一次性触发与「旁路充电」开关（反显旁路状态、充电状态与当前功率），已按需精简实现于 `PowerOps.java`（root `app_process` 单次调用厂商 `IWindowManager.enableShortPressOnPowerBehaviorToToggleScreenOnOff(true,true)` 与 `ZuiBatteryManager.setBypassChargingStatus`）和 `PowerMonitor.java`（root 读取 `dumpsys zuibattery` 与 `power_supply` 节点）；只保留触发与 App 内读数/写开关，不搬旧项目状态镜像、看门狗或窗口管理逻辑。
6. `DeskA11yService` 与无障碍悬浮窗方案：Pilot 角标和光标用守护 `SurfaceControl` 已完全够用，**不依赖无障碍服务**，少一层系统限制与被 `force-stop` 清空的风险。

## 4. 旧项目设备残留记录（仅历史归档，禁止据此对新系统执行清理）

> **2026-12-30 用户确认：平板已重新刷机，旧系统数据与所有旧项目包/守护/禁用项均已清空。** 以下记录仅供理解历史踩坑，**不要在当前新系统上运行 `pm enable`、删旧锁、停旧进程或改导航键等“基线恢复”操作**。新系统只需正常授权 Root、连接小米遥控器即可测试 Pilot。

历史旧机曾存在：禁用 `com.zui.launcher`、HOME 设为 `com.y700.desk`、`HomeKeyDaemon`/`MonitorDaemon` 常驻 grab 遥控器、虚拟键导航替换手势、SystemUI `ProjectionService` 被禁用、`.y700_desk_*` 锁残留。以上在新刷机系统上均已不存在。
