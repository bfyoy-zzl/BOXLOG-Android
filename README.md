# BOXLOG Android

面向物流开箱取证的 Android 录像应用：实时取景、条码扫描触发录制、异常指令截尾保存、成片自带单号与时间戳水印。

## 功能

- **扫码驱动录制**：ML Kit 离线识别 CODE_128 / CODE_39 / QR_CODE，命中单号后按状态机自动起录、并单、停录。
- **异常截尾**：`DelayRingBuffer` 在编码写入阶段丢弃尾部帧，异常指令只保留前半段，**不做**事后 FFmpeg 裁剪。
- **水印与时间戳**：OpenGL 管线把相机流与水印位图合成后直接送入 MediaCodec，成片即带水印。
- **录制落盘**：先写 fMP4 分片，结束后由 `StandardMp4Remuxer` 重封装为标准 MP4（相册可识别、带正确时长）。
- **历史与书签**：按单号检索录像、打标签、生成指令卡。
- **方向与画幅**：竖屏/横屏自动跟随设备，支持手动补转 180°、镜像、等比裁剪（cover）与完整留边（contain）。

## 技术栈

| 组件 | 版本 |
|---|---|
| Kotlin | 2.1.20 |
| AGP / Gradle | 8.11.1 / 8.13 |
| compileSdk / targetSdk / minSdk | 36 / 34 / 26 |
| Compose BOM + Material3 | 2024.10.01 |
| CameraX | 1.4.1 |
| ML Kit barcode-scanning | 17.3.0（离线） |
| ZXing | 3.5.3 |
| DataStore Preferences | 1.1.2 |

## 架构

```
model / scanner / state / storage / recorder(纯逻辑)
                     ↓
        RecordingSink（副作用出口）
                     ↓
     recorder(Android: CameraX + MediaCodec + GL)
                     ↓
                ui (Compose)
```

- 纯逻辑层不依赖 Android，全部可 JVM 单测（`CameraFit`、`DelayRingBuffer`、`EncoderCanvas`、`Fmp4SegmentWriter`、状态机、命名与书签、条码过滤）。
- 状态机的副作用统一走 `RecordingSink`，禁止在状态机内直接调 Android API。

### 渲染管线要点

相机 OES 纹理的采样矩阵由 `SurfaceTexture.getTransformMatrix()` 提供，**已包含传感器旋转**；摆正与裁剪全部由顶点 MVP 承担（对齐 CameraX 官方 OpenGL 渲染模型）：

```
vTexCoord = stMatrix * uv          // 仅采样，不叠加旋转
gl_Position = uMvp * position      // Model(旋转+映射) * View(中心/上方向) * Projection(视口扩展)
```

- 视口角 = `180 - 纹理旋转 + 屏幕旋转`；
- 编码与预览各自独立 Center-Crop（`scale = min(bufferW/targetW, bufferH/targetH)`），只等比缩放，绝不拉伸；
- 渲染顺序：相机画面 → 目标画布 → 水印与角标（水印不参与相机旋转）。

## 构建

需要 JDK 17 与 Android SDK（compileSdk 36）。

```bash
# local.properties 中写自己的 SDK 路径：sdk.dir=...
./gradlew assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`

## 验证

```bash
./gradlew testDebugUnitTest lintDebug
```

当前基线：77 项单测通过、lint 0 error。

## 说明

调试包支持一个自检入口，用于在无人工点击时复现方向/镜像链路：

```bash
adb shell am start -n com.boxlog.app/.MainActivity --ez diag_run true
```

运行后会自动执行「开预览 → 录单 → 镜像 → 旋转 180° → 停止」，相机管线参数写入 `files/camera_pipeline.log`，同时输出到 logcat 的 `BOXLOG_CAMERA` 标签。
