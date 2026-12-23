# m3u8 录制修复说明（第二版）

最新 APK：`m3u8录制-修复版.apk`（43KB，v2 签名校验通过）

## 第一轮：卡在「准备录制」

根因是状态回调无保护、线程异常静默退出、结束后状态不复位、请求阶段零反馈。已修：状态链路全包 try-catch、启动/线程保底、按钮复位、递进状态与心跳、可选 UA/Cookie/Referer、手动重定向。

## 第二轮：提示「分片超过 32MB」、目录和文件都没有

### 根因

**你填的地址返回的不是 m3u8 文本，而是一整段 FLV / 视频直播流。**

旧版 `fetch()` 同时用于拉 playlist 和拉分片，共用一个 32MB 限额，报错文案统一写「分片超过 32MB 限制」。第一次请求 playlist 时，代码就开始下载那段**无限长的直播流**，读到 32MB 才抛错——所以报的是「分片」，其实一个分片都没处理。

这也解释了「目录没有、文件也没有」：
- 首次请求就失败，一个分片都没写 → `video/mp2t` 从没插入过 MediaStore，目录自然不会生成
- catch 里尝试写 `index.m3u8`，但旧代码把 `application/vnd.apple.mpegurl` 插进 `MediaStore.Video.Media`（只接受 `video/*`），被 MediaStore 拒绝 → 连空 m3u8 都留不下

顺带印证前面检索的结论：抖音直播解析站普遍同时给 **FLV 和 HLS**，且不少教程推荐「优先用 FLV」。所以拿到 FLV 地址是很正常的，之前 App 却只认 m3u8。

### 修复

**自动识别流类型，两种都录**
- 新增 `probe()`：只建立一次连接、读少量头部（≤512 字节）就判定类型，不再把整段流当 playlist 下载
- 判定依据：`#EXTM3U` 开头 → HLS；`FLV` 文件头 / `video/x-flv` / URL 含 `.flv` → FLV；都不像则给出明确诊断（Content-Type + 响应开头预览），提示改填 `.m3u8` 或直接用 `.flv`
- FLV 模式：探测用的连接**直接复用**，把已读头部补写进去后持续转存字节为 `录制.flv`，断流自动重连（最多 6 次），每 4 秒报一次已录 MB
- HLS 模式：保持原有的分片轮询 + AES-128 解密 + VOD 封口

**限额分离，报错不再误导**
- playlist 1MB、分片 64MB、密钥 64KB，各自独立且文案明确（如「playlist 超过 1MB，该地址可能不是 m3u8 播放列表」）

**修落盘**
- 非 `video/*` 的 mime（m3u8）改插 `MediaStore.Files`（API 29+），分片仍走 `Video.Media`
- `openOutputStream` 统一用 `"w"`（部分 provider 不支持 `"wt"`）
- HLS 启动即写一份空 `index.m3u8`，**目录立刻可见**，后续失败也留产物便于排查

## 验证

- 修复版编译、打包、v2 签名通过；核心类与全部关键状态文案已确认打进 dex
- **FLV 链路**：本地模拟 `video/x-flv` 慢速直播流，等价复刻「探测 → 复用连接 → 转存 → 停止」流程，落盘文件头 `FLV` 完整、字节与源一致（112668 B），`ffprobe` 读出 `flv1 320×240 duration=4.000s`
- **HLS 链路**：本地 AES-128 加密直播模拟源，带自定义 UA + Referer，6/6 分片零错误，解密 TS 与原始流逐字节一致，remux MP4 时长 12.000s
- **未做真机验证**（沙盒无 Android 模拟器），不同厂商 MediaStore/SAF 行为仍可能有差异

## 装上后怎么看

| 状态栏提示 | 含义 / 处理 |
|---|---|
| `FLV 录制中 · 保存到 …` | 已识别为 FLV，正在转存；每 4 秒报「已录制 X MB」 |
| `HLS 录制中 · 保存到 …` | 已识别为 m3u8，按分片录制 |
| `已创建保存目录：…` | 目录已落盘，可去文件管理器确认 |
| `返回内容不是 m3u8 播放列表（Content-Type=…）` | 地址既不是 m3u8 也不是 FLV，附了响应开头供排查，多半是地址过期或需要 Referer/Cookie |
| `HTTP 403 / 4xx` | 填解析站要求的 Referer、User-Agent、Cookie |
| `playlist 超过 1MB` | 地址疑似视频直链而非 playlist，改用 `.m3u8` 档位或 `.flv` 地址 |

产物目录仍为 `Movies/抖音直播/<本次录制>/`（或你用「选择保存目录」指定的目录）：
- HLS → `index.m3u8` + 已解密的 `seg*.ts`
- FLV → `录制.flv`

## 仍需如实说明

- FLV 模式是**字节转存**，不做 demux/remux，得到的 `.flv` 用 VLC/PotPlayer/ffmpeg 可直接播或转 MP4
- HLS 只支持 TS 分片 + AES-128，未处理 fMP4/EXT-X-MAP、DISCONTINUITY、SAMPLE-AES
- 短时效地址过期需重新填入；带鉴权的流要自己配请求头
- 若真实流有防盗链/风控，App 端直连可能仍被拦——请使用你有权访问的地址（自有推流、CDN 下发、官方接口）

---

# 第三轮：FLV 文件大小对，但无法播放 / 时长对不上（MX 播放器）

最新 APK：`m3u8录制-修复版.apk`（48KB，v2 签名校验通过），新增 `FlvRewriter.java`。

## 根因（已本地复现）

直播 FLV 是**没有终点**的连续 tag 流，和「FLV 文件」是两回事：

| 特征 | 直播流 | 离线文件需要的 |
|---|---|---|
| `onMetaData.duration` | 0 | 真实时长 |
| `onMetaData.filesize` | 0 | 真实字节数 |
| tag 的 timestamp | 从**开播累计时刻**起算（如已播 1 小时的 3600000ms） | 从 0 开始 |
| 关键帧索引 / seek 表 | 通常没有 | 需要 |

之前是**裸字节转存**：把「直播中间的一段」原样截下来存成 `.flv`，字节数当然对，但播放器读到巨大的起始时间、时长为 0，自然无法起播或时长离谱。

本地复现：把 H.264/AAC 的 FLV 改成直播特征（timestamp 基值 3600000ms、`duration`/`filesize` 置 0），`ffprobe` 直接报出 `start_time=8449.59s / duration=8453.55s`，而实际内容只有 4 秒。

