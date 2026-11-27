# 开箱录 BOXLOG — AI 智能体开发与测试执行规范（Agent Dev & Test Spec）

> **用途说明**：本文档面向 AI 编程智能体（Coding Agent）与研发工程师，包含完整架构约束、状态机、正则表达式、指令码协议、延迟环形缓冲截尾算法、数据 Schema 及自动化测试用例。智能体应严格按本文档分里程碑完成代码实现与测试验证，不得擅自降级核心取证与防误触机制。

---

## 1. 智能体执行总则与默认技术栈

### 1.1 目标平台与技术栈（一期优先 Android 主力工位机）
- **语言与最低版本**：Kotlin 1.9+，Android `minSdk = 26`（Android 8.0），`targetSdk = 34`。
- **UI 框架**：Jetpack Compose（Material 3），深色高对比度工业风（主色科技蓝 `#1E6FFF`，录制红 `#E53935`，异常警示黄 `#FFB300`）。
- **相机与扫码**：CameraX（`Preview` + `ImageAnalysis`）+ Google ML Kit Barcode Scanning（离线版 `com.google.mlkit:barcode-scanning`）。
- **音视频录制与水印**：CameraX / Camera2 输出至 OpenGL ES 2.0 Surface（实时绘制水印）-> `MediaCodec`（H.264 + AAC）-> 自定义 `DelayRingBuffer` -> 分片 MP4（fMP4）封装器（或 `MediaMuxer` 配合关键帧分片刷盘）。
- **语音播报**：Android 原生 `TextToSpeech`（离线中文语音引擎优先，支持音频焦点管理）。
- **本地存储与配置**：`DataStore Preferences` 存储工位配置；本地文件系统 + 轻量 JSON 元数据索引（或 Room 本地索引，便于毫秒级单号检索）。
- **二维码生成**：ZXing Core（`com.google.zxing:core`），用于设置页一键生成 H 级容错可打印工位指令码卡片。

### 1.2 硬性红线（严禁违反）
1. **严禁使用 FFmpeg 事后重编码裁剪末尾 2 秒**：必须通过内存延迟环形缓冲在编码写入阶段直接丢弃尾帧，确保保存为毫秒级操作。
2. **严禁开启零售商品条码制式**：ML Kit 扫码引擎必须显式禁用 `EAN_13`、`EAN_8`、`UPC_A`、`UPC_E`、`ITF`。
3. **严禁在异常码触发时默认中断录像**：`异常 / 少件 / 破损 / 错发` 四个码默认**仅打标签、记录时间戳书签、更新画面角标，不停止录像**；仅当用户在设置页手动开启 `autoStopOnAbnormal = true` 时才触发截尾保存。
4. **严禁覆盖同单历史视频**：同一单号多次录制必须通过 `_02`、`_03` 序号递增保存。

---

## 2. 推荐工程目录结构

