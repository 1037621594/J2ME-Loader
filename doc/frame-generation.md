# 帧生成（Frame Generation）—— GPU 运动补偿插帧

> 目标：在**不改动 MIDlet 逻辑时序**的前提下，把 J2ME 游戏 10~30fps 的画面插值到屏幕刷新率（或用户设定的上限）。
>
> 状态：双向运动补偿版本尚未编译或实机验证。目标为 Android 12 及以上，沿用 OpenGL ES 2.0 渲染路径。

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

`FrameInterpolator` 用 `PorterDuff.Mode.SRC` 将游戏帧完整覆盖到复用位图，避免半透明像素与池中几帧前的内容叠加。生成的中间帧不作为下一对帧的输入。

1. **双向运动估计**（每对游戏帧一次）：标准块 8×8，精细块 4×4。静止块直接输出零位移。其余块分别从前帧查当前帧、从当前帧查前帧。先检查 ±1 像素的小位移，再在 ±16 像素内按步长 2 粗搜，每个候选取 9 个交错采样点，最后对最佳粗搜结果做 ±1 像素的全块精修。RGBA8 纹理的 RG 存正向位移，BA 存反向位移，均加 127 编码。写运动场时临时关闭抖动。
2. **像素合成**（每个呈现帧一次）：候选来自本块及相邻八块。每个位移 `mv` 只对 `t·mv` 做一次对称取整，得到前帧坐标 `a`，当前帧坐标固定为 `a + mv`。在这两个坐标回查运动场，并检查中心及上下左右的颜色与透明度。双向一致的候选优先；仅单向支持时要求更严格的邻域匹配。两帧原位置近似相同时还要求双向一致且两个端点都发生变化，避免把邻近人物拖到静止背景上。
3. **遮挡处理**（合成阶段内）：没有可靠候选时，如果仅能确认旧轮廓已离开，使用当前帧露出的背景；如果仅能确认新轮廓尚未到达，使用前帧背景。其余情况取时间上较近的真实帧原像素。「保持像素硬边」只影响匹配成功的像素，开启取较近帧的对齐样本，关闭才混色。

结果用 `glCopyTexImage2D` 拷进渲染器原来的 `bgTextureId`，后续仍走原有缩放滤镜和自定义 shader。渲染前后保存并恢复 program、framebuffer、viewport、活动纹理单元和单元 0 的纹理绑定。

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
| `GpuFrameGen` | `DEFAULT_BLOCK` | 8 | 标准 8，精细 4（像素） |
| `GpuFrameGen` 着色器 | 粗搜半径 / 步长 | 16 / 2 | 单帧最大可跟踪位移约 16 像素 |
| `GpuFrameGen` 着色器 | `penalty` | 0.001 / 像素 | 对块平均误差附加位移惩罚，平坦区域偏向零运动 |
| `GpuFrameGen` 着色器 | 中心误差上限 | 0.04 | RGBA 各通道归一化绝对差的最大值 |
| `GpuFrameGen` 着色器 | `crossError` 上限 | 双向 0.32，单向 0.08 | 上下左右四个邻点的误差之和 |

---

## 五、已知限制 / 待验证

- 真机观察时先开启「保持像素硬边」，让角色横移、反向、急停。用系统录屏逐帧看头发、身体轮廓和刚露出的背景。应用内截图读取原始帧，不能用它判断中间帧质量。关闭插帧后仍能看到的残影还需排查游戏原始绘制和显示链路。
- 细小物体仍可能被块内背景主导。精细模式可缩小块，但块数约为标准模式的四倍；大面积滚屏时双向估计开销更明显。着色器编译或 FBO 创建失败时会自动关闭插帧并弹出 Toast。
- 单帧位移超过约 16 像素的运动跟踪不到。低帧率游戏里的快速滚动可能退回原始帧。
- 块匹配不处理旋转、缩放或精灵换姿。遮挡无法确认时局部回退可能表现为跳动或闪烁。
- **软件渲染模式不支持**（设计上只做 GLES）。
- 帧生成开启时 FPS 悬浮显示为「游戏帧率 / 呈现帧率」。