## 修复内容

`FlvRewriter.java` 在写入时把直播流规范化成离线文件：

1. **按 tag 边界写入**：严格按 `TagHeader(11) + Data + PrevTagSize(4)` 解析后再输出，停止录制时不会留下半个 tag（旧版裸字节透传可能在任意字节处截断）
2. **timestamp 归一化**：所有音视频 tag 的 timestamp 减去首帧基值，从 0 开始；重连后仍沿用同一基值，时间轴连续
3. **注入自己的 onMetaData**：开头写一份固定 AMF0 结构的 script tag（duration/filesize 等 8 个属性），跳过源流自带的 script tag，槽位可精确定位
4. **结束原地回填**：把真实 `duration` 与 `filesize` 以 8 字节大端 double 写回槽位，`File` 用 `RandomAccessFile`、`content://` 用 `Os.lseek` + `ParcelFileDescriptor("rw")`，**不改变文件长度和任何偏移**
5. **状态可见**：录制中每 4 秒报「已录 N tag / X MB / 时长 Ys」，结束报 tag 数、关键帧数、时长与「元数据已回填」；若厂商 provider 不支持 rw，会明确提示降级且 timestamp 已归一化

## 验证

- APK 编译、打包、v2 签名通过；`FlvRewriter`、`HlsRecorder$Output` 与全部关键状态文案已确认打进 dex
- 用 Python 等价复刻 `FlvRewriter` 逻辑，对 **flv1** 与 **H.264/AAC** 两个直播特征样本跑归一化：
  - 修复前 `start_time=8449.59`，修复后 **`start_time=0.000000`**
  - `duration` 等于 timestamp 的真实跨度，`onMetaData` 读回值与回填值一致
  - `ffmpeg -f null -` 解码整段**零错误**
- 诚实说明：本地 mock 源在该沙盒 ffmpeg 下生成的 FLV timestamp 跨度本身偏大（约 16581s / 16712s），所以绝对值看着大，但归一化后完全对应真实跨度；真实抖音流的跨度就是实际录制时长
- **未做真机验证**（沙盒无 Android 模拟器），厂商 MediaStore/SAF 的 `rw` 支持可能不同，代码已做降级提示

## 关于 MX 播放器

MX Player 对 **FLV 容器**支持有限，常需安装对应解码包或切到 SW 解码。若新版 APK 录出的 `.flv` 在 MX 里仍不顺：

- 先用 **VLC** 试播（FLV 支持最稳），确认文件本身没问题
- 或把文件拷到电脑转 MP4，MX 播放器对 MP4 兼容性最好：

```bash
ffmpeg -i 录制.flv -c copy -movflags +faststart 录制.mp4
```

（`-c copy` 不重编码，秒级完成，画质无损）

## 装上后怎么看

| 状态栏提示 | 含义 |
|---|---|
| `FLV 录制中 · 按 tag 规范化写入 …` | 新版生效 |
| `FLV 头与元数据已建立，开始接收 tag` | 已注入可回填的 onMetaData |
| `已录 N tag / X MB / 时长 Ys` | 时间轴已归一化 |
| `… / 元数据已回填）` | 时长与文件大小已写入元数据，可离线播放 |
| `元数据回填失败：…` | 厂商 provider 不支持 rw；timestamp 已归一化，多数播放器仍可播，必要时转 MP4 |

---

# 第四轮：保存目录不再新建子目录，文件平铺 + 自身命名

最新 APK：`m3u8录制-修复版.apk`（48KB，v2 签名校验通过）

## 改动

原来每次录制会在 `Movies/抖音直播/` 下再建 `抖音直播_<时间戳>/` 子目录。现改为**所有文件直接平铺在「抖音直播」目录内**，靠文件名自身区分不同录制：

```
Movies/抖音直播/
├── 抖音直播_20261214_231100_001.m3u8
├── 抖音直播_20261214_231100_001_seg00000.ts
├── 抖音直播_20261214_231100_001_seg00001.ts
├── ...
├── 抖音直播_20261214_231100_002.flv
└── 抖音直播_20261214_231200_003.m3u8 ...
```

- 文件名前缀精确到**毫秒**（`yyyyMMdd_HHmmss_SSS`），避免同秒开录互相覆盖
- HLS 的 m3u8 与其分片共用同一前缀，索引里引用的名字与落盘名一致
- FLV 用同样的前缀，只换扩展名
- `MediaStore` 的 `RELATIVE_PATH` 直接是 `Movies/抖音直播`；`dir()` 也只返回该目录，不再 `mkdirs` 子目录
- **SAF 模式**（用「选择保存目录」指向 `/抖音直播`）同样直接写在授权根目录，不再 `createDirectory(session)`
- 界面文案、状态栏提示同步改为「已创建文件：Movies/抖音直播/抖音直播_xxx.m3u8」这类具体路径

## 验证

- APK 编译、打包、v2 签名通过；dex 内确认新命名规则存在、旧的 `index.m3u8` / `录制.flv` / 「已创建保存目录」等已消失
- 模拟两次连续录制的平铺产物：10 个文件全在同一层、无子目录、无重名覆盖，两份 m3u8 的分片引用全部命中落盘文件
- 第三轮的 FLV 规范化、timestamp 归一化、元数据回填逻辑保持不变

**未做真机验证**；MediaStore/SAF 对同名文件偶尔会自动追加序号，毫秒前缀已把这种概率压到极低。

---

# 第五轮：录几十秒却显示 3 小时、无法播放（根因定位到序列头）

最新 APK：`m3u8录制-修复版.apk`（48KB，v2 签名校验通过）

## 为什么第三轮没修好

第三轮用 `ts - 首帧基值` 归一化，前提是「所有 tag 同一个时间基、基值就是第一帧」。但抖音直播 FLV 的实际形态是：

- **AVC/AAC 序列头（SPS/PPS）的 timestamp 恒为 0**
- **媒体帧的 timestamp 是「自开播起的绝对累计时刻」**（已播 3 小时就是 10800000ms）

于是首个 tag 恰好是序列头(0)，`baseTs=0`，后面 10800000 附近的媒体帧减完仍是 10800000 → **录几十秒显示 3 小时**。第三轮只处理了「整段流统一偏移」，没处理「序列头与媒体帧时间基不一致」。

