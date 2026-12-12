# 帧生成（Frame Generation）方案 —— RIFE

> 目标：在**不改动 MIDlet 逻辑时序**的前提下，把 J2ME 游戏 15~30fps 的画面插值到屏幕刷新率（60/90/120Hz）。
>
> 状态：代码已全部写完，**尚未编译、尚未实机验证**。

---

## 一、选型结论

| 方案 | 结论 |
|---|---|
| **RIFE v4.6 + ncnn（CPU）** | ✅ 采用。MIT / BSD-3-Clause；v4 起支持**任意 timestep**，正好匹配"按 vsync 连续变化的 t"；v4 只有单个 `flownet`（约 10MB）；上游已有现成的 CPU 推理路径 |
| rife-anime / v2 / v3 | ❌ 不支持任意 timestep 或体积过大 |
| MNN / TFLite / ONNX Runtime | ❌ 需自行转模型，生态不如 ncnn 直接 |
| OpenCV DIS 光流 | ❌ 备选；Android SDK 体积大 |
| FFmpeg minterpolate | ❌ GPL |
| FSR3 Frame Generation | ❌ 需要运动矢量 + 深度，面向 3D 管线 |
| 自写 GPU 块匹配 | ❌ 已放弃（被 RIFE 取代） |

RIFE v4 CPU 推理的精确契约（已对照上游 `src/rife.cpp` 的 `process_v4_cpu()` 核实）：

- 输入 blob：`in0` / `in1`（RGB，宽高 pad 到 **32 的倍数**，零填充，归一化到 0~1）、`in2`（timestep，`w_padded × h_padded × 1`，整张填 `t`）
- 输出 blob：`out0`（padded，0~1，3 通道），裁掉 padding 后 `*255 + 0.5`
- 必须注册自定义层 **`rife.Warp`**（上游实现已移植，见 `cpp/rife/warp.cpp`）

---

## 二、已实现的结构

```
游戏线程                         GL 线程（每 vsync）                插帧线程
paint() / flushBuffer()
  └ offscreen → offscreenCopy
  └ notifyNewFrame()
      └ FrameInterpolator.onNewFrame()   ← 快照 prev/curr、场景切换/静止检测、时间戳
      └ FpsCounter.incrementGame()
      └ GLRenderer.scheduleVsync()  ──►  Choreographer → requestRender()
                                        └ onDrawFrame()
                                            └ FrameInterpolator.getFrame(now)
                                                ├ t≈0 → prev
                                                ├ t≈1 / 切场景 / 静止 / 无收益 → null（用原始帧）
                                                ├ 已算好的中间帧 → 插值帧
                                                └ 否则 → prev

新帧到达时 onNewFrame() 提交任务 ──► 插帧线程 RifeNative.interpolate()（ncnn CPU, RIFE v4）
                                      └ 像素硬边吸附 → 按帧对发布
```

### 涉及文件

| 文件 | 改动 |
|---|---|
| `app/src/main/cpp/rife/rife_ops.h`、`warp.cpp` | CPU 版 `Warp` 自定义层（移植自上游 MIT 代码，去掉 Vulkan 管线） |
| `app/src/main/cpp/rife/rife_jni.cpp` | JNI 封装：`nativeInit` / `nativeInterpolate` / `nativeRelease` |
| `app/src/main/cpp/Android.mk` | 新增**可选**模块 `j2merife`（链接预编译 ncnn；缺库则跳过，不影响原有构建） |
| `javax/microedition/lcdui/graphics/RifeNative.java` | JNI 桥接 + 从 assets 解出模型；库或模型缺失时优雅降级 |
| `javax/microedition/lcdui/graphics/FrameInterpolator.java` | 帧时间线、快照池、场景切换/静止检测、无收益跳过、像素硬边吸附、单任务工作线程、结果缓存 |
| `javax/microedition/lcdui/Canvas.java` | `setFrameGen()` / `setFrameGenPixelSnap()` / `setFrameGenEnabled()`（运行时）；新帧上报；GL 模式 vsync 驱动并上传插值帧；截图读原始帧 |
| `javax/microedition/lcdui/overlay/FpsCounter.java` | 拆成"游戏帧率 / 呈现帧率"双计数 |
| `javax/microedition/shell/MicroLoader.java` | 应用配置 + 运行时开关接口 |
| `javax/microedition/shell/MicroActivity.java`、`res/menu/midlet_displayable.xml` | 运行时"帧生成"菜单开关（仅 OpenGL ES 模式显示） |
| `ru/playsoftware/j2meloader/config/ProfileModel.java` | 新增 `FrameGenMode`、`FrameGenPixelSnap`，`VERSION` 3 → 4 |
| `ru/playsoftware/j2meloader/config/ProfilesManager.java` | `loadConfig()` 增加 `case 3` 迁移 |
| `ru/playsoftware/j2meloader/config/ConfigActivity.java`、`res/layout/activity_config.xml`、`res/values/arrays.xml`、`res/values*/strings.xml` | 配置项 UI 与文案（英文 + 简体中文） |
| `.github/scripts/fetch-framegen-deps.sh`、`.github/workflows/build-debug-apk.yml` | CI 自动拉取 ncnn 预编译库 + RIFE 模型（失败不影响构建） |