```text
app/src/main/java/com/boxlog/app/
├── BoxLogApp.kt
├── model/
│   ├── AppState.kt                 # 状态机枚举与当前录制上下文
│   ├── SessionConfig.kt            # 工位配置模型（DataStore 持久化）
│   ├── ScanEvent.kt                # 扫码解析结果密封类（Waybill / Command / Ignored）
│   ├── CommandType.kt              # 7 个指令码枚举与元数据
│   └── RecordingRecord.kt          # 视频文件与异常书签元数据模型
├── scanner/
│   ├── BarcodeFilterEngine.kt      # 三层过滤漏斗（纯 Kotlin，100% 单元测试覆盖）
│   └── CameraBarcodeAnalyzer.kt    # CameraX ImageAnalysis 适配器
├── state/
│   └── RecordingStateMachine.kt    # 核心状态机（防抖、3秒保护、30分钟续录过期）
├── recorder/
│   ├── DelayRingBuffer.kt          # 延迟环形缓冲队列（纯 Kotlin，单元测试覆盖）
│   ├── EncodedSample.kt            # 音视频编码帧封装
│   ├── WatermarkGlRenderer.kt      # OpenGL ES 实时水印烧录（时间/单号/工位/异常角标）
│   ├── Fmp4SegmentWriter.kt        # fMP4 防闪退坏档封装写入器
│   └── VideoRecorderController.kt  # 录制生命周期与切单无缝调度
├── audio/
│   ├── VoiceAnnouncer.kt           # TTS 播报封装与队列防堆积
│   └── SystemInterruptMonitor.kt   # 来电、存储空间、电量、温度监控
├── storage/
│   ├── FileNamingHelper.kt         # 规范路径与文件名生成器（单元测试覆盖）
│   ├── BookmarkJsonStore.kt        # 同名异常书签 JSON 读写
│   ├── VideoRepository.kt          # 本地检索、扫码反查、按天自动清理
│   └── CommandCardGenerator.kt     # H 级容错指令码可打印卡片 PNG/PDF 生成
└── ui/
    ├── workbench/WorkbenchScreen.kt    # 主录像工作台 + 伪息屏遮罩 + 手动录单弹窗
    ├── history/HistoryScreen.kt        # 历史视频列表 + 扫码反查 + 异常筛选
    └── settings/SettingsScreen.kt      # 工位配置 + 指令码导出中心
```

---

## 3. 核心配置与状态机规范

### 3.1 工位配置模型（`SessionConfig`）

| 字段名 | 类型 | 默认值 | 取值范围 / 说明 |
| :--- | :--- | :--- | :--- |
| `stationId` | `String` | `"工位01"` | 烧录至水印及元数据 |
| `trimTailMs` | `Long` | `2000L` | `1000L..3000L`，步长 500ms |
| `minRecordDurationMs` | `Long` | `3000L` | 开录后前 3 秒忽略 `STOP` 码 |
| `commandCooldownMs` | `Long` | `3000L` | 同指令码触发冷却时间 |
| `appendExpireMinutes` | `Int` | `30` | 续录码仅对最近 30 分钟内的上一单生效 |
| `autoStopOnAbnormal` | `Boolean` | `false` | 扫异常/少件/破损/错发码后是否自动停止保存 |
| `looseWaybillMode` | `Boolean` | `false` | 宽松运单匹配开关（适配小众/海外仓单号） |
| `videoResolution` | `Enum` | `P1080_30FPS` | `P1080_30FPS`（3Mbps）或 `P720_30FPS`（1.8Mbps） |
| `recordAudio` | `Boolean` | `true` | 是否录制环境音与客服口述 |
| `retentionDays` | `Int` | `30` | 自动清理天数：`7 / 15 / 30 / 60 / 0(永不)` |
| `protectAbnormalFromCleanup` | `Boolean` | `true` | 自动清理时保留带异常标记的视频 |
| `dimScreenTimeoutSec` | `Int` | `30` | 录像无操作 30 秒进入伪息屏省电遮罩（0 表示关闭） |

### 3.2 状态机定义与流转规则（`RecordingStateMachine`）

系统包含 4 个主状态：
- `IDLE_STOPPED`：未进入工作模式（预览暂停或未开启扫码监听）。
- `WAITING_WAYBILL`：已点击“开始工作”，摄像头常开监听面单与指令码。
- `RECORDING`：正在录制某运单，运行 `DelayRingBuffer` 与实时水印。
- `ERROR_HALTED`：剩余空间 `< 1GB` 等致命硬件异常导致强制停录。

状态转移约束表：