本地复现（序列头 ts=0 + 媒体帧从 10800000ms 起、内容 30 秒）：
- 第三轮算法：输出时间轴最大 **27538048ms（7.6 小时）**，duration **27538s**
- 第五轮算法：输出时间轴最大 **29739ms**，duration **29.739s** ✅

## 修复内容

`FlvRewriter` 改为**按音视频分路的增量重建**：

1. 丢弃 timestamp 的绝对时刻，**只保留相邻 tag 的间隔**
2. 序列头强制作为该路起点（timestamp=0）
3. 相邻增量 > 1000ms 或为负（绝对累计时刻跳变、32 位回绕、卡顿、重连）一律钳到合理帧间隔（视频 40ms / 音频 23ms）
4. 视频、音频各自独立维护 `lastSrc` → `outTs`，跨重连沿用同一输出时间轴，保持连续单调
5. duration 从**重建后的时间轴最大值**取，不再用源 `max-min`

额外加固：
- **墙钟校准**：若重建时长与录制墙钟时长偏差超 2 倍（说明源流时基不是毫秒，如 90kHz），用墙钟时长回填 onMetaData，状态栏会注明「时长已按录制墙钟校准」
- **序列头诊断**：统计是否收到 AVC/AAC 序列头；若一个都没有，结束状态明确警告「未收到 AVC 序列头(SPS/PPS)，播放器可能无法解码，建议用 VLC 试播或从开播前接入」——**直播中途接入却拿不到 SPS/PPS 是「无法播放」的另一个常见成因**

## 验证

- APK 编译、打包、v2 签名通过
- 等价复刻脚本 `flv_delta_verify.py` 对比两代算法：30 秒内容、1744 个媒体帧，第三轮得 27538s，第五轮得 29.739s；输出文件的 tag timestamp 实测 `video 0~18000ms / audio 0~29739ms`，连续单调
- 诚实说明：沙盒内 ffmpeg 生成的 mock FLV 自身 timestamp/CTS 不干净（连原始样本 `ffprobe` 都报 `start_time=8440s`），因此 `ffprobe` 在该 mock 上的绝对值不能当作真机结论；本轮依据是**文件内 tag timestamp 的直接字节核验**与两代算法的对照
- **未做真机验证**

## 装上后重点看结束状态

| 提示 | 处理 |
|---|---|
| `时长 29.7s / 元数据已回填` | 已修好，时长应等于实际录制时长 |
| `时长已按录制墙钟校准` | 源流时基非毫秒，已用墙钟兜底 |
| `未收到 AVC 序列头(SPS/PPS)` | 文件可能确实无法解码：先用 **VLC** 试播；若 VLC 也不行，说明是从直播中途接入且 CDN 没下发 SPS/PPS，需在开播前接入或换源 |
| `元数据回填失败` | 厂商 provider 不支持 rw，timestamp 已重建，多数播放器仍可播 |

MX 播放器对 FLV 容器支持有限，若仍不顺，拷到电脑执行（不重编码、秒级完成）：

```bash
ffmpeg -i 抖音直播_xxx.flv -c copy -movflags +faststart 抖音直播_xxx.mp4
```

---

# 第六轮：黑屏但进度条在读条

最新 APK：`m3u8录制-修复版.apk`（51KB，v2 签名校验通过）

## 症状定性

进度条在读 = **时间轴与 duration 已经正常**（第五轮生效了）；黑屏 = **解码器没有可输出的画面**。这不是时基问题，是「第一帧不可独立解码 / 没有编码参数」：

1. 从直播中途接入，CDN 从任意 P 帧开始发 → 解码器没有参考帧，前面全黑
2. CDN 未回放 AVC 序列头（SPS/PPS）→ 解码器连编码参数都没有，整段黑
3. 重连时 CDN 再次下发序列头，第五轮代码把它当该路起点 **把输出时间轴打回 0** → 后续帧 timestamp 回退，解码混乱

## 修复内容

**准入：等「AVC 序列头 + 首个 IDR」才开始写文件**
- 缓冲开头收到的 AVC/AAC 序列头
- 丢弃 IDR 之前的 P/B 帧（它们本就无法解码）
- 拿到首个 IDR 后，先写出缓存的序列头，再写该 IDR，保证**文件第一个媒体帧可独立解码**
- 状态栏明确报「已收到 AVC 序列头 + 首个 IDR，开始写入可独立解码的帧」

**修了一个关键误判**：AVC 序列头自身的 `FrameType=1`，会被当成 IDR 关键帧。若不排除 `AVCPacketType==0`，准入在第一帧就通过，后面的 P 帧照写 → 与黑屏完全一样。`keyCount` 统计也同步排除序列头，不再虚报关键帧数。

**修时间轴回退**：`FlvRewriter` 加 `videoSeqSeen/audioSeqSeen`，重复序列头沿用当前输出时间轴而不重置为 0；序列头也不再污染 `lastSrc`（它的时基可能与媒体帧不同）。

**等不到就明确告警**（12 秒超时进入尽力模式，避免产出空文件）：
- `源未下发 AVC 序列头(SPS/PPS)，很可能黑屏，建议改用同一直播间的 m3u8 地址`
- `未等到 IDR 关键帧，开头可能无法解码`
- `未写入任何音视频帧，文件不可播放`

## 验证

等价脚本 `flv_gate_verify.py`，构造「中途接入」样本（CDN 回放序列头，但开头 115 个 P 帧后才到 IDR）：

| | 首个视频媒体帧 | 输出 tag | duration | timestamp |
|---|---|---|---|---|
| 无准入（旧） | **非关键帧** | 1743 | 29.67s | 单调 0~17920ms |
| 有准入（第六轮） | **IDR** ✅ | 1628 | 27.692s | 单调 0~16760ms |

丢弃了开头约 2 秒不可解码的 P 帧，换来文件从第一帧就能出画面。`ffprobe` 读出 `start_time=0.000000`。另构造「完全无 SPS/PPS」样本，准入路径正确识别为 0 帧并给出告警。

## 必须说清的边界

**如果源压根不下发 SPS/PPS，App 端无法凭空构造编码参数**——那是编码器配置，跟分辨率、profile、level 绑定，不是补几个字节能解决的。此时新版会明确告诉你「很可能黑屏」，但文件仍会尽力写出。

真遇到这种源，**换用同一直播间的 m3u8 地址**才是稳解：HLS 的 TS 分片在每个 IDR 前自带 SPS/PPS，天生没有中途接入问题。这也回到你最初要 m3u8 的方向。解析站通常同时给 FLV 和 HLS 两档，选 HLS 那档填进 App 即可。

