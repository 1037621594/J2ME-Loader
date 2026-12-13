# 帧生成（Frame Generation）—— GPU 运动补偿插帧

> 目标：在**不改动 MIDlet 逻辑时序**的前提下，把 J2ME 游戏 10~30fps 的画面插值到屏幕刷新率（或用户设定的上限）。
>
> 状态：区域运动补偿版本尚未编译或实机验证。目标为 Android 12 及以上，沿用 OpenGL ES 2.0 渲染路径。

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
                                             └ FrameInterpolator.render(now, filter)
                                                 ├ 不满足条件 → false → 上传原始帧
                                                 └ GpuFrameGen
                                                     ├ 新帧对：上传纹理、CPU 区域匹配、上传覆盖图
                                                     └ 每个呈现帧：按实际倍率合成 → 直接采样输出纹理
```

### 区域运动补偿

旧版逐像素选位移，可能把发梢留在原位，同时将身体移到中间位置。新版将是否插帧的决定放到整个变化区域。游戏快照仍用 SRC 模式覆盖复用位图，生成帧不参与后续估计。

1. **提取区域**：在游戏帧锁内复制两帧像素，释放锁后在 GL 线程计算。按 8×8（标准）或 4×4（精细）块找出变化边界，合并搜索半径内相邻的矩形。矩形不是游戏提供的精灵边界，一个区域可能包含多个物体。
2. **估计位移**：每个区域只选一个整数位移。对变化点及其四邻域作双向匹配，分数不足或多个候选过于接近时放弃该区域。若整屏平移的重叠区完全一致，则用整屏滚动路径。
3. **验证轮廓**：沿位移追踪颜色完全相同的像素，生成前后两帧的前景覆盖图。要求所有变化点都能被解释。若某点在两端都被遮挡，但中途需要露出未知背景，放弃整个区域。
4. **GPU 合成**：每对帧上传一次 RGBA8 图，RG 存偏移量加 128，R 为 0 表示回退。A 的 1、2 位值分别标记前帧和当前帧的前景，4 表示整屏滚动。每次呈现使用相同的区域位移对称取整，移走处取当前帧背景，尚未到达处取前帧背景。保持像素硬边时只取较近的对齐样本，关闭时仅混合已对齐样本。
5. **回退**：部分区域无法确认时，整片取时间较近的原帧。没有可用区域、估计期间来了新帧或已超过播放窗口时，直接显示最新游戏帧。场景变化大时平滑度可能降低。

### 帧生成放大倍数

在游戏配置的 OpenGL ES 模式下，选择「运动估计精度」下方的「帧生成放大倍数」。配置按游戏保存为 `FrameGenScale`，旧配置缺省为自动。倍率只作用于中间帧的 GPU 合成，不改变游戏分辨率、布局、输入坐标或截图尺寸。

| 配置 | 240×320 游戏的合成尺寸 | 水平和垂直位移步长 |
|---|---|---|
| 自动（0） | 设备允许时 960×1280 | 按实际倍率 |
| 原始（1×） | 240×320 | 1 像素 |
| 2× | 480×640 | 1/2 像素 |
| 4× | 960×1280 | 1/4 像素 |

自动从 4× 开始，在 1920×1080 的总像素预算内选最高档；手动放大上限为 3840×2160 个像素。超过预算、纹理或视口尺寸限制、输出纹理分配或 FBO 创建失败时逐级降档。片段着色器高精度不足时使用 1×。自动模式不按实时帧率调节。可在 Logcat 中筛选 `GpuFrameGen`，查看 `requested scale` 和 `output` 后的实际尺寸和倍率。

运动估计和覆盖图仍使用原始分辨率。对倍率 `S`，GPU 先把运动位移 `mv × t × S` 对称取整，再从放大网格映射回原始像素取样。遮挡检查包含子像素平移时可能采到的相邻原始像素。显示端直接采样合成纹理，按实际纹理尺寸更新滤镜的 `uTexelDelta`，回到真实帧时恢复原始尺寸。

4× 的合成像素数为原始的 16 倍。建议在同一场景对比 1× 和 4× 的慢速横移与斜向移动，负载过高时选 2×。更小的步长能减少位移取整造成的跳动，不能修复错误的运动匹配。无法确认前景覆盖的区域仍会回退到真实帧。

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
| `lcdui/graphics/RegionMotion.java` | 区域合并、双向匹配、遮挡验证、覆盖图生成 |
| `lcdui/graphics/GpuFrameGen.java` | GLSL ES 1.00 合成、纹理/FBO 管理、状态保存恢复 |
| `lcdui/graphics/FrameInterpolator.java` | 帧对快照池、场景切换/静止检测、时间线、最大帧率节流、GL 资源生命周期 |
| `lcdui/Canvas.java` | `setFrameGen()` / `setFrameGenPixelSnap()` / `setFrameGenMaxFps()` / `setFrameGenEnabled()`；新帧上报；`onDrawFrame` 接入；vsync 驱动与节流；截图读原始帧 |
| `lcdui/overlay/FpsCounter.java` | 拆成「游戏帧率 / 呈现帧率」双计数 |
| `shell/MicroLoader.java`、`MicroActivity.java`、`res/menu/midlet_displayable.xml` | 应用配置、运行时「帧生成」菜单开关（仅 OpenGL ES 模式显示） |
| `config/ProfileModel.java`、`ProfilesManager.java` | `FrameGenMode`、`FrameGenPixelSnap`、`FrameGenMaxFps`、`FrameGenBlockSize`、`FrameGenScale`（缺省 0 = 自动） |
| `config/ConfigActivity.java`、`res/layout/activity_config.xml`、`res/values*/arrays.xml`、`strings.xml` | 配置项 UI 与文案（英文 + 简体中文） |

不再需要：ncnn、RIFE 模型、`libj2merife.so`、CI 下载脚本、NDK 相关改动。

---

## 四、可调参数

| 位置 | 常量 | 默认 | 含义 |
|---|---|---|---|
| `FrameInterpolator` | `SCENE_CUT_THRESHOLD` | 24 | 帧间平均绝对差超过即判为切场景 |
| `FrameInterpolator` | `STATIC_THRESHOLD` | 0.35 | 低于即判为静止 |
| `FrameInterpolator` | `EDGE_EPSILON` | 0.02 | 接近当前帧时直接用原始帧 |
| `GpuFrameGen` | `DEFAULT_BLOCK` | 8 | 提取变化边界的块大小，精细模式为 4 |
| `RegionMotion` | `RADIUS` | 16 | 横纵各 ±16 像素，步长 1 |
| `RegionMotion` | `SAMPLE_COUNT` | 64 | 每区域最多采样的变化点数，精细模式为 128 |
| `RegionMotion` | `MAX_REGIONS` | 32 | 提取过程中超出此数量时跳过本帧对 |

---

## 五、已知限制 / 待验证

- 真机观察时先开启「保持像素硬边」，让角色横移、反向、急停。用系统录屏逐帧看头发、身体轮廓和刚露出的背景。应用内截图读取原始帧，不能用它判断中间帧质量。关闭插帧后仍能看到的残影还需排查游戏原始绘制和显示链路。
- 少于 8 个变化像素的区域不插帧。精细模式增加匹配采样和 CPU 开销。着色器编译或 FBO 创建失败时会自动关闭插帧并弹出 Toast。
- 单帧位移超过约 16 像素的运动跟踪不到。低帧率游戏里的快速滚动可能退回原始帧。
- 区域匹配适合纯平移。旋转、缩放、换姿、半透明轮廓、同时滚动背景和移动人物时，可能频繁回退。回退时应同时观察轮廓是否完整、动作是否仍有中间位置，不能只看呈现帧率。
- **软件渲染模式不支持**（设计上只做 GLES）。
- 帧生成开启时 FPS 悬浮显示为「游戏帧率 / 呈现帧率」。
