# m3u8 录制 · Android 直播流录制工具

一个**只负责「把流地址录下来」**的 Android 应用：填入你自己有权使用的 HLS (`.m3u8`) 或 FLV 直播流地址，前台服务拉流并落盘到 `Movies/抖音直播/`，文件平铺、按时间戳命名。

> **本项目不含任何流地址解析、签名复现、Cookie 伪造或鉴权绕过能力。** 地址需从合规渠道自行获取（自有推流、CDN 下发、开放平台接口、或解析站网页手动复制）。请仅录制你有权保存的内容，并遵守平台条款与著作权规定。

## 版本

当前 **v1.7**（versionCode 8），`compileSdk` / `targetSdk` 36。已签名成品见 [`m3u8录制-v1.7.apk`](./m3u8录制-v1.7.apk)，完整迭代记录见 [`CHANGELOG.md`](./CHANGELOG.md)。

## 使用流程

```
1  解析真实地址   ← App 内「解析站网页」按钮打开 ynvan.com 解析页（系统 WebView 内核）
2  填入真实地址   ← 从解析页复制 HLS / FLV 地址，粘贴或从剪贴板填入，可存入地址簿
3  开始录制
4  停止并封口
```

按钮点击会做 1→4 顺序守卫，条件不满足时状态栏给出具体原因并阻止动作。

## 能力

| 输入 | 处理 | 输出 |
|---|---|---|
| `.m3u8` | 轮询 media playlist、按绝对序号去重、下载分片、AES-128 解密（显式/隐式 IV）、本地封口 | `抖音直播_<时间戳>.m3u8` + 分片 `.ts` |
| 普通 `.flv` | 按 tag 边界写入、timestamp 增量重建、IDR 准入、onMetaData 回填 | `抖音直播_<时间戳>.flv` |
| HEVC/H.265 原画档（FLV CodecID=12） | 探测后直接转封装，不重编码 | `抖音直播_<时间戳>.mp4` |

其他特性：
- **停止后合成提速**：录制期每帧写成独立 mdat box 直接落最终文件，停止时只追加 moov；300MB 录制合成等待约 0.3 秒
- **尾部音视频对齐**：CDN 停推视频但继续推音频时，封口把音频轨截断到视频轨末尾，消除「最后几秒黑屏有声音」
- **深浅色自适应** + 多尺寸适配（sw600dp / sw840dp / land）+ Android 16 专属 edge-to-edge insets 处理
- **保活**：前台服务 `START_STICKY`、`stopWithTask=false`、CPU/WiFi 锁、通知常驻、电池优化白名单引导
- 可选 Referer / User-Agent / Cookie，地址簿，历史更新说明页

## 构建

```bash
# 需要 JDK 17、Android SDK platform 36、Gradle 8.13 + AGP 8.7.3
cd live-recorder
gradle :app:assembleDebug
```

签名密钥**不在本仓库中**（见 `.gitignore`）。用自己的密钥签名后再安装；更换签名证书需先卸载旧版。

## 边界

- 未做真机验证；厂商 MediaStore、后台清理策略、播放器对多 mdat 的容错可能有差异
- 原画档需要设备支持 HEVC 硬解；单次 mdat 上限 4GB（约 40 分钟原画）
- 保活只降低被系统杀的概率，不绕过系统限制；Android 15+ 对 `dataSync` 前台服务有单次时长上限

## 许可

见 [LICENSE](./LICENSE)（MIT）。