MX 播放器对 FLV 容器支持有限；若换了 m3u8 仍想验证某个 FLV 文件，拷到电脑：

```bash
ffmpeg -i 抖音直播_xxx.flv -c copy -movflags +faststart 抖音直播_xxx.mp4
```

若 ffmpeg 报 `non-existing PPS 0 referenced` 一类错误，就是确证源缺 SPS/PPS。

**未做真机验证**；本轮结论基于文件内 tag 的字节级核验与等价算法对照。

---

# 第七轮：拿到真实录制文件后的定点分析（黑屏真因）

最新 APK：`m3u8录制-修复版.apk`（61KB，v2 签名校验通过），新增 `Mp4Muxer.java`。

## 实测文件

`抖音直播_20261214_232417_541.flv`，12,502,415 字节，2665 个 tag，结构完整无截断。逐字节核验结果：

| 项目 | 实测值 |
|---|---|
| FLV 头 | `46 4c 56 01 05`，audio+video，DataOffset=9 |
| onMetaData | duration=42.803s，filesize=12502415，**videocodecid=7（AVC）** |
| **视频 tag CodecID** | **12**（全部 801 个 video tag 低 4 位都是 12） |
| hvcC | 100 字节，含 VPS(24B)/SPS(31B)/PPS(7B)，`profile_idc=1` Main、Level 120 |
| 序列头 / 关键帧 | AVC 序列头 1 个、AAC 序列头 1 个、**IDR 20 个** |
| 首个视频帧 | 第 1 个 media tag 就是 IDR，含 `IDR_N_LP` slice |
| timestamp | video 0~31960ms、audio 0~42803ms，**严格单调，0 次回退** |

`ffprobe` 直接报 **`Video codec (c) is not implemented`**（0x0c = 12），视频流 `codec_name=unknown`、宽高 0；音频 AAC-LC 正常。

## 结论：前六轮全在修时间轴，方向错了

时间轴、序列头、IDR、元数据回填**全都是对的**（这也是为什么进度条正常读条）。黑屏的真因是**容器与编码不匹配**：

抖音「原画」档是 **enhanced-RTMP / FLV HEVC 私有扩展**（CodecID=12，H.265），把 HEVC NALU 直接塞进标准 FLV 容器。标准 FLV 的 CodecID 只定义到 7(AVC)，MX Player、VLC 旧版、稳定版 ffmpeg 遇到 12 就整条视频流丢弃，只剩 AAC 音频在走 → **黑屏但进度条在读**。

更糟的是我们 `injectMetadata()` 硬编码 `videocodecid=7 (AVC)`，**元数据与实际数据互相矛盾**，进一步把播放器导向 H.264 解码器。

验证数据本身完好：把 hvcC 参数集 + 4 字节长度前缀 NALU 转成 Annex B 裸流，`ffprobe` 读出 **`hevc Main 1080x1920 yuv420p 25fps`**，`ffmpeg` 整段解码零错误，抽帧像素标准差 50.83（真实画面，非黑屏）。

## 修复：识别 CodecID=12 → 转封装为标准 MP4

新增 `Mp4Muxer.java`（纯 Java，不重编码）：
- 从探测头找第一个 video tag 读 CodecID；**12 → 走 `recordHevcMp4()`，产出 `.mp4`**；7 仍走原 FLV 路径
- 录制期把 HEVC AVCC 帧 / 裸 AAC 帧分别写 cache 临时文件，内存只留样本表（支持长录制）
- 结束组装 `ftyp + mdat(视频区连续 + 音频区连续) + moov`：`hvc1`+`hvcC`、`mp4a`+`esds`、`stts/stsc/stsz/stco/stss`，每轨一个 chunk，moov 在末尾用绝对偏移
- 沿用第六轮的「等 hvcC + 首个 IDR 才写入」准入，IDR 前的帧丢弃
- 文件名仍是时间戳前缀，只换扩展名为 `.mp4`

## 验证（这次是真实 JDK 运行 Java 类，不是等价脚本）

用沙盒 JDK 11 直接编译 `Mp4Muxer.java` + harness，喂入用户上传文件的 2665 个 tag（800 视频帧 / 1862 音频帧），产出 MP4：

```
codec_name=hevc  profile=Main  width=1080 height=1920 r_frame_rate=25/1 duration=32.0s
codec_name=aac   profile=LC    sample_rate=48000 channels=2          duration=39.72s
format=mov,mp4,...  start_time=0.000000  duration=39.722000  size=12466284
```

整段 `ffmpeg -f null -` 解码退出码 0；抽第 2 秒帧得到 1080×1920、标准差 50.83 的真实画面。`detectVideoCodec(前512字节)=12` 已确认会触发 MP4 分支；`Mp4Muxer` 及其内部类均已确认打进 dex。

调试中修掉两个真实 muxer bug：变换矩阵写成 64 字节（应 36）、`dref` 的 entry_count 多出 4 字节导致 ffmpeg `error reading header`。

## 交付

- **`抖音直播/抖音直播_20261214_232417_541_修复.mp4`**：你上传的那份文件，用与 App 内相同的 `Mp4Muxer` 转封装好的成品，可直接用 MX Player 播放
- **`m3u8录制-修复版.apk`**：装上后遇到 HEVC 原画档自动出 `.mp4`，不再产黑屏 FLV

## 边界

- MP4 用 `hvc1`，需要设备/播放器支持 HEVC 硬解；绝大多数近六年的 Android 机与 MX Player（含 HEVC 解码包）都支持
- muxer 单次 `mdat` 上限 4GB（约 40 分钟原画），超过会明确报错，不是静默失败
- 视频只覆盖前 31.96s、音频 42.8s（源流尾部约 10.8 秒无视频帧），成品最后一段会保持最后一帧伴音频，属源数据如此
- **未做真机验证**；但本轮 muxer 是用真实 JDK 跑出真实文件并经 ffprobe/ffmpeg 验收的

---

# 第八轮：为什么装了第七版仍产出黑屏 .flv（探测短读）

最新 APK：`m3u8录制-修复版.apk`，新增 `ensureCodec()` 与运行时复核。

## 用户新文件实测

`抖音直播_20261214_233943_542.flv`，12,591,756 字节，2123 个 tag：

