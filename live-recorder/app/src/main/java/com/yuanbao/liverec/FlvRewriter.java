package com.yuanbao.liverec;

import java.io.OutputStream;

/**
 * 把"直播中间的一段 FLV 流"规范化成可离线播放的 FLV 文件。
 *
 * 直播 FLV 的特点：onMetaData 里 duration/filesize 为 0；tag 的 timestamp 从
 * 开播累计时刻起算（不是从 0）；没有关键帧索引。直接字节转存后播放器会读出
 * 巨大的起始时间与错误时长，甚至无法起播。
 *
 * 本类在写入时：
 *  1) 严格按 tag 边界输出，保证停止时不会留下半个 tag
 *  2) 把所有音视频 tag 的 timestamp 减去首帧基值，归一化为从 0 开始
 *  3) 记录 onMetaData 中 duration / filesize 的 AMF0 Number 槽位偏移，
 *     结束后由调用方原地回填 8 字节 double（不改变文件长度与任何偏移）
 */
public class FlvRewriter {

    /**
     * 直播 FLV 的 tag timestamp 常是「自开播起的绝对累计时刻」（如已播 3 小时 = 10800000ms），
     * 而 AVC/AAC 序列头的 timestamp 又恒为 0。若简单用 ts - 首帧基值，一旦首个 tag 是
     * 序列头(0)，后面 10800000 的媒体帧减完仍是 10800000 → 录几十秒却显示 3 小时。
     *
     * 因此改为按音视频分路的「增量重建」：只保留相邻 tag 的间隔，丢弃绝对时刻；
     * 异常跳变/回绕钳到合理帧间隔，输出时间轴从 0 连续单调。
     */
    private static final long MAX_DELTA_MS = 1000;   // 单帧间隔不可能超过 1 秒
    private static final long VIDEO_FALLBACK_MS = 40;
    private static final long AUDIO_FALLBACK_MS = 23;

    private final OutputStream os;
    private long outPos = 0;
    private long videoOutTs = 0;
    private long audioOutTs = 0;
    private long videoLastSrc = -1;
    private long audioLastSrc = -1;
    private long maxOutTs = 0;
    private int tagCount = 0;
    private int keyCount = 0;
    private int videoSeqCount = 0;
    private int audioSeqCount = 0;
    private boolean videoSeqSeen = false;
    private boolean audioSeqSeen = false;
    private long durationSlot = -1;
    private long filesizeSlot = -1;
    private boolean metaSeen = false;

    public FlvRewriter(OutputStream os) {
        this.os = os;
    }

    public long position() { return outPos; }
    public int tagCount() { return tagCount; }
    public int keyframeCount() { return keyCount; }
    public int videoSeqCount() { return videoSeqCount; }
    public int audioSeqCount() { return audioSeqCount; }
    public long durationSlot() { return durationSlot; }
    public long filesizeSlot() { return filesizeSlot; }
    public boolean hasMetadata() { return metaSeen; }

    public double durationSeconds() {
        return maxOutTs / 1000.0;
    }

    public void write(byte[] b) throws Exception {
        write(b, 0, b.length);
    }

    public void write(byte[] b, int off, int len) throws Exception {
        os.write(b, off, len);
        outPos += len;
    }

    public void flush() throws Exception {
        os.flush();
    }

    /**
     * 在输出的开头注入一份自己的 onMetaData（AMF0 ECMA array）。
     * 直播流自带的元数据时长恒为 0 且格式各异，注入一份固定结构后
     * duration / filesize 的 double 槽位可精确定位并在结束时原地回填。
     */
    public void injectMetadata() throws Exception {
        java.io.ByteArrayOutputStream amf = new java.io.ByteArrayOutputStream();
        amf.write(0x02);                       // AMF0 String
        amf.write(new byte[]{0, 10});
        amf.write("onMetaData".getBytes("UTF-8"));
        amf.write(0x08);                       // AMF0 ECMA array
        amf.write(new byte[]{0, 0, 0, 8});    // 8 个属性
        amfNumber(amf, "duration", 0);
        amfNumber(amf, "filesize", 0);
        amfNumber(amf, "width", 0);
        amfNumber(amf, "height", 0);
        amfNumber(amf, "videocodecid", 7);    // AVC
        amfNumber(amf, "audiocodecid", 10);   // AAC
        amfNumber(amf, "framerate", 0);
        amfString(amf, "encoder", "HlsRecorder");
        amf.write(new byte[]{0, 0, 0x09});    // ECMA array 结束

        byte[] data = amf.toByteArray();
        byte[] h = new byte[11];
        h[0] = 18;
        int sz = data.length;
        h[1] = (byte) (sz >>> 16);
        h[2] = (byte) (sz >>> 8);
        h[3] = (byte) sz;
        tag(h, data);                          // tag() 会自动登记 duration/filesize 槽位
        write(int32be(11 + sz));               // PrevTagSize
    }

