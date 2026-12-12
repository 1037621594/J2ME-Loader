# 帧生成（Frame Generation）—— GPU 运动补偿插帧

> 目标：在**不改动 MIDlet 逻辑时序**的前提下，把 J2ME 游戏 10~30fps 的画面插值到屏幕刷新率（或用户设定的上限）。
>
> 状态：已编译、已在真机上看过旧的 RIFE 方案的日志；**GPU 方案尚未实机验证**。

---

## 一、为什么放弃 RIFE（ncnn CPU）

真机（PGT-AN00，Android 16，arm64）日志：模型加载 89ms，平均推理 66.6ms/帧，游戏帧间隔平均 79.5ms（约 12.6fps）。
90Hz 屏幕下每对帧要生成 3 个中间帧，约 200ms，远超 80ms 预算，中间帧基本来不及显示。
另外它需要约 10MB 模型、预编译 ncnn、JNI、CI 下载脚本，还带来了 NDK 22 与新版 libc++ 的兼容问题。

## 二、当前方案

```
游戏线程                          GL 线程（每个呈现帧）
paint() / flushBuffer()
  └ offscreen → offscreenCopy
  └ notifyNewFrame()
      └ FrameInterpolator.onNewFrame()  ← 快照 prev/curr、场景切换/静止检测、时间戳
      └ FpsCounter.incrementGame()
      └ GLRenderer.scheduleVsync() ──► Choreographer（按最大帧率节流）→ requestRender()
                                         └ onDrawFrame()
                                             └ FrameInterpolator.render(now, bgTexture)
                                                 ├ 不满足条件 → false → 上传原始帧
                                                 └ GpuFrameGen
                                                     ├ 新帧对：上传纹理 + 运动估计 pass
                                                     └ 每个呈现帧：warp pass → 拷贝到 bgTexture
```

### GPU 两个 pass（`GpuFrameGen`）

1. **运动估计**（每个游戏帧对一次）：以 8×8 像素为一块，每块一个片段。先在 ±16 像素内以 2 像素步长粗搜（每个候选取 4×4 个采样点，加一个偏向零运动的小惩罚），再在最佳点 ±1 像素内用全部 64 个像素精修。结果写入一张 `ceil(w/8) × ceil(h/8)` 的 RGBA8 纹理（R、G 存位移 + 127）。
2. **warp**（每个呈现帧一次）：对每个像素，沿运动向量分别在上一帧（`p - t·mv`）和当前帧（`p + (1-t)·mv`）取样；同时尝试零运动、本块向量、以及沿向量回溯一次后的向量，选误差最小者。两次取样差异过大（遮挡、向量错误）时退回到较近的那一帧的原位置像素，不会比原始帧更差。「保持像素硬边」开启时直接取较近帧的取样结果，不混色；关闭时按 `t` 线性混合。

结果用 `glCopyTexImage2D` 拷进渲染器原来的 `bgTextureId`，所以缩放滤镜、自定义 shader 完全不受影响。所有 GL 状态（当前 program、framebuffer、viewport、活动纹理）在 pass 前后保存并恢复。

### 时间线

- 新游戏帧 N 到达时，帧对 (N-1, N) 开始播放，`t = (now - 到达时刻) / 帧间隔估计`（帧间隔用 EMA，限制在 8~200ms）。
- 延迟：天然 **+1 个游戏帧**（12fps ≈ 80ms，30fps ≈ 33ms）。
- 场景切换（帧间平均绝对差 > 24）、静止（< 0.35）、无收益时，直接显示原始帧，不加延迟。
- **无收益**：游戏帧间隔 ≤ 呈现间隔的 1.1 倍时不插帧。呈现间隔 = `max(屏幕刷新间隔, 1/最大输出帧率)`。
- 帧对播完后总会再呈现一次当前帧，所以静止时屏幕停在真实帧上。

### 最大输出帧率

配置页「最大输出帧率」：跟随屏幕刷新率 / 30 / 45 / 60 / 90 / 120 / 144。`Choreographer` 回调里按该值节流 `requestRender()`（`FrameInterpolator.shouldPresent()`），低于屏幕刷新率时可省电；高于屏幕刷新率时等同于屏幕刷新率。

---

## 三、涉及文件

| 文件 | 说明 |
|---|---|
| `lcdui/graphics/GpuFrameGen.java` | 两个 GLSL ES 1.00 着色器、纹理/FBO 管理、状态保存恢复 |
| `lcdui/graphics/FrameInterpolator.java` | 帧对快照池、场景切换/静止检测、时间线、最大帧率节流、GL 资源生命周期 |
| `lcdui/Canvas.java` | `setFrameGen()` / `setFrameGenPixelSnap()` / `setFrameGenMaxFps()` / `setFrameGenEnabled()`；新帧上报；`onDrawFrame` 接入；vsync 驱动与节流；截图读原始帧 |
| `lcdui/overlay/FpsCounter.java` | 拆成「游戏帧率 / 呈现帧率」双计数 |
| `shell/MicroLoader.java`、`MicroActivity.java`、`res/menu/midlet_displayable.xml` | 应用配置、运行时「帧生成」菜单开关（仅 OpenGL ES 模式显示） |
| `config/ProfileModel.java`、`ProfilesManager.java` | `FrameGenMode`、`FrameGenPixelSnap`、`FrameGenMaxFps`（缺省 0 = 跟随屏幕）；`VERSION` 3 → 4 |
| `config/ConfigActivity.java`、`res/layout/activity_config.xml`、`res/values*/arrays.xml`、`strings.xml` | 配置项 UI 与文案（英文 + 简体中文） |

不再需要：ncnn、RIFE 模型、`libj2merife.so`、CI 下载脚本、NDK 相关改动。

---

## 四、可调参数

| 位置 | 常量 | 默认 | 含义 |
|---|---|---|---|
| `FrameInterpolator` | `SCENE_CUT_THRESHOLD` | 24 | 帧间平均绝对差超过即判为切场景 |
| `FrameInterpolator` | `STATIC_THRESHOLD` | 0.35 | 低于即判为静止 |
| `FrameInterpolator` | `EDGE_EPSILON` | 0.02 | 接近当前帧时直接用原始帧 |
| `GpuFrameGen` | `BLOCK` | 8 | 运动块大小（像素） |
| `GpuFrameGen` 着色器 | 粗搜半径 / 步长 | 16 / 2 | 单帧最大可跟踪位移约 16 像素 |
| `GpuFrameGen` 着色器 | `0.3` 惩罚系数 | 0.3 / 像素 | 平坦区域偏向零运动 |
| `GpuFrameGen` 着色器 | 误差阈值 | 0.4 | warp 时两次取样差异（三通道绝对差之和）超过即退回原帧 |

---

## 五、已知限制 / 待验证

- **GPU 方案未实机验证**：着色器能否在目标 GPU 上编译、运动估计效果、warp 误差阈值都需要实测。着色器编译或 FBO 创建失败时会自动关闭，并弹出 Toast 说明原因。
- 小于 8×8 的快速小物体（子弹等）会被背景「投票」掉，退回到原始帧，不会插出来。
- 单帧位移超过约 16 像素的运动跟踪不到。低帧率游戏里的快速滚动可能退回原始帧。
- 块匹配不处理旋转、缩放；遮挡处靠退回原始帧兜底，边缘可能有轻微闪烁。
- **软件渲染模式不支持**（设计上只做 GLES）。
- 帧生成开启时 FPS 悬浮显示为「游戏帧率 / 呈现帧率」。