| 项目 | 实测 |
|---|---|
| CodecID | **12（HEVC）**，681 个 video tag 全部如此 |
| hvcC | 100 字节，VPS/SPS/PPS 齐全，Level 120 |
| 序列头 / IDR | 1 / 17，首个视频媒体帧就是 IDR |
| timestamp | video 0~27160ms、audio 0~33097ms，严格单调 |
| onMetaData | duration=33.097、filesize 正确，但 **videocodecid=7** 仍与实际矛盾 |

结构与第七轮那份完全同类：**数据完好，只是 HEVC 被塞进了 FLV 容器**。所以问题不在写入逻辑，而在**新版 APK 的 MP4 分支压根没被触发**——产物扩展名仍是 `.flv`。

## 根因：probe() 单次 read 短读

`probe()` 原本只做一次 `in.read(new byte[512])`。网络流的 `read(byte[])` 是**单次底层读，不保证填满**，直播 CDN 分段到达时首次可能只返回几十字节。

写了个真实 socket 实证（模拟 CDN 按 60/120/90/100/200/400 字节分段、间隔 80ms 推送）：

```
单次 read(byte[512]) 实际返回 = 60 字节
detectVideoCodec 需要至少覆盖到 @239（第一个 video tag 的 data 起点）
结论: 不够 → 返回默认 7 → 错走 FLV 分支
```

而 `detectVideoCodec` 找不到 video tag 时**默认返回 7（AVC）**，于是 HEVC 流被当成普通 AVC 写进 FLV → 又是黑屏。第七轮只在"读满 512"的静态样本上验证过，没覆盖网络短读，这是漏掉的环节。

文件开头 tag 序列恰好是 `script(181B) @13 → audio seq @209 → video seq @228`，第一个 video tag 的 CodecID 位于 @239，短读到 60 字节时完全看不到。

## 修复（双保险）

1. **`probe()` 循环读满 512 字节**（最多 64 次 read），不再依赖单次 read；直播流连续推送，不会阻塞
2. **`detectVideoCodec` 未找到时返回 -1**，不再默认 7
3. **新增 `ensureCodec()`**：若 512 字节内仍定位不到 video tag，从 `pendingIn` 继续追加读取（最多 16×4KB），读到的字节全部并入 `pendingHead`，由 `SequenceInputStream` 完整回放，**不丢数据**
4. **状态栏透明化**：启动即报「视频编码探测：CodecID=12」，一眼能看出走的哪条分支
5. **运行时复核兜底**：`recordFlv` 里一旦发现 CodecID=12，立即抛错停止，明确提示「运行时检测到 HEVC 却走的是 FLV 分支，已停止写入以防黑屏文件」——**宁可不出文件，也不再静默产黑屏 FLV**

## 验证

同一 socket 实证改用修复后的循环读：

```
循环读满后 pendingHead = 512 字节 / 次数 5
detectVideoCodec = 12  (12=HEVC → 走 MP4 分支)
✅ 正确路由到 HEVC→MP4
```

用户新文件用 App 内同一 `Mp4Muxer` 转封装（真实 JDK 运行）：680 视频帧 / 1440 音频帧 → `hevc Main 1080×1920 25fps` + `aac LC 48000 立体声`，30.72s、start_time=0，整段解码退出码 0，第 3 秒抽帧标准差 48.17（真实画面）。

## 交付

- **`抖音直播/抖音直播_20261214_233943_542_修复.mp4`**：本次上传文件转好的成品，可直接播
- **`m3u8录制-修复版.apk`**：装上后状态栏应显示「视频编码探测：CodecID=12」并产出 `.mp4`；若仍显示 .flv 且报「运行时检测到 HEVC」，说明装的不是这一版

## 边界

- 与第七轮相同：需设备支持 HEVC 硬解；单次 mdat 上限 4GB（约 40 分钟原画）
- 源流尾部约 6 秒无视频帧，成品保持最后一帧伴音频
- **未做真机验证**；但探测短读的实证是用真实 socket + 真实 JDK 跑的，muxer 产物经 ffprobe/ffmpeg 验收

---

# v1.1：站内网页 + 历史更新说明

`m3u8录制-v1.1.apk`（versionCode=2，versionName=1.1，v2/v3 签名通过）。

- 主界面新增「解析站网页（站内打开）」：系统 WebView（Chromium 内核）打开 https://ynvan.com/douyin-live-stream，顶部「关闭」退出、「浏览器」切到系统浏览器，返回键先网页回退。非 http(s) 协议交由系统处理。
- 主界面新增「历史更新说明」：App 内页面列出九轮修复记录，顶部「关闭」。
- 新增 `WebActivity.java`、`ChangelogActivity.java` 并注册进 Manifest。
- 其余录制逻辑（HEVC→MP4、探测短读修复、IDR 准入、平铺命名）保持不变。
- 未做真机验证；已验证编译、v2/v3 签名与 `aapt dump badging` 版本号。

---

# v1.2：自适应系统深浅色 + 固定保存目录

`m3u8录制-v1.2.apk`（versionCode=3，versionName=1.2，v2/v3 签名通过）。

## 深浅色自适应

- 新增 `res/values/colors.xml` 与 `res/values-night/colors.xml` 两套配色；`values/styles.xml` 用原生 `Theme.Material.Light.NoActionBar`，`values-night/styles.xml` 覆盖为 `Theme.Material.NoActionBar`，由系统 `uiMode` 自动切换
- 主界面、网页页、更新说明页的标题/正文/提示文字、背景、顶栏、分隔线、强调色全部改用 `@color/*`，不再硬编码
- 输入框 hint 色、Spinner / Button 文字色由原生 Material 主题自动反色
- 站内网页内容也跟随系统夜间模式：Android 13+ `setAlgorithmicDarkeningAllowed(true)`，Android 10~12 `FORCE_DARK_AUTO`，均按系统设置自动判断，不改网页自身样式

## 固定保存目录

- 保存目录固定为 `Movies/抖音直播`（文件平铺、按时间戳命名），与之前敲定的一致
- 移除「选择保存目录」按钮、`ACTION_OPEN_DOCUMENT_TREE` 授权流程、SharedPreferences 里的 `tree` 记录、Service 的 `EXTRA_TREE`、`HlsRecorder` 的构造函数 `tree` 参数
- 删除整套 SAF 逻辑（`safDir()` / `safStream()` / `DocumentFile` 分支）与 `androidx.documentfile` 依赖，`openOutput` / `publish` / `writeSegment` / `writePlaylist` 收敛为 MediaStore（Android 10+）或直接写文件（Android 8/9）
- 界面「保存位置」文案固定显示，不再被状态消息覆盖

