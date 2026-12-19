# 绝区零分辨率助手

在 Android 上通过临时调整屏幕尺寸，改变《绝区零》启动时估算的 3D 渲染比例。助手不修改游戏文件，不读取游戏进程内存。需要 Android 11 或更高版本，使用 Shizuku 的 ADB 模式即可，也可用 Root。

| 区服 | 包名 | 验证情况 |
| --- | --- | --- |
| 国际服 | `com.HoYoverse.Nap` | 已有实际进图生效反馈 |
| 官服 | `com.miHoYo.Nap` | 已用实际日志验证进图识别，渲染比例待实测 |
| B 服 | `com.miHoYo.Nap.bilibili` | 支持选择包名和解析启动入口，实际进图效果待验证 |

## 使用

1. 安装助手，启动 Shizuku。打开助手，选择区服和授权方式，点“读取”并授权。
2. 想沿用游戏自己的画质设置，点“正常启动”。想调整渲染比例，建议先在游戏内将“渲染精度”设为最高。在助手中选择与游戏设置一致的“估算模式”，默认是 TAA。使用 SMAA 或关闭抗锯齿时选“SMAA 或关闭”。该选择按区服记忆，只影响临时启动尺寸。
3. 选择目标比例并点“以 75% 启动”等相应按钮。若游戏已在运行，需要重启游戏，请先保存进度。
4. 正常登录并进入 3D 场景。检测到进图后，助手会短暂切到桌面、还原启动前的屏幕尺寸，再返回同一游戏进程。若已切到其他应用，助手只还原尺寸，不主动拉回游戏。
5. **进图后仍是小屏**时，切回助手，选择启动时的区服，点“恢复全屏并返回游戏”。窄屏下按钮在页面顶部。请等 3D 场景出现后再操作，登录页也有一次场景加载。若游戏已退出，按钮会显示“恢复全屏”。

“恢复全屏”会尽量保留当前这一局的比例。想重新使用游戏自身的画质时，点“按原画质重启”并确认，或退出游戏后从桌面正常打开。游戏已经在正常运行时，左侧按钮显示“返回游戏”，点击可回到当前进程。

也可以提前编辑系统的快捷设置面板，添加“绝区零恢复全屏”磁贴。先在助手里选好区服并完成授权。进图后若没有自动恢复，下拉面板点一次磁贴即可。磁贴使用助手上次选择的区服和授权方式，没有对应的临时尺寸时不会修改屏幕。

临时尺寸作用于整个系统。已有自定义 `wm size` 时，助手按这个尺寸估算全屏画面，完成后还原该值。若启动期间手动改成其他尺寸，助手会保留新设置。提前退出游戏时也会尝试还原。若后台监听被系统终止，请回到助手点“读取”再恢复。

## 原理与限制

在已观察到的游戏版本中，启动和登录后加载画质配置时，游戏根据当时的屏幕长边计算渲染比例。默认 TAA 下，比例约为 `1080 / 启动长边 / 1.1`。SMAA 或关闭抗锯齿时按 `1080 / 启动长边` 估算。游戏进程在尺寸恢复时如果保留这个比例，全屏后的 3D 画面就会使用新的渲染尺寸。