| 当前状态 | 输入事件 | 校验条件 | 状态转移 | 执行动作与语音播报 |
| :--- | :--- | :--- | :--- | :--- |
| `IDLE_STOPPED` | 点击“开始工作” | 权限与存储 `>= 1GB` | `-> WAITING_WAYBILL` | 开启相机扫码；播报“开始工作，请在镜头下扫描面单” |
| `WAITING_WAYBILL` | 合法新运单 `W` | 无 | `-> RECORDING(W)` | 启动录制与环形缓冲；播报“开始录像” |
| `WAITING_WAYBILL` | `BOXLOG:CMD:APPEND` | 存在上一单 `lastW` 且距结束 `<= 30min` | `-> RECORDING(lastW)` | 复用 `lastW` 且序号自增（`_02`）；播报“续录上一单，开始录像” |
| `WAITING_WAYBILL` | `BOXLOG:CMD:APPEND` | 无上一单或已超 30min | 保持 `WAITING_WAYBILL` | 播报“无历史单号，请扫描面单” |
| `RECORDING(W)` | 运单 `W`（同单） | `code == W` | 保持 `RECORDING(W)` | **静默忽略**（防翻转包裹误切单） |
| `RECORDING(W)` | 合法新运单 `W2` | `W2 != W` | `-> RECORDING(W2)` | 丢弃缓冲尾帧 `trimTailMs`，异步封包保存 `W`；无缝开启 `W2` 录制；播报“开始录像” |
| `RECORDING(W)` | `BOXLOG:CMD:STOP` | 已录时长 `>= 3000ms` | `-> WAITING_WAYBILL` | 丢弃缓冲尾帧 `trimTailMs`，异步封包保存 `W`，记录 `lastW = W`；播报“保存成功” |
| `RECORDING(W)` | `BOXLOG:CMD:STOP` | 已录时长 `< 3000ms` | 保持 `RECORDING(W)` | **静默忽略**（防手滑误扫停止码） |
| `RECORDING(W)` | 4 个异常类指令码 | 未在 3s 冷却期内 | 默认保持 `RECORDING(W)` | 给当前单追加对应标签（去重），写入秒级书签，画面常驻高亮角标，播报对应短语；**若 `autoStopOnAbnormal == true`，则额外执行截尾保存并转入 `WAITING_WAYBILL`** |
| `RECORDING(W)` | `BOXLOG:CMD:CANCEL` | **不受 3s 保护限制** | `-> WAITING_WAYBILL` | 立即中止并删除当前临时文件，不更新 `lastW`；播报“已作废，请重新扫描” |
| `RECORDING(W)` | 来电 / 退后台 / 空间 `< 1GB` | 任意时刻 | `-> IDLE_STOPPED` 或 `ERROR_HALTED` | 立即安全封存已落盘内容（不丢片）；播报“录像已中断，请检查” |

---

## 4. 扫码过滤与 7 大指令码协议（`BarcodeFilterEngine`）

### 4.1 SDK 码制白名单配置
初始化 ML Kit 时必须显式限定：
```kotlin
val options = BarcodeScannerOptions.Builder()
    .setBarcodeFormats(
        Barcode.FORMAT_CODE_128,
        Barcode.FORMAT_CODE_39,
        Barcode.FORMAT_QR_CODE
    )
    .build()
```

### 4.2 三层过滤漏斗实现逻辑
所有扫描结果先执行 `val normalized = rawValue.trim().uppercase()`，严格按以下优先级判定：

1. **QR_CODE 通道（指令码专用）**：
   - 仅当 `normalized.startsWith("BOXLOG:CMD:")` 时解析指令；其余所有网址、物流隐私二维码直接返回 `ScanEvent.Ignored`。