## 验证

- `aapt dump badging` 确认 `versionCode='3' versionName='1.2'`
- `aapt dump resources` 确认两套颜色资源均打入包：浅色 `bg=#fff2f2f7 / surface=#ffffffff / text_primary=#ff161823`，夜间 `bg=#ff121216 / surface=#ff1e1e24 / text_primary=#fff2f2f7`
- 源码内已无 `pickdir` / `pick_dir` / `EXTRA_TREE` / `DocumentFile` 等残留
- 录制逻辑一行未改；**未做真机验证**，深浅色实际观感与厂商主题差异需上机确认

---

# v1.3：使用说明 + 按钮排序 + 后台保活

`m3u8录制-v1.3.apk`（versionCode=4，versionName=1.3，v2/v3 签名通过）。

## 使用说明与按钮排序

底部新增「使用说明」区：

```
1  解析真实地址
2  填入真实地址
3  开始录制
4  停止并封口
```

按钮按 1→4 主流程重排并带顺序号：

| 顺序 | 按钮 |
|---|---|
| 1 | 解析真实地址（站内打开） |
| 2 | 从剪贴板填入（与「存入地址簿」并排，配地址簿下拉） |
| 3 | 开始录制 |
| 4 | 停止并封口 |

辅助按钮「后台保活设置」「历史更新说明」统一放到状态区之后、使用说明之前，不占编号。地址输入框与 Referer / UA / Cookie 高级项穿插在 2、3 之间。

## 后台保活加强

- `onStartCommand` 成功路径返回 `START_STICKY`；`intent == null`（STICKY 重建且录制状态已丢失）时直接 `stopSelf()` 并返回 `START_NOT_STICKY`，避免留下未调用 `startForeground` 的空壳服务
- Service 加 `android:stopWithTask="false"`，并实现 `onTaskRemoved()`：从最近任务划掉时保留前台服务、通知栏提示录制继续
- 通知增强：`CATEGORY_SERVICE` + `VISIBILITY_PUBLIC`（锁屏可见）+ `PRIORITY_LOW` + 点击 `PendingIntent` 回到主界面；原有 `setOngoing(true)` / `setOnlyAlertOnce(true)` 保留，录制中每 4 秒状态心跳持续刷新通知
- 录制期间持有 `PARTIAL_WAKE_LOCK` 与 `WIFI_MODE_FULL_HIGH_PERF` WiFi 锁，防止息屏后 CPU 休眠、WiFi 省电掐断长连接；在录制线程 finally、初始化失败、onDestroy 三处释放，均带 try-catch
- 新增权限 `WAKE_LOCK`、`ACCESS_WIFI_STATE`、`CHANGE_WIFI_STATE`、`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`
- 新增「后台保活设置」按钮：已加入电池优化白名单则提示状态，否则发起 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 系统弹窗，失败降级到电池优化设置页；未在白名单时点「3 开始录制」会在状态栏追加提示，但不阻塞启动

## 验证与边界

- `aapt dump badging` 确认 4 / 1.3 与全部新增权限；`resources.arsc` 确认使用说明四行文案与 1~4 按钮文案均已打入
- 编译零错误（仅 deprecated / unused 警告），v2/v3 签名通过，可直接覆盖安装
- 录制逻辑一行未改；**未做真机验证**
- 保活是"降低被杀概率"，不是绕过系统：厂商定制 ROM 的后台清理、省电模式仍可能强杀；Android 15 对 `dataSync` 类型前台服务有单次运行时长上限，超长录制可能被系统终止

---

# v1.4：Android 16 专属优化 + 多尺寸适配 + 整体美化

`m3u8录制-v1.4.apk`（versionCode=5，versionName=1.4，compileSdk=36 / targetSdk=36，v2/v3 签名通过）。

> **重要：本版签名证书已更换，不能直接覆盖安装。**
> 构建环境重置导致旧签名密钥丢失，新证书 SHA-256 为 `8ee59f85…`（旧版 `9b26da8d…`）。
> 请先卸载旧版再安装；**卸载会清空地址簿**，安装前先把已存地址记下来。
> 新密钥已持久化到 `liverec.keystore`，后续版本继续沿用，不会再出现签名变更。

## 仅针对 Android 16 优化

Android 16（API 36）对 targetSdk 36 的应用**强制 edge-to-edge**，`windowOptOutEdgeToEdgeEnforcement` 不再生效，应用必须自己处理系统栏与挖孔区域。因此：

- `compileSdk` / `targetSdk` 升到 36（安装了 android-36 SDK platform；`gradle.properties` 加 `android.suppressUnsupportedCompileSdk=36` 以兼容 AGP 8.7.3）
- 新增 `InsetsHelper.java`，**仅在 `Build.VERSION.SDK_INT >= 36` 生效**：用 `WindowInsets.Type.systemBars() | displayCutout()` 给根布局补 top/bottom padding；按夜间模式通过 `WindowInsetsController.setSystemBarsAppearance` 调整状态栏图标明暗；不调用已废弃且无效果的 `setDecorFitsSystemWindows`
- 新增 `values-v36/`、`values-night-v36/`：v36 专属主题（`windowLayoutInDisplayCutoutMode=shortEdges`、light status/navigation bar）与 Material 3 Expressive 风格的大圆角（卡片 30dp、按钮 22dp、输入框 18dp）、更大的顶部呼吸空间
- 三个界面（主界面、站内网页、更新说明）全部接入 insets 适配，避免 Android 16 上顶栏被状态栏/挖孔遮挡
- 低于 Android 16 的设备行为完全不变

## 内容整体下移 & 适配更多尺寸

- ScrollView 设 `clipToPadding=false`，顶部 `top_extra` 留白 + 标题/副标题重排，Android 16 上再叠加状态栏 insets，滚动时内容可延伸到系统栏后方
- 内容区外包 FrameLayout 并 `center_horizontal` 居中限宽；`content_width` 在手机上为 `MATCH_PARENT`（`-1px`），大屏限宽居中
- 新增 `values-sw600dp/`（600dp、边距 32dp、卡片内边距 24dp、标题 32sp）、`values-sw840dp/`（720dp、边距 40dp、`values-land/`（横屏收窄上下留白），按屏宽与横竖屏调整边距、卡片内边距、标题字号、按钮高度
- `aapt dump configurations` 确认 `sw600dp / sw840dp / land / night / v36 / night-v36` 六组限定符均打入包

