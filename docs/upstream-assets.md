# 可复用资产清单与迁移边界（源自 y700-desk / y700-extend-cast）

> 原则：**代码复制进本仓库并注明来源 commit SHA，不做跨仓源码引用**；两个旧仓库保持只读参考，不再往上面加功能，也不再作为运行环境依赖。

## 1. 直接迁移的核心资产（修改耦合后复用）

| 来源文件（位于 `../y700-desk/src/com/y700/desk/`） | 复用内容 | 需要删改/解耦的部分 |
| --- | --- | --- |
| `HomeKeyDaemon.java` | `EVIOCGRAB` 两参 ioctl 独占；动态扫描遥控节点与重连；`InputManagerGlobal` 反射初始化与 `injectKeyTo`；带真实遥控器 `deviceId` 注入与 `value=2` 连发转 `repeatCount=1`；`≡` 长短按定时与长按吞 UP；`dumpsys input` `FocusedDisplayId` 读取；SF `linkToDeath` 隔离、图层 8s 熔断、惰性事务、`LAYER_LOCK` | 删除 `MainActivity`/`ExtHomeActivity`/`TaskbarActivity`/`MonitorActivity` 所有跳转；删除 `monitor_full`、`HOME_RESET`、`HANDOFF_CONTROL` 广播给自家桌面、任务栏长按；`control_ext` 改为守护内存态 `targetDisplayId`（或落盘到守护自己的 state 文件）；`onHouseDown` 改为向目标屏注入标准 HOME（实测路径见 architecture §4.5）；角标显隐与透明度、缩放按新配置驱动 |
| `PointerEngine.java` | 方向点按步进 + 220ms/55ms 加速、16ms 插值；滚轮参数与惯性；横滑独立触点 `hzDisp`；拖动锁 `touchDisp` 与长按 OK 0.45s；点击改 `SOURCE_TOUCHSCREEN` 55ms 短点 + 涟漪；三色光标几何绘制；5s 空闲隐藏；`TRUSTED_OVERLAY`；`resetTransientExternal` 安全补 UP；`pollForeground` 强制刷新与取每 Display 第一条 `topResumedActivity`；Leanback 包集合 `pm query-activities` 自动识别 | 删除 `monitor_full` / `ModeController` / `isSystemQuiet` 耦合（`isSystemQuiet` 若保留仅用于配置变更保护，可删或简化）；默认原生白名单去掉 `com.y700.desk` 换成 `com.zui.launcher` + `com.y700.pilot` + `systemui`；记忆文件由 `pointer_apps.txt` 改为 `modes/<pkg>` 目录（App 与守护并发写不冲突）；光标状态不再发广播给自家 `DeskView`（自家 App 若在前台需要提示可直接读文件或本地 Broadcast） |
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
5. `PowerMonitor`（旁路充电/功耗属于桌面/游戏工具功能，不进 Pilot 核心边界；若未来用户要加再单独立项讨论）。
6. `DeskA11yService` 与无障碍悬浮窗方案：Pilot 角标和光标用守护 `SurfaceControl` 已完全够用，**不依赖无障碍服务**，少一层系统限制与被 `force-stop` 清空的风险。

## 4. 旧项目留在设备上的运行痕迹（Pilot 上机前基线处理项）

以下为旧仓库 `AGENTS.md` 与历史记录中记录的设备状态，**必须在 M0 基线阶段通过只读命令逐项核实后再处理**（不凭历史记录盲目执行）：

1. `com.zui.launcher` 曾被 `pm disable-user --user 0` → 需恢复 `pm enable com.zui.launcher` 并确认 HOME role holder 是 `com.zui.launcher`。
2. `com.y700.desk` 可能被设为 HOME，并运行 `HomeKeyDaemon` / `MonitorDaemon` → 先停止并退出其守护（删 `/data/local/tmp/.y700_desk_home_mon.lock` 等触发其优雅退出），卸载或停用 `com.y700.desk`（需用户拍板是卸载还是保留包但不运行）；绝不允许它的守护与 `PilotDaemon` 同时 grab 遥控节点。
3. 导航模式曾被改为虚拟键（`navigation_mode=0` / `launcher_navigation_mode=0`）→ 询问用户是否恢复手势 `2`（原生 ZUI 下 Quickstep 需要 `com.zui.launcher` 启用）。
4. SystemUI `ProjectionService` 组件曾被长期 disable（为排查插外屏内置屏闪屏）→ 属于历史遗留实验改动，向用户说明并由用户决定是否在“纯原生基线”中恢复（恢复可能带回之前排查过的孤儿 3s 定时器闪屏变量，需如实告知，不隐瞒）。
5. `/data/local/tmp/` 残留 `.y700_desk_*` 锁/pid/stamp/脚本、`stay_on_while_plugged_in` 等历史设置 → 只读检查并清理确认无用的残留（不动用户自己的文件）。