2. **CODE_128 / CODE_39 通道（运单号专用）**：
   - **黑名单拦截（命中即返回 `Ignored`）**：
     - 协议头：`Regex("^(https?://|www\\.|weixin://)", RegexOption.IGNORE_CASE)`
     - 69 商品码：`Regex("^69\\d{11}$")`
     - 三段码/含分隔符：`Regex("[-_\\s]")`
     - 非法长度：`normalized.length < 10 || normalized.length > 24`
   - **白名单放行（命中返回 `ScanEvent.Waybill(normalized)`）**：
     - 严格模式（默认）：命中以下任意一条即放行：
       - 顺丰：`^SF\d{12,13}$`
       - 圆通：`^YT\d{13}$`
       - 极兔：`^JT\d{13}$`
       - 京东：`^JD[A-Z0-9]{11,13}$`
       - 德邦：`^DP[A-Z]?\d{11,13}$`
       - 邮政/EMS：`^[A-Z]{2}\d{9}CN$`
       - 菜鸟/丹鸟/跨越：`^(?:CN|DN|KY)\d{11,14}$`
       - 纯数字运单兜底：`^(?!69\d{11}$)\d{12,16}$`
     - 宽松模式（`looseWaybillMode == true`）：`^(?!69\d{11}$)[A-Z0-9]{10,20}$`

### 4.3 完整 7 个工位指令码清单

| 枚举名 | 完整 QR 内容 | 有效状态 | 标签后缀 | 语音播报 | 防误触规则 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| `STOP` | `BOXLOG:CMD:STOP` | `RECORDING` | 无 | “保存成功” | 开录 `< 3s` 忽略；3s 冷却 |
| `FLAG_ABNORMAL` | `BOXLOG:CMD:FLAG:ABNORMAL` | `RECORDING` | `异常` | “已标记异常” | 默认不停录；同码 3s 冷却 |
| `FLAG_MISSING` | `BOXLOG:CMD:FLAG:MISSING` | `RECORDING` | `少件` | “已标记少件” | 默认不停录；同码 3s 冷却 |
| `FLAG_DAMAGED` | `BOXLOG:CMD:FLAG:DAMAGED` | `RECORDING` | `破损` | “已标记破损” | 默认不停录；同码 3s 冷却 |
| `FLAG_WRONG` | `BOXLOG:CMD:FLAG:WRONG` | `RECORDING` | `错发` | “已标记错发” | 默认不停录；同码 3s 冷却 |
| `APPEND` | `BOXLOG:CMD:APPEND` | `WAITING_WAYBILL` | 序号 `_02` | “续录上一单，开始录像” | 仅限 30min 内上一单；3s 冷却 |
| `CANCEL` | `BOXLOG:CMD:CANCEL` | `RECORDING` | 不保存 | “已作废，请重新扫描” | 不受 3s 保护限制；3s 冷却 |

---

## 5. 延迟环形缓冲截尾与防坏档录制设计

### 5.1 编码参数标准
- **视频**：MIME `video/avc`（H.264），`1920x1080`（省空间模式 `1280x720`），`30fps`，比特率 `3_000_000 bps`（720P 为 `1_800_000 bps`），**关键帧间隔 `KEY_I_FRAME_INTERVAL = 1`（每秒 1 个 IDR 关键帧）**。
- **音频**：MIME `audio/mp4a-latm`（AAC-LC），`44100 Hz`，单声道，`128_000 bps`（当 `recordAudio == false` 时不初始化音轨）。

### 5.2 `DelayRingBuffer` 核心算法规范
1. **入队（`push(sample: EncodedSample)`）**：
   - 将编码器输出的视频/音频包深拷贝后按时间戳 `ptsUs` 推入内存队列 `ArrayDeque<EncodedSample>`。
   - 检查队尾与队首的时间差：`val bufferedUs = latestVideoPtsUs - queue.first().ptsUs`。
   - 当 `bufferedUs >= trimTailMs * 1000L` 时，循环弹出队首已超过延迟窗口的样本，按时间顺序送入 `Fmp4SegmentWriter` 落盘。
   - **首帧关键帧对齐**：在 `writer` 尚未收到首个视频帧前，丢弃所有非关键帧（`isKeyFrame == false`）的视频包及早于首关键帧 `ptsUs` 的音频包，确保输出文件开屏不花屏。