## 整体美化

按 Material 3 Expressive 的分组、大圆角、明确层级重做界面：

- 五张圆角卡片分组：录制流程（1→4）、高级选项、录制状态、辅助功能、使用说明；卡片色与输入框色深浅各一套
- 强调色实心主按钮（1 解析 / 3 开始）、描边次按钮（2 粘贴 / 存入地址簿 / 4 停止）、统一 ripple 反馈；圆角输入框与 Spinner
- 分组小标题用强调色，标题字号随屏宽放大，正文增加行距
- 1→4 顺序号、按钮排序、使用说明四步、固定保存目录、保活逻辑全部保持不变

## 验证与边界

- `aapt dump badging`：`versionCode='5' versionName='1.4'`，`platformBuildVersionCode='36'`、`compileSdkVersion='36'`
- `aapt dump --values resources` 确认 `content_width` 手机 `-1px` / sw600dp `600dp` / sw840dp `720dp`，`card_radius` v36 `30dp`，`top_extra` 28/36/40/36dp 各限定符生效
- dex 内含 `InsetsHelper`、`setOnApplyWindowInsetsListener`、`getInsetsController`、`setSystemBarsAppearance`
- 编译零错误（仅 deprecated / unused 警告），v2/v3 签名通过
- 录制逻辑一行未改；**未做真机验证**，Android 16 的 edge-to-edge 实际观感与折叠屏/平板布局需上机确认

---

# v1.5：修复「最后 10 秒无画面有音频」

`m3u8录制-v1.5.apk`（versionCode=6，versionName=1.5，compileSdk/targetSdk=36，v2/v3 签名通过）。
签名证书与 v1.4 一致（`8ee59f85…`），**可直接覆盖安装**。

## 问题定位（此前只是写进说明，未修代码）

两份实测源 FLV 的尾部本就只有音频 tag：

| 文件 | 视频 timestamp | 音频 timestamp | 尾部纯音频 |
|---|---|---|---|
| `232417_541` | 0~31960ms | 0~42803ms | 约 10.8s |
| `233943_542` | 0~27160ms | 0~33097ms | 约 6s |

`recordHevcMp4` 对 `pkt==1` 的 tag 全量写入，中间无丢帧；所以视频帧不是 App 丢的，是 CDN 停推视频但继续推音频。而 `Mp4Muxer.writeFile` 原先取 `max(vDur, aDurMs)` 作总时长并全量写音频样本表 → 视频轨走完后播放器定格/黑屏，只剩声音。

## 修复（方案 1：封口时音频对齐视频轨末尾）

`Mp4Muxer.writeFile` 新增截断：

- 按视频轨时长算出最多可容纳的 AAC 帧数：`maxFrames = vDur × 48000 / (1000 × 1024)`
- 超出部分的音频样本**不写入样本表**（`effASize`），对应字节也**不写进 mdat**（`copy` 增加限量版）
- `mvhd` / `tkhd` / `mdhd` 时长统一按 `max(vDur, effADurMs)`，音视频同时结束
- 录制链路一行未改，不丢任何帧，只在封口阶段处理
- 状态栏新增「已对齐音视频时长，裁掉尾部 N 秒纯音频」提示
- 防御：视频帧为空时保持原纯音频逻辑，不产出 0 时长文件

代价：尾部那段纯音频一并丢弃（本来也没有画面，信息量为零）。

## 验证（真实 JDK 运行 Mp4Muxer + ffprobe/ffmpeg 验收）

用沙盒 JDK 11 直接编译新版 `Mp4Muxer.java`，喂入两份用户上传的真实 FLV：

| 样本 | 改前 video / audio / 总 | 改后 video / audio / 总 |
|---|---|---|
| A（800 帧 / 1862 帧） | 32.0 / 39.72 / 39.72 | **32.0 / 32.0 / 32.0** |
| B（680 帧 / 1440 帧） | 27.2 / 30.72 / 30.72 | **27.2 / 27.2 / 27.2** |

- 两份均 `ffmpeg -f null -` 整段解码退出码 0
- 样本 A 抽**最后一秒**画面：1080×1920、像素标准差 48.9（真实画面，改前此处为黑屏/定格）
- 成品体积也相应减小（A 12,468,284 → 12,368,985 字节；B 12,563,019 → 12,516,492 字节）

## 交付

- `m3u8录制-v1.5.apk`：新版 APK
- `抖音直播/抖音直播_20261214_232417_541_音视频对齐.mp4`、`抖音直播_20261214_233943_542_音视频对齐.mp4`：用新版 muxer 重新封口的两份历史文件，可直接播放验证效果

**未做真机验证**；但 muxer 改动是真实 JDK 跑出真实文件并经 ffprobe/ffmpeg 验收的。

---

# v1.6：停止录制后的合成提速

`m3u8录制-v1.6.apk`（versionCode=7，versionName=1.6，compileSdk/targetSdk=36，v2/v3 签名通过）。
签名证书与 v1.4/v1.5 一致（`8ee59f85…`），**可直接覆盖安装**。

## 旧流程的瓶颈

`recordHevcMp4` 录制期把视频帧、音频帧分别写进 `getCacheDir()` 下的两个临时文件；停止后 `Mp4Muxer.Recorder.finish()` 把两份文件通过 `ContentResolver.openOutputStream` **全量复制一遍**到最终文件，再追加 moov。合成等待与文件大小成正比。

用真实 JDK 喂入用户上传的真实 FLV 帧数据实测（本地盘，取单次）：

| 数据量 | 录制期 addXxx | **停止后 finish（用户等待）** |
|---|---|---|
| 12MB | 1463ms | **1321ms** |
| 100MB | 8147ms | **4025ms** |

外推 1GB 录制约需 40 秒纯等待。

## 新流程：录制期直接写最终文件

`Mp4Muxer.Recorder` 重构：

