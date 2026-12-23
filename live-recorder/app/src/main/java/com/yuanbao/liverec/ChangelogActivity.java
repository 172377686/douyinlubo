package com.yuanbao.liverec;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** 历史更新说明页：本地内置文案，不联网。 */
public class ChangelogActivity extends Activity {

    private static final String[][] ITEMS = new String[][]{
            {"v1.7 · 按钮动作顺序守卫（不满足则提示）",
                    "点击主流程按钮时先判断动作前置条件，不满足就在状态栏给出带步骤号的明确原因并阻止动作，不再静默无反应。\n"
                            + "规则：1 解析真实地址为起点无前置；2 填入真实地址不可在录制中改地址；3 开始录制要求未在录制且地址已填且合法；4 停止并封口要求正在录制。\n"
                            + "地址合法性统一校验：非空、不含空白字符、http/https 开头、长度足够；「从剪贴板填入」额外检查剪贴板为空/非地址/不可用，「存入地址簿」沿用同一校验。\n"
                            + "3/4 按钮改为始终可点击（此前用 setEnabled(false) 静默屏蔽点击），由守卫负责提示；录制中输入框仍锁定。\n"
                            + "守卫逻辑抽到纯 Java 的 StepGuard，离线用例 19/19 通过；录制链路与合成逻辑不变。"},
            {"v1.6 · 停止后合成提速（直接写最终文件）",
                    "旧流程：录制期把视频/音频帧写进两个 cache 临时文件，停止后再全量复制进最终文件并追加 moov —— 合成等待与文件大小成正比（实测 12MB≈1.3s、100MB≈4s，1GB 约需 40 秒）。\n"
                            + "新流程：录制期每帧写成一个独立 mdat box 并记下绝对偏移（ISO BMFF 允许多个 mdat），停止时只 flush 并追加 moov，不再复制任何已录数据。每样本一个 chunk，stsc 一条 (1,1,1)、stco 逐样本给偏移；BufferedOutputStream 减少向 content provider 的写入次数。\n"
                            + "实测合成等待：12MB 1321→188ms（7 倍）、100MB 4025→304ms（13 倍）、300MB 约 12s→311ms（约 38 倍），基本不随录制时长增长；录制期写入也快 4~6 倍。\n"
                            + "保留 v1.5 的音视频对齐；异常时删除未封口的半成品而非发布。代价：文件约大 1%（每帧 8 字节头 + 未引用的尾部音频 box），moov 略大。"},
            {"v1.5 · 修复尾部只有声音没有画面",
                    "问题：直播 CDN 常在尾部停推视频但继续推音频（实测源 FLV 尾部纯音频段 6~11 秒），此前 MP4 音频样本表全量写入，视频轨走完后播放器定格/黑屏，只剩声音。\n"
                            + "修复：封口时把音频轨截断到视频轨末尾 —— 按视频时长算出最多可容纳的 AAC 帧数，超出部分的样本不写入样本表、也不写进 mdat；mvhd / tkhd 时长取视频轨时长。视频音频同时结束，黑屏段消失。\n"
                            + "录制链路不丢任何帧，仅在封口阶段处理；结束状态会提示「已对齐音视频时长，裁掉尾部 N 秒纯音频」。\n"
                            + "代价：尾部那段纯音频一并丢弃（本来也没有画面）。"},
            {"v1.4 · Android 16 专属优化 + 多尺寸适配",
                    "compileSdk / targetSdk 升至 36（Android 16），仅针对 Android 16 优化：targetSdk 36 起系统强制 edge-to-edge，新增 values-v36 与 values-night-v36 主题、InsetsHelper 用 WindowInsets.Type.systemBars + displayCutout 处理系统栏/挖孔留白，并按夜间模式调整状态栏图标明暗；低于 Android 16 的设备行为不变。\n"
                            + "整体内容下移：顶部呼吸空间、标题与副标题重排，ScrollView 设 clipToPadding=false 支持滚动内容延伸到系统栏后方。\n"
                            + "适配更多尺寸：新增 values-sw600dp / values-sw840dp / values-land 尺寸资源，内容在大屏上限宽居中（600dp / 720dp），按屏宽/横竖屏调整边距、卡片内边距、标题字号与按钮高度。\n"
                            + "整体美化：按 Material 3 Expressive 思路改为圆角分组卡片（录制流程 / 高级选项 / 录制状态 / 辅助功能 / 使用说明）、强调色主按钮、描边次按钮与 ripple、统一圆角输入框，深浅色各一套配色。\n"
                            + "录制逻辑不变。"},
            {"v1.3 · 使用说明 + 按钮排序 + 后台保活",
                    "底部新增「使用说明」：1 解析真实地址 / 2 填入真实地址 / 3 开始录制 / 4 停止并封口。\n"
                            + "按钮按 1→4 主流程重排并加顺序号；存入地址簿、后台保活设置、历史更新说明归到辅助区，不占用编号。\n"
                            + "保活加强：前台服务改 START_STICKY、android:stopWithTask=false、onTaskRemoved 保留服务；通知设为 CATEGORY_SERVICE + 锁屏可见 + 点击回应用；录制期间持有 PARTIAL_WAKE_LOCK 与 WIFI_MODE_FULL_HIGH_PERF 锁，结束/异常/销毁时释放。\n"
                            + "新增「后台保活设置」引导加入电池优化白名单；未在白名单时启动录制会在状态栏提示。\n"
                            + "录制逻辑不变。"},
            {"v1.2 · 深浅色自适应 + 固定保存目录",
                    "界面随系统深浅色自动切换：新增 values-night 配色与深色主题，主界面、网页页、更新说明页的文字/背景/分隔线全部改用主题色。\n"
                            + "站内网页内容也跟随系统夜间模式（Android 10+ 自动暗化）。\n"
                            + "保存目录固定为 Movies/抖音直播（文件平铺、按时间戳命名），移除「选择保存目录」按钮与整套 SAF 目录授权逻辑，不再提供选择。\n"
                            + "录制逻辑不变。"},
            {"v1.1 · App 内网页 + 更新说明",
                    "新增「解析站网页」按钮：用系统 WebView（Chromium 内核）站内打开 ynvan 解析页，顶部带「关闭」按钮，另有「浏览器」按钮可切到系统浏览器。\n"
                            + "新增「历史更新说明」按钮，即本页。\n"
                            + "非 http(s) 协议（intent:// 等）交由系统处理，避免站内页被拉起第三方 App。"},
            {"第八轮 · 修复探测短读（黑屏未解决的根因）",
                    "probe() 改为循环读满 512 字节：网络流单次 read 不保证填满（实测首读仅 60 字节），导致 CodecID 探测不到、错走 FLV 分支。\n"
                            + "detectVideoCodec 找不到时返回 -1 而非默认 7；新增 ensureCodec() 持续追加读取，已读字节完整回放不丢数据。\n"
                            + "启动即显示「视频编码探测：CodecID=x」；recordFlv 运行时复核，发现 HEVC 立即停止并报错，不再静默产出黑屏文件。"},
            {"第七轮 · HEVC 原画档自动转 MP4",
                    "根因：抖音原画为 H.265 塞进 FLV 的私有扩展（CodecID=12），标准播放器不认，表现为黑屏但进度条走。\n"
                            + "新增 Mp4Muxer：检测到 CodecID=12 时直接转封装标准 MP4（hvc1/hvcC + mp4a/esds），不重编码。\n"
                            + "同时修正注入的 onMetaData 中 videocodecid 与实际编码不一致的问题。"},
            {"第六轮 · IDR 准入",
                    "等待「AVC 序列头 + 首个 IDR」到达才开始写文件；序列头自身 FrameType=1 会被误判为关键帧，已排除。\n"
                            + "IDR 之前的 P/B 帧直接丢弃，避免中途接入产生不可解码画面。\n"
                            + "重复序列头不再重置时间轴；12 秒超时明确告警而非产出黑屏文件。"},
            {"第五轮 · timestamp 增量重建",
                    "直播流媒体帧 timestamp 是自开播起的绝对累计时刻（3 小时），旧算法减首帧基值无效。\n"
                            + "改为按音视频分路增量重建：只保留相邻 tag 间隔，跳变/回绕/重连钳到合理帧间隔。\n"
                            + "新增墙钟校准与 SPS/PPS 诊断。"},
            {"第四轮 · 文件平铺命名",
                    "取消子目录，所有文件直接平铺在「抖音直播」目录内，前缀精确到毫秒（抖音直播_yyyyMMdd_HHmmss_xxx）。\n"
                            + "HLS 的 m3u8 与分片共用同一前缀。"},
            {"第三轮 · FLV 规范化",
                    "新增 FlvRewriter：按 tag 边界写入、timestamp 归一化、注入结构固定的 onMetaData、结束时原地回填 duration/filesize。\n"
                            + "同时区分开 playlist / 分片 / 密钥的体积限额，报错文案各自明确。"},
            {"第二轮 · 地址类型识别",
                    "新增 probe() 判定返回内容是 m3u8 还是 FLV：此前把整段 FLV 直播流当 playlist 下载，读到 32MB 才报「分片超过 32MB」。\n"
                            + "FLV 模式持续转存并断流重连；m3u8 改为写入 MediaStore.Files，启动即落一份索引文件。"},
            {"第一轮 · um3u8 拉流录制",
                    "从录屏方案改为 HLS/FLV 拉流录制：轮询 media playlist、按绝对序号去重、下载分片、AES-128 解密（显式/隐式 IV）、本地封口。\n"
                            + "master playlist 自动选最高带宽；可选 ffmpeg remux 成 MP4。"}
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(c(R.color.bg));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(c(R.color.surface));
        bar.setPadding(dp(8), dp(10), dp(8), dp(10));
        root.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button close = new Button(this);
        close.setText("关闭");
                close.setTextSize(14);
        close.setTextColor(c(R.color.text_primary));
        close.setBackgroundColor(Color.TRANSPARENT);
        close.setPadding(dp(8), dp(4), dp(8), dp(4));
        close.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(close, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView t = new TextView(this);
        t.setText("历史更新说明");
        t.setTextSize(15);
        t.setTextColor(c(R.color.text_primary));
        t.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.weight = 1f;
        bar.addView(t, tp);

        TextView placeholder = new TextView(this);
        placeholder.setText("   ");
        bar.addView(placeholder, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(12), dp(16), dp(24));

        for (int i = 0; i < ITEMS.length; i++) {
            TextView h = new TextView(this);
            h.setText(ITEMS[i][0]);
            h.setTextSize(14);
            h.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            h.setTextColor(c(R.color.text_primary));
            h.setPadding(0, dp(12), 0, dp(4));
            box.addView(h);

            TextView b = new TextView(this);
            b.setText(ITEMS[i][1]);
            b.setTextSize(12.5f);
            b.setTextColor(c(R.color.text_secondary));
            b.setLineSpacing(dp(2), 1f);
            box.addView(b);

            if (i < ITEMS.length - 1) {
                View line = new View(this);
                line.setBackgroundColor(c(R.color.divider));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 1);
                lp.topMargin = dp(10);
                box.addView(line, lp);
            }
        }

        TextView foot = new TextView(this);
        foot.setText("本应用不解析流地址、不绕过鉴权，仅拉取你填入的地址并落盘。请仅录制你有权保存的内容。");
        foot.setTextSize(11.5f);
        foot.setTextColor(c(R.color.text_hint));
        foot.setPadding(0, dp(16), 0, 0);
        box.addView(foot);

        sv.addView(box, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0));
        ((LinearLayout.LayoutParams) sv.getLayoutParams()).weight = 1f;

        setContentView(root);
        InsetsHelper.apply(this, root, false);
    }

    private int c(int id) {
        return getResources().getColor(id, getTheme());
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