2. **截尾停止（`stopAndDiscardTail()`）**：
   - 收到停止码或切单信号时，**不再将队列中剩余的样本（即最近 `trimTailMs` 的音视频帧）写入磁盘**，直接 `queue.clear()` 并调用 `writer.finishAsync()`。
   - **短录像边界保护**：若整段录像有效已落盘时长为 0（例如刚过 3 秒保护线，实际 `trimTailMs = 3000ms` 导致还未开始刷盘），允许保留最早的 1 个 GOP 关键帧组，避免生成 0 字节空文件。
3. **防闪退坏档（`Fmp4SegmentWriter`）**：
   - 采用 **Fragmented MP4（fMP4）** 分片格式写入：先写 `ftyp + moov`，之后每逢视频 IDR 关键帧（每 1 秒）封一个独立的 `moof + mdat` 分片并执行 `flush()`。
   - 任何时刻进程被杀或断电，磁盘上已落盘的所有完整分片均可被主流播放器与平台后台正常解析播放。

### 5.3 实时防篡改水印与角标（`WatermarkGlRenderer`）
- **时间校准**：App 启动及切回前台时异步请求 NTP 服务器（如 `ntp.aliyun.com` / `time.apple.com`）计算 `ntpOffsetMs`，水印时间采用 `SystemClock.elapsedRealtime() + baseNtpEpochMs`，避免受手机本地时间修改影响；离线时回退系统时间并在水印末尾加 `*` 标识。
- **画面叠加元素**：
  - **左上角**：单号（如 `SF1012345678901`）+ 工位号（`工位01`）。
  - **左下角**：精确到秒时间戳（`2026-11-26 14:30:22`）。
  - **右上角**：若当前单已触发异常类指令码，常驻高亮半透明标签胶囊（如 `[破损] [少件]`），同时烧录进画面以便快速目视确认。

---

## 6. 存储命名、异常书签与指令码卡片生成

### 6.1 目录与文件命名规范（`FileNamingHelper`）
- 根目录：应用专属外部目录或共享媒体目录 `Movies/BoxLog/YYYYMMDD/`。
- 文件名格式：`<运单号>_<HHmmss>[_<两位数序号>][_<标签1>_<标签2>].mp4`
  - 正常首单：`SF1012345678901_143022.mp4`
  - 续录第二段：`SF1012345678901_143510_02.mp4`
  - 叠加多异常标签：`YT7312345678901_151205_破损_少件.mp4`
- **重命名时机**：录制中先写入临时文件 `.<单号>_<HHmmss>.tmp.mp4`；正常封包结束时根据最终收集到的标签集合原子重命名为正式 `.mp4`；若执行 `CANCEL` 作废则直接删除 `.tmp.mp4`。

### 6.2 异常书签 JSON Schema（`BookmarkJsonStore`）
当视频包含至少 1 个异常标签时，在同目录生成同名 `.json` 文件：
```json
{
  "waybill": "YT7312345678901",
  "stationId": "工位01",
  "videoFile": "YT7312345678901_151205_破损_少件.mp4",
  "startedAtEpochMs": 1795588325000,
  "durationSec": 58,
  "trimTailMs": 2000,
  "tags": ["破损", "少件"],
  "bookmarks": [
    { "code": "BOXLOG:CMD:FLAG:DAMAGED", "label": "破损", "offsetSec": 14 },
    { "code": "BOXLOG:CMD:FLAG:MISSING", "label": "少件", "offsetSec": 37 }
  ]
}
```

### 6.3 可打印工位指令码卡片（`CommandCardGenerator`）
- 在设置页提供“导出工位指令码打印图”按钮，生成一张 300 DPI 的 A4 排版 PNG/PDF，包含 7 个指令码卡片（每个二维码 `>= 4cm × 4cm`，ZXing `ErrorCorrectionLevel.H`，留白 >= 4mm，底部标注大号中文用途与颜色边框：停止=红、异常/少件/破损/错发=黄、续录=蓝、作废=灰）。