    private static void amfKey(java.io.ByteArrayOutputStream a, String key) throws Exception {
        byte[] k = key.getBytes("UTF-8");
        a.write((k.length >>> 8) & 0xff);
        a.write(k.length & 0xff);
        a.write(k);
    }

    private static void amfNumber(java.io.ByteArrayOutputStream a, String key, double v)
            throws Exception {
        amfKey(a, key);
        a.write(0x00);
        a.write(doubleBe(v));
    }

    private static void amfString(java.io.ByteArrayOutputStream a, String key, String v)
            throws Exception {
        amfKey(a, key);
        a.write(0x02);
        byte[] s = v.getBytes("UTF-8");
        a.write((s.length >>> 8) & 0xff);
        a.write(s.length & 0xff);
        a.write(s);
    }

    /** 写入一个完整 tag：11 字节头 + data，并按增量重建 timestamp。 */
    public void tag(byte[] header, byte[] data) throws Exception {
        if (header.length != 11) throw new IllegalStateException("FLV tag 头应为 11 字节");
        int type = header[0] & 0xff;

        if (type == 9 || type == 8) {
            boolean video = type == 9;
            long src = ((long) (header[4] & 0xff))
                    | ((long) (header[5] & 0xff) << 8)
                    | ((long) (header[6] & 0xff) << 16)
                    | ((long) (header[7] & 0xff) << 24);
            long out;
            // AVC / AAC sequence header（AVCPacketType==0 / AACPacketType==0）作为该路起点
            boolean seqHeader = data.length > 1 && (data[1] & 0xff) == 0;
            long last = video ? videoLastSrc : audioLastSrc;
            long fallback = video ? VIDEO_FALLBACK_MS : AUDIO_FALLBACK_MS;
            if (seqHeader) {
                // 重连时 CDN 会再次下发序列头：绝不能把输出时间轴打回 0，
                // 否则后续帧 timestamp 回退、解码器混乱 → 黑屏但进度条在读
                out = video ? videoOutTs : audioOutTs;
                if (video) {
                    if (!videoSeqSeen) { videoSeqSeen = true; out = 0; }
                    videoSeqCount++;
                } else {
                    if (!audioSeqSeen) { audioSeqSeen = true; out = 0; }
                    audioSeqCount++;
                }
            } else if (last < 0) {
                out = video ? videoOutTs : audioOutTs;   // 该路首个媒体帧，不推进
            } else {
                long delta = src - last;
                // 绝对累计时刻、回绕、卡顿后的大跳变，一律钳到合理帧间隔
                if (delta < 0 || delta > MAX_DELTA_MS) delta = fallback;
                out = (video ? videoOutTs : audioOutTs) + delta;
            }
            if (video) videoOutTs = out; else audioOutTs = out;
            // 序列头的 src 时间基与媒体帧可能不同，不能拿它当下一帧的增量基准
            if (!seqHeader) {
                if (video) videoLastSrc = src; else audioLastSrc = src;
            }
            if (out > maxOutTs) maxOutTs = out;

            header[4] = (byte) (out & 0xff);
            header[5] = (byte) ((out >> 8) & 0xff);
            header[6] = (byte) ((out >> 16) & 0xff);
            header[7] = (byte) ((out >> 24) & 0xff);
            if (video && !seqHeader && data.length > 0
                    && ((data[0] >> 4) & 0x0f) == 1) keyCount++;
        } else if (type == 18 && !metaSeen) {
            metaSeen = true;
            long tagStart = outPos;
            int d = amfNumberSlot(data, "duration");
            int f = amfNumberSlot(data, "filesize");
            if (d >= 0) durationSlot = tagStart + 11 + d;
            if (f >= 0) filesizeSlot = tagStart + 11 + f;
        }

        write(header);
        write(data);
        tagCount++;
    }

    /** 返回 AMF0 Number 值 Double 起点相对 data 的偏移（不含 0x00 类型字节），找不到返回 -1。 */
    private static int amfNumberSlot(byte[] data, String key) {
        byte[] k = key.getBytes();
        for (int i = 0; i + k.length < data.length; i++) {
            boolean match = true;
            for (int j = 0; j < k.length; j++) {
                if (data[i + j] != k[j]) { match = false; break; }
            }
            if (!match) continue;
            int v = i + k.length;
            // AMF0 Number：0x00 后紧跟 8 字节大端 double
            if (v < data.length && data[v] == 0x00 && v + 9 <= data.length) return v + 1;
        }
        return -1;
    }

    public static byte[] int32be(int v) {
        return new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }

    public static byte[] doubleBe(double v) {
        long bits = Double.doubleToLongBits(v);
        byte[] b = new byte[8];
        for (int i = 0; i < 8; i++) b[i] = (byte) (bits >>> (56 - i * 8));
        return b;
    }
}