- 录制期**每帧写成一个独立的 mdat box**（8 字节头 + 数据），同时在内存记下该帧 payload 的绝对偏移；ISO/IEC 14496-12 明确允许多个 mdat box，解析器按样本表偏移取数据
- 每样本一个 chunk：`stsc` 一条 `(1,1,1)` 覆盖全部，`stco` 逐样本给绝对偏移
- `BufferedOutputStream`（64KB）包住 content provider 的流，减少 write 次数；`logicPos` 自行累加，不受 buffer 未 flush 影响
- 停止时 `finish()` 只做 `flush()` + 追加一份 `moov`（`buildMoov()`），**不再读取或复制任何已录帧数据**
- v1.5 的音频对齐（截断到视频轨末尾）保留在 `buildMoov()`；被裁掉的音频 mdat box 留在文件尾部成为未引用 box，播放器按 box size 跳过
- `HlsRecorder` 异常分支改为**删除**未封口的半成品条目，而非 `publish`，避免目录里残留「有 mdat 无 moov」的不可播文件

## 耗时对比（同一真实 JDK、同一份帧数据）

| 数据量 | v1.5 finish | v1.6 finish | 提升 |
|---|---|---|---|
| 12MB | 1321ms | **188ms** | 7.0× |
| 100MB | 4025ms | **304ms** | 13.2× |
| 300MB | ~12s（外推） | **311ms** | ~38× |

合成等待基本不随录制时长增长（只与样本数决定的 moov 大小弱相关）。录制期写入也快 4~6 倍（1463→355ms、8147→1430ms），因为去掉了两个临时文件的写并加了缓冲。

## 产物验收

真实 JDK 编译新版 `Mp4Muxer.java` 跑出的文件：

- 12MB 样本：顶层 box 扫描 `12,495,316 / 12,495,316` 完整，**mdat 2662 个**、moov 19,575B（旧版 1 个 mdat、moov 10,383B）
- `ffprobe`：`hevc Main 1080×1920 25fps` + `aac LC 48000 立体声`，video/audio/总时长全部 32.0s（音视频对齐保持）
- 整段 `ffmpeg -f null -` 退出码 0；第 1 秒帧 std 50.7、最后一秒帧 std 48.9（真实画面，无黑屏）
- 样本 B：27.2/27.2/27.2s，整段解码退出码 0
- **300MB / 768s 大文件**：`-ss 120 -t 5` 随机 seek 解码退出码 0，`-ss 200` 抽帧 std 49.69 → stco 多项表正确

## 代价与边界

- 文件约大 1%：12,368,985 → 12,495,316 B。来源为每帧 8 字节 mdat 头（约 21KB）+ 被裁掉但未删除的尾部纯音频 box（约 100KB）；moov 从 10.4KB 增到 19.6KB（1 小时录制约 1MB）
- 结构由单 mdat 变为多 mdat，属标准用法且经 ffprobe/ffmpeg 与随机 seek 验证，但**未做真机验证**；若某厂商播放器对多 mdat 容错差，可回退 v1.5
- 异常中断会直接删除半成品文件，不再留下可诊断的残留（旧版留临时文件；状态栏异常文案仍保留）

---

# v1.7：按钮动作顺序守卫（不满足则提示）

`m3u8录制-v1.7.apk`（versionCode=8，versionName=1.7，compileSdk/targetSdk=36，v2/v3 签名通过）。
签名证书与 v1.4~v1.6 一致（`8ee59f85…`），**可直接覆盖安装**。

## 需求

点击按钮时判断动作逻辑，前置条件不满足就在状态栏明确提示原因并阻止动作，不再静默无反应。采用「1→4 顺序守卫」口径。

## 守卫规则

| 步骤 | 动作 | 前置条件 | 不满足时提示 |
|---|---|---|---|
| 1 | 解析真实地址（站内打开） | 流程起点，无前置 | —（录制中仅给非阻塞提示："网页仅用于查看，改地址请先执行 4"） |
| 2 | 从剪贴板填入 / 存入地址簿 | 不可在录制中改地址 | 「正在录制中，请先执行 4 停止并封口，再修改地址」 |
| 3 | 开始录制 | 未在录制 + 地址已填且合法 | 「已有录制任务在进行中，请先执行 4」或地址原因 |
| 4 | 停止并封口 | 正在录制 | 「当前没有录制任务，请先执行 3 开始录制」 |

统一提示格式：`步骤 N 未满足条件：<原因>`。

**地址合法性**（`StepGuard.urlProblem`，返回 null 表示可用）：
- 空 → 「还未填入真实地址，请先执行 1 解析真实地址、再执行 2 填入真实地址」
- 含空格/换行/制表符 → 「地址含空白字符，请从解析页重新复制（步骤 1→2）」
- 非 http:// / https:// 开头 → 「地址需以 http:// 或 https:// 开头，请先执行 1 解析并复制 HLS / FLV 地址」
- 长度 < 12 → 「地址不完整，请重新复制（步骤 1→2）」

「从剪贴板填入」额外分支：剪贴板为空 → 「剪贴板为空，请先在解析页复制 HLS / FLV 地址（步骤 1）」；内容不是有效地址 → 「剪贴板内容不是有效地址 —— <原因>」；读取异常 → 「剪贴板不可用（异常类名），可手动粘贴到地址框」。成功后状态栏引导下一步「可执行 3 开始录制」。
「存入地址簿」沿用同一地址校验，提示前缀「地址簿需要有效地址 —— <原因>」。

## 关键改动

- `syncButtons()` 不再用 `setEnabled(false)` 静默屏蔽 3/4 按钮，而是**始终可点击**，由 `guard()` 给出提示；录制中地址框与 Referer / UA / Cookie 输入框仍锁定
- 守卫逻辑抽到纯 Java 类 `StepGuard`（无 Android 依赖），`MainActivity.guard()` 统一入口调用 `StepGuard.problem(step, recording, url)`
- `begin()` 去掉原先重复的空地址/协议判断，改由 `guard(3)` 统一处理；「4 停止」的 `startService` 包了异常提示
- 辅助按钮（后台保活设置、历史更新说明）不参与 1→4 守卫
- 录制链路、m3u8/FLV/HEVC 处理与 v1.6 合成提速逻辑一行未改

## 验证

- `StepGuard` 用真实 JDK 编译并跑离线用例 **19/19 通过**：覆盖 1~4 各步骤的通过/拦截分支，以及空、null、ftp、裸域名、带空格、带换行、过短、合法 m3u8、带签名参数 HTTP 地址等 10 类地址
- 编译零错误，v2/v3 签名通过；dex 内确认 `StepGuard` 与全部守卫提示文案
- **未做真机验证**；`recording` 状态仍由服务广播驱动，进程被强杀后界面状态可能需重新进入刷新