### 关键行为

- **呈现解耦**：GL 模式仍是 `RENDERMODE_WHEN_DIRTY`，但帧生成开启时由 `Choreographer` 在每个 vsync 触发 `requestRender()`，播完当前帧对就停，静止画面不空转。
- **时间线**：`t = (now - 当前帧到达时刻) / 帧间隔估计`（帧间隔用 EMA，范围限制在 8~100ms）。
- **延迟**：插值模式天然 **+1 个游戏帧**（30fps ≈ 33ms）。
- **预生成**：新游戏帧到达时就按 `round(游戏帧间隔 / 屏幕刷新间隔) - 1`（1~3 帧）算出中间帧位置 `k/(n+1)`，由插帧线程依次生成；GL 线程只取已经算好的帧，不再在 vsync 时按当时的 `t` 临时提交任务。
- **回退**：中间帧还没算好时继续显示上一帧（不会时间倒流）；新帧对到达后未完成的任务会被丢弃。
- **耗时日志**：logcat 过滤 `FrameInterpolator`，每 8 次推理打印一次平均耗时；若 `耗时 × 帧数 > 游戏帧间隔` 会给出警告，此时中间帧基本赶不上显示。
- **场景切换 / 静止**：帧间平均绝对差 > 24 判为切场景、< 0.35 判为静止，两种情况都直接显示原始帧，不跑推理。
- **无收益自动跳过**：游戏帧间隔已接近屏幕刷新间隔（≤ 1.1 倍）时不做插帧，只增加延迟没有意义。
- **像素硬边吸附**（可关）：插值结果里与真实像素足够接近的像素会被吸附回真实像素，避免 AI 把像素画边缘抹糊。
- **运行时开关**：菜单里可随时开/关（仅 OpenGL ES 图形模式显示该菜单项），方便对比效果。
- **FPS 计数**：帧生成开启时显示"游戏帧率 / 呈现帧率"。
- **截图**：帧生成开启时强制读 `offscreenCopy`，避免截到插值帧。
- **自定义 shader**：完全不受影响——插值帧只是换了一张要上传的位图，仍走原有 `ShaderProgram`。
- **仅 OpenGL ES 模式生效**：其他图形模式不创建插值器，配置项置灰。

---

## 三、外部依赖

### 自动（CI）

`.github/scripts/fetch-framegen-deps.sh` 会拉取：

- ncnn 最新 release 的 `*-android.zip` → `app/src/main/cpp/ncnn/<abi>/{include/ncnn, lib/libncnn.a}`
- rife-ncnn-vulkan 最新 release 的 `*-ubuntu.zip` → `app/src/main/assets/rife/flownet.{param,bin}`（取 `models/rife-v4.6/`）

workflow 里该步骤是 `continue-on-error`，下载失败时 `Android.mk` 会跳过 `j2merife` 模块，APK 照常构建，只是没有帧生成。

### 手动（本地）

1. **ncnn 预编译库**：解压到 `app/src/main/cpp/ncnn/<abi>/{include/ncnn, lib/libncnn.a}`，每个要构建的 ABI 都要有。
2. **RIFE v4 模型**：`models/rife-v4.6/flownet.param` 与 `flownet.bin` 放到 `app/src/main/assets/rife/`，运行时会被解到 `filesDir/rife/` 后加载。

缺任何一个时，`RifeNative` 判定不可用，`FrameInterpolator` 自动把模式置为关闭。

---

## 四、可调参数（`FrameInterpolator` 顶部）

| 常量 | 默认 | 含义 |
|---|---|---|
| `SCENE_CUT_THRESHOLD` | 24 | 帧间平均绝对差超过即判为切场景 |
| `STATIC_THRESHOLD` | 0.35 | 低于即判为静止，跳过推理 |
| `MAX_GENERATED` | 3 | 两个游戏帧之间最多生成的中间帧数 |
| `STEP_SLACK` | 0.1 | 中间帧可比理论位置提前显示的比例，吸收 vsync 抖动 |
| `EDGE_EPSILON` | 0.02 | 靠近端点时直接用真实帧 |
| `PIXEL_SNAP_THRESHOLD` | 24 | 三通道差值之和低于此值的插值像素吸附回真实像素 |

线程数在 `RifeNative.init()`：`availableProcessors() - 1`。

---

## 五、已知限制 / 待验证

- **未编译、未实机验证**：JNI 层、推理耗时、UI 布局都没有跑过。
- **性能未实测**：每帧需要多个插值帧（120Hz/30fps ≈ 3 个）。若 CPU 推理跟不上，只能拿到 2x 效果；届时可考虑 ncnn Vulkan 路径（注意 Vulkan 与 GLES 上下文不共享，数据搬运要另行处理）。
- **像素风仍可能被软化**：像素硬边吸附只能消除"接近真实像素"的模糊，运动中的新内容仍会偏软。
- **软件渲染模式不支持**（设计上就只做 GLES）。
- **CI 脚本依赖外部 release 资产名**：若上游改名，脚本会打印可用资产名并失败（不影响构建）。