---

## 7. 极简 3 页 UI 与低功耗伪息屏规范

1. **主录像工作台（`WorkbenchScreen`）**：
   - 全屏相机预览；顶部状态条展示当前状态指示灯（灰/绿/红）、当前运单号、录制计时器、电量与剩余存储。
   - 右上角异常标签角标区：触发异常码时立刻显示 `[破损]` 等胶囊标签。
   - 底部操作栏：主按钮（开始工作 / 暂停工作）、手动录单按钮（弹窗输入单号或“无单号先录”）、伪息屏按钮、历史与设置入口。
   - **低功耗伪息屏遮罩**：连续工作无操作达 `dimScreenTimeoutSec` 后覆盖纯黑全屏层（亮度降至最低），仅以低亮度显示当前单号、红点计时与“双击退出省电模式”提示，期间扫码、录像、语音播报照常运行。
2. **录像历史与检索页（`HistoryScreen`）**：
   - 顶部搜索栏（支持输入单号/后 4 位模糊查询，右侧带**扫码反查图标**）。
   - 筛选胶囊：`全部` / `仅异常` / `今日`。
   - 视频列表卡片：展示单号、时间、时长、异常标签角标、点击播放（带异常书签进度条打点跳转）及一键系统分享（微信/QQ/文件管理）。
3. **设置与指令码中心（`SettingsScreen`）**：
   - 覆盖 `SessionConfig` 全部配置项，并提供“生成并导出 7 合 1 工位指令码打印图”入口。

---

## 8. 智能体分阶段实施计划（Milestones）

请智能体严格按以下顺序推进，每个 Milestone 完成后必须运行对应测试通过再进入下一步：

1. **Milestone 1（核心纯逻辑层）**：实现 `model/`、`BarcodeFilterEngine`、`RecordingStateMachine`、`FileNamingHelper`、`BookmarkJsonStore`，并写全量 JUnit 单元测试。
2. **Milestone 2（延迟缓冲与防坏档引擎）**：实现 `DelayRingBuffer` 与 `Fmp4SegmentWriter`，编写内存模拟帧流测试，验证截尾精度、首帧关键帧对齐及异常中断后文件头完整性。
3. **Milestone 3（相机、扫码与水印管线）**：接入 CameraX + ML Kit 码制隔离 + `WatermarkGlRenderer` + `VideoRecorderController` + `VoiceAnnouncer`。
4. **Milestone 4（硬件监控与存储管理）**：实现 `SystemInterruptMonitor`（存储/电量/温度/来电）、`VideoRepository`（检索与自动清理）、`CommandCardGenerator`。
5. **Milestone 5（UI 与端到端联调）**：完成 3 个 Compose 页面、伪息屏遮罩、手动录单及异常书签回放跳转。

---

## 9. 自动化测试用例与验收清单（Test & Verification Suite）

智能体必须在 `app/src/test/` 下实现以下自动化单元测试，并通过 `./gradlew testDebugUnitTest` 与 `./gradlew assembleDebug` 全部验证通过。

### 9.1 `BarcodeFilterEngineTest`（扫码过滤必测用例）
- `testWaybillWhitelist_validMajorCouriers`：验证 `SF1012345678901`、`YT7312345678901`、`JT5123456789012`、`JDVA12345678901`、`DPK123456789012`、`EA123456789CN`、`78123456789012`（14 位纯数字）在 `CODE_128` 下均返回 `ScanEvent.Waybill`。
- `testBlacklist_blocksProductBarcodeAndSortCode`：验证 `6923450656181`（69 开头 13 位）、`102-A03-18`（含横杠三段码）、`https://express.com/123`、`A012`（过短）均返回 `ScanEvent.Ignored`。
- `testQrChannel_onlyAcceptsBoxLogCommands`：验证普通二维码内容（如 `https://weixin.qq.com/r/xxx` 或纯数字）在 `QR_CODE` 下返回 `Ignored`；7 个 `BOXLOG:CMD:*` 均准确解析为对应 `CommandType`。
- `testLooseMode_allowsCustomAlphanumeric`：关闭宽松模式时 `LP00123456789012` 被拒绝，开启后放行，但 `6923450656181` 依然被拦截。