Android 有一项针对单个应用的窗口设置 [`FORCE_RESIZE_APP`](https://developer.android.com/about/versions/12/reference/compat-framework-changes#force_resize_app)。它让系统允许游戏窗口调整大小，减少恢复全屏时游戏被重启的情况。按比例启动时，助手会先读取原值，在系统支持时临时启用它。恢复全屏或提前退出时，助手会用 [Android 用于保留当前进程的选项](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-13.0.0_r1/services/core/java/com/android/server/am/ActivityManagerShellCommand.java#L3056-L3165) `--no-kill` 尝试撤销本次改动。原本已开启的设置会保留，原本明确关闭的会还原为关闭。若系统拒绝撤销，助手不会改用会终止游戏的重置方式。

助手仅根据启动记录和进程号显示“本局目标”，无法实测游戏内部的渲染尺寸。进图后调整渲染精度、抗锯齿或画质预设也可能使比例回落，需要重新通过助手启动。更高的渲染比例会增加 GPU 负载、显存占用和耗电。

### 恢复全屏时游戏重启

若助手提示游戏可能重启，且确实遇到这一问题，可以在开发者选项里尝试开启“强制将活动设为可调整大小”，回到助手点“读取”后重新启动游戏。它会影响所有应用，助手不会自动更改这个开关。测试完可按需恢复原设置。

在 Android 11 模拟器上，固定横屏的测试应用在恢复尺寸时曾被系统关闭。手动开启上述选项后，同一进程可以恢复全屏。具体表现取决于系统和游戏版本。可参考 Android 11 的[尺寸兼容判断](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-11.0.0_r1/services/core/java/com/android/server/wm/ActivityRecord.java#L6409-L6425)和[开发者选项处理](https://github.com/aosp-mirror/platform_frameworks_base/blob/android-11.0.0_r1/services/core/java/com/android/server/wm/WindowManagerService.java#L914-L920)。

### 进图判断

- 启动前记录游戏 `files/LogDir` 下最新的 `NAP_*.log` 的位置，按完整行增量检查本次启动后的内容，支持同名追加、截断和日志轮换。文件不可读或迟迟没有新进图事件时，尝试从本次启动、当前游戏 PID 的 `logcat` 中筛选相同事件。
- 进入场景前先等一组有序事件。可以是 `CloseLoginSuccess`，也可以是 `OnClickEnterGame state=EnterGame` 后出现 `PrepareNextSceneData`，或是 `OnAvatarLoadFinished` 后出现 `OnAllEntityLoadFinish`。
- 接下来出现 `OnAllLoadingFadeOut`、独立的 `EnterScene` 或场景切换完成标记，才会触发自动恢复。中途出现退出流程、返回登录或补下载标记时，重新等待下一次进图。
- 如果游戏版本不再输出这些标记，请用手动恢复。长时间未识别到进图时，监听器会在约两小时后尝试还原屏幕并清理本次比例记录。
- 助手在 `/data/local/tmp/zzz-scale-*.state` 保存自身的恢复信息和进程记录，不保存日志内容。空文件 `/data/local/tmp/zzz-scale-worker.lock` 用于协调助手、磁贴和 ADB 的并发操作。一次只引导一个区服。

### 示例尺寸

以下按全屏 2560 × 1440、最高渲染精度和默认 TAA 估算。

| 目标渲染比例 | 临时启动尺寸 | 恢复全屏后预计 3D 尺寸 |
| ---: | ---: | ---: |
| 跟随游戏（默认） | — | 982 × 552（38.4%） |
| 50% | 1964 × 1104 | 1280 × 720 |
| 65% | 1510 × 850 | 1664 × 936 |
| 75% | 1310 × 736 | 1920 × 1080 |
| 85% | 1156 × 650 | 2176 × 1224 |
| 100%（原生） | 982 × 552 | 2560 × 1440 |

竖屏手机会保持原方向并尽量保持宽高比。例如 1080 × 2400 目标 75% 时，TAA 的临时尺寸为 590 × 1310，SMAA 或关闭抗锯齿时为 648 × 1440。

## ADB 命令行操作

先安装助手 APK。多设备时用 `-s 设备序列号` 或 `ANDROID_SERIAL`，多区服并存时建议每条命令都用同一个 `--pkg 包名`。默认使用 ADB 权限，设备有 Root 时可选 `--root`。

```sh
python3 tools/adb_scale.py status
python3 tools/adb_scale.py launch 75

# 游戏内使用 SMAA 时，按非 TAA 模式估算。关闭抗锯齿时可用 --aa off
python3 tools/adb_scale.py --pkg com.miHoYo.Nap --aa smaa launch 75

# 进入 3D 场景后手动恢复屏幕并切回游戏
python3 tools/adb_scale.py --pkg com.miHoYo.Nap resume

# 按游戏自身的画质启动。若游戏已在运行，此命令会直接重启游戏
python3 tools/adb_scale.py --pkg com.miHoYo.Nap normal

# 取消引导。若当前没有引导任务，此命令会清除指定区服的窗口调整兼容开关
# 仅在确认需要清除旧设置时使用
python3 tools/adb_scale.py --pkg com.miHoYo.Nap restore
```

状态中的 `physW/H` 是物理尺寸，`overrideW/H` 是系统当前设置的覆盖值，`baseW/H` 是助手预期恢复的全屏尺寸。`temporary` 表示当前区服正在使用助手的临时尺寸，`watching` 表示自动恢复监听仍在运行。监听期间，`logReadable` 表示本次查询的授权方式能找到可读的游戏日志。刚启动时日志可能尚未创建。`resizeWarning` 提示恢复尺寸时游戏可能重启。

## 构建与测试

使用 JDK 17 或更高版本和 Android SDK 36。

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug

# 存在 signing/signing.properties 时生成签名版
./gradlew :app:assembleRelease :app:lintRelease
```