### 9.2 `RecordingStateMachineTest`（状态机与防误触必测用例）
- `testSameWaybillDuringRecording_isIgnored`：录制 `SF1012345678901` 期间再次扫到同一单号，不触发保存与切单。
- `testStopWithin3Seconds_isIgnored`：开录 `t = 2500ms` 时扫 `STOP` 被忽略；`t = 3100ms` 时扫 `STOP` 正常截尾保存并切回 `WAITING_WAYBILL`。
- `testCancelWithin3Seconds_isAllowed`：开录 `t = 1000ms` 时扫 `CANCEL` 立即作废删除临时文件并回待机。
- `testAbnormalFlags_defaultKeepRecordingAndStackTags`：`autoStopOnAbnormal = false` 时，依次扫 `FLAG:DAMAGED` 与 `FLAG:MISSING`，保持 `RECORDING` 状态，标签集合为 `["破损", "少件"]`，且记录两条不同秒数书签；同标签 3 秒内重复扫被冷却忽略。
- `testAbnormalFlags_autoStopWhenConfigEnabled`：`autoStopOnAbnormal = true` 时，扫 `FLAG:DAMAGED` 后打标并触发截尾保存、回到 `WAITING_WAYBILL`。
- `testAppendCommand_reusesLastWaybillWithin30Min`：停录后 10 分钟内扫 `APPEND` 成功以同单号 `_02` 开录；模拟时钟推进 31 分钟后扫 `APPEND` 拒绝开录并播报无历史单号。

### 9.3 `DelayRingBufferTest`（截尾核心算法必测用例）
- `testTrimTail2Seconds_discardsLast2000msFrames`：模拟输入 10 秒（300 帧，每秒 1 个关键帧）视频流与对应音频流，配置 `trimTailMs = 2000L`，调用 `stopAndDiscardTail()` 后，验证写入器接收到的最终时长在 `7.8s ~ 8.2s` 之间，末尾 2 秒帧全部丢弃。
- `testFirstOutputFrame_isAlwaysKeyFrame`：首个输入帧为非关键帧时，验证输出给写入器的第 1 个视频帧必为关键帧。
- `testShortRecording_doesNotProduceEmptyFile`：模拟总时长 3.1 秒、配置 `trimTailMs = 3000L`，验证至少输出 1 个有效 GOP 不产生 0 字节文件。

### 9.4 `FileNamingAndBookmarkTest`（归档与书签必测用例）
- 验证正常单、续录单（`_02`）、多异常单（`_破损_少件`）路径与文件名完全符合第 6.1 节规范。
- 验证 `BookmarkJsonStore` 序列化与反序列化字段与第 6.2 节 Schema 完全一致。

### 9.5 构建与真机验收命令
```bash
# 1. 运行全量单元测试（必须 100% 通过）
./gradlew testDebugUnitTest

# 2. 构建 Debug APK（必须零报错）
./gradlew assembleDebug

# 3. 可选：静态代码检查
./gradlew lintDebug
```

真机最终验收标准：
- 常规照明（>= 300 lux）下扫码响应 `<= 300ms`，切单画面衔接间隔 `<= 500ms`。
- 连续扫码 20 个混杂 69 商品条码的包裹，误切单率为 `0%`。
- 录制中途强杀 App 进程，重启后已录制的 fMP4 文件可在系统相册正常播放（坏档率 `0%`）。
- 导出工位指令码打印图并实际用本机镜头扫描全部 7 个二维码，响应准确率 `100%`。
