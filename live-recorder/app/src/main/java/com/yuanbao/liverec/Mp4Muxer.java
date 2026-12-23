package com.yuanbao.liverec;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;

/**
 * 极简 MP4 封装器：把 enhanced-RTMP FLV 里的 HEVC(hvc1) 视频与 AAC-LC 音频
 * 重新封装成标准 MP4。不重编码，只换容器。
 *
 * 抖音原画 FLV 用 CodecID=12 (HEVC) 的私有扩展塞进标准 FLV 容器，
 * 绝大多数播放器（含 MX Player、标准 ffmpeg）不认，表现为黑屏但进度条在读。
 * 把同样的 NALU 和 AAC 帧装进 MP4/hvc1 后即可正常解码。
 *
 * 布局：ftyp + mdat(先连续视频后连续音频) + moov（moov 在末尾，stco 用绝对偏移）。
 * 每轨一个 chunk，stsc/stco 极简；sample 表在录制期只存 size/delta，帧数据放缓存文件。
 */
public class Mp4Muxer {

    private static final int VIDEO_TIMESCALE = 1000;
    private static final int AUDIO_TIMESCALE = 48000;
    private static final long AUDIO_SAMPLES_PER_FRAME = 1024;

    /** 每帧一个独立 mdat box 的头部开销。 */
    private static final int MDAT_HEADER = 8;

    /**
     * 录制期直接把帧写进最终文件，不再落临时缓存文件。
     *
     * v1.6 性能改造：旧版把视频/音频帧写进两个 cache 临时文件，停止后再把
     * 两份文件全量复制进 MediaStore 输出流并追加 moov —— 合成耗时与文件大小
     * 成正比（实测 12MB≈1.3s、100MB≈4s，1GB 录制约需 40 秒纯等待）。
     *
     * 现在：录制期每帧写成一个独立 mdat box（ISO BMFF 允许多个 mdat），
     * 同时在内存里记下该帧数据在文件中的绝对偏移；停止时只需 flush 并
     * 追加一份 moov（几十 KB ~ 1MB），合成耗时与文件大小基本无关。
     * 每样本一个 chunk，stsc 一条 (1,1,1)、stco 逐样本给绝对偏移。
     * BufferedOutputStream 减少向 content provider 的 write 次数。
     */
    public static class Recorder {
        private final BufferedOutputStream out;
        private long logicPos;                       // 已写入的逻辑字节数（含 buffer 中未 flush 的）
        private final ArrayList<Long> vSize = new ArrayList<Long>();
        private final ArrayList<Long> vDelta = new ArrayList<Long>();
        private final ArrayList<Long> vOff = new ArrayList<Long>();
        private final ArrayList<Boolean> vSync = new ArrayList<Boolean>();
        private final ArrayList<Long> aSize = new ArrayList<Long>();
        private final ArrayList<Long> aOff = new ArrayList<Long>();
        private long vBytes = 0, aBytes = 0;
        private byte[] hvcC, asc;
        private int width, height;
        private boolean finished = false;

        public Recorder(OutputStream os) throws Exception {
            out = new BufferedOutputStream(os, 65536);
            w(ftyp());
        }

        private void w(byte[] b) throws Exception {
            out.write(b);
            logicPos += b.length;
        }

        /** 把一个样本写成独立的 mdat box，返回其 payload 的绝对偏移。 */
        private long writeSample(byte[] data) throws Exception {
            long payloadOff = logicPos + MDAT_HEADER;
            byte[] header = new byte[MDAT_HEADER];
            int total = MDAT_HEADER + data.length;
            header[0] = (byte) (total >>> 24);
            header[1] = (byte) (total >>> 16);
            header[2] = (byte) (total >>> 8);
            header[3] = (byte) total;
            header[4] = 'm'; header[5] = 'd'; header[6] = 'a'; header[7] = 't';
            w(header);
            w(data);
            return payloadOff;
        }

        public void setVideoConfig(byte[] hvcC, int width, int height) {
            this.hvcC = hvcC; this.width = width; this.height = height;
        }
        public void setAudioConfig(byte[] asc) { this.asc = asc; }

        /** avccFrame 已是 4 字节长度前缀的 NALU 序列（直接来自源，不含 FLV 头）。 */
        public void addVideo(byte[] avccFrame, long deltaMs, boolean sync) throws Exception {
            long off = writeSample(avccFrame);
            vOff.add(off);
            vSize.add((long) avccFrame.length);
            vDelta.add(deltaMs);
            vSync.add(sync);
            vBytes += avccFrame.length;
        }

        /** rawAac 是裸 AAC 帧（不含 FLV AudioTagHeader / ADTS）。 */
        public void addAudio(byte[] rawAac) throws Exception {
            long off = writeSample(rawAac);
            aOff.add(off);
            aSize.add((long) rawAac.length);
            aBytes += rawAac.length;
        }

        public long videoFrames() { return vSize.size(); }
        public long audioFrames() { return aSize.size(); }

        /** 停止后只需追加 moov，不再复制任何已录数据。 */
        public void finish() throws Exception {
            if (finished) return;
            finished = true;
            out.flush();
            byte[] moov = buildMoov(hvcC, asc, width, height,
                    vSize, vDelta, vSync, vOff, aSize, aOff);
            w(moov);
            out.flush();
        }

        public void abort() {
            try { out.flush(); } catch (Throwable ignored) { }
            try { out.close(); } catch (Throwable ignored) { }
        }
    }

    // ---------- box 构造 ----------

    private static byte[] box(String type, byte[]... payloads) {
        int len = 8;
        for (byte[] p : payloads) len += p.length;
        ByteBuffer b = ByteBuffer.allocate(len).order(ByteOrder.BIG_ENDIAN);
        b.putInt(len);
        b.put(type.getBytes());
        for (byte[] p : payloads) b.put(p);
        return b.array();
    }

    private static byte[] full(String type, int ver, int flags, byte[]... payloads) {
        ByteBuffer h = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN);
        h.put((byte) ver);
        h.put((byte) ((flags >> 16) & 0xff));
        h.put((byte) ((flags >> 8) & 0xff));
        h.put((byte) (flags & 0xff));
        byte[][] all = new byte[payloads.length + 1][];
        all[0] = h.array();
        System.arraycopy(payloads, 0, all, 1, payloads.length);
        return box(type, all);
    }

    private static byte[] be32(long v) {
        return ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt((int) v).array();
    }
    private static byte[] be16(int v) {
        return ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort((short) v).array();
    }
    private static byte[] zeros(int n) { return new byte[n]; }
    /** ISO BMFF 3x3 变换矩阵，9 个 32 位定点数 = 36 字节。 */
    private static final byte[] MATRIX = {
            0, 1, 0, 0,   0, 0, 0, 0,   0, 0, 0, 0,
            0, 1, 0, 0,   0, 0, 0, 0,   0, 0, 0, 0,
            0x40, 0, 0, 0
    };

    private static byte[] ftyp() {
        ByteBuffer b = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN);
        b.putInt(32); b.put("ftyp".getBytes());
        b.put("isom".getBytes());      // major brand
        b.putInt(0x200);               // minor version
        b.put("isom".getBytes()); b.put("iso2".getBytes());
        b.put("hvc1".getBytes()); b.put("mp41".getBytes());
        return b.array();
    }

    private static byte[] mvhd(long durationMs) {
        ByteBuffer b = ByteBuffer.allocate(108).order(ByteOrder.BIG_ENDIAN);
        b.putInt(108); b.put("mvhd".getBytes());
        b.putInt(0);                        // version + flags
        b.putInt(0); b.putInt(0);           // creation / modification
        b.putInt(1000);                     // timescale
        b.putInt((int) durationMs);
        b.putInt(0x00010000);               // rate 1.0
        b.putShort((short) 0x0100);         // volume 1.0
        b.put(zeros(10));
        b.put(MATRIX);
        b.put(zeros(24));
        b.putInt(3);                        // next_track_ID
        return b.array();
    }

    private static byte[] tkhd(int trackId, long durationMs, int w, int h, boolean video) {
        ByteBuffer b = ByteBuffer.allocate(92).order(ByteOrder.BIG_ENDIAN);
        b.putInt(92); b.put("tkhd".getBytes());
        b.putInt(0x00000007);               // version 0, flags 7 (enabled|inMovie|inPreview)
        b.putInt(0); b.putInt(0);
        b.putInt(trackId);
        b.putInt(0);                        // reserved
        b.putInt((int) durationMs);
        b.put(zeros(8));
        b.putShort((short) 0);              // layer
        b.putShort((short) 0);              // alternate_group
        b.putShort((short) (video ? 0 : 0x0100));
        b.putShort((short) 0);
        b.put(MATRIX);
        b.putInt(w << 16);                  // 16.16
        b.putInt(h << 16);
        return b.array();
    }

    private static byte[] mdhd(int timescale, long duration) {
        ByteBuffer b = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN);
        b.putInt(32); b.put("mdhd".getBytes());
        b.putInt(0);
        b.putInt(0); b.putInt(0);
        b.putInt(timescale);
        b.putInt((int) duration);
        b.putShort((short) 0x55c4);         // 'und'
        b.putShort((short) 0);
        return b.array();
    }

    private static byte[] hdlr(String type) {
        ByteBuffer b = ByteBuffer.allocate(33).order(ByteOrder.BIG_ENDIAN);
        b.putInt(33); b.put("hdlr".getBytes());
        b.putInt(0);
        b.putInt(0);
        b.put(type.getBytes());
        b.put(zeros(12));
        b.put((byte) 0);                    // name 以 \0 结尾
        return b.array();
    }

    private static byte[] dinf() {
        byte[] url = full("url ", 0, 1);
        return box("dinf", full("dref", 0, 0, be32(1), url));
    }

    private static byte[] hvc1Entry(byte[] hvcC, int w, int h) {
        ByteBuffer b = ByteBuffer.allocate(94 + hvcC.length)
                .order(ByteOrder.BIG_ENDIAN);
        b.putInt(94 + hvcC.length);
        b.put("hvc1".getBytes());
        b.put(zeros(6)); b.putShort((short) 1);       // data_reference_index
        b.put(zeros(16));
        b.putShort((short) w); b.putShort((short) h);
        b.putInt(0x00480000); b.putInt(0x00480000);   // 72 dpi
        b.putInt(0);
        b.putShort((short) 1);                        // frame_count
        b.put(zeros(32));                             // compressorname
        b.putShort((short) 0x0018);                   // depth
        b.putShort((short) -1);                        // pre_defined
        byte[] hvcCBox = box("hvcC", hvcC);
        b.put(hvcCBox);
        return b.array();
    }

    private static byte[] esds(byte[] asc) {
        // DecoderSpecificInfo (0x05)
        byte[] dsi = desc(0x05, asc);
        // DecoderConfigDescriptor (0x04): objectTypeIndication=0x40 (MPEG-4 Audio)
        ByteBuffer dcd = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN);
        dcd.put((byte) 0x40);
        dcd.put((byte) 0x15);              // streamType=5(Audio)<<2 | upStream=0 | reserved=1
        dcd.put(new byte[]{0, 0, 0});      // bufferSizeDB
        dcd.putInt(0);                     // maxBitrate
        dcd.putInt(0);                     // avgBitrate
        byte[] dc = desc(0x04, concat(dcd.array(), dsi));
        byte[] sl = desc(0x06, new byte[]{0x02});
        // ES_Descriptor (0x03)
        ByteBuffer es = ByteBuffer.allocate(3).order(ByteOrder.BIG_ENDIAN);
        es.putShort((short) 1);            // ES_ID
        es.put((byte) 0);                  // flags
        byte[] esd = desc(0x03, concat(es.array(), dc, sl));
        return full("esds", 0, 0, esd);
    }

    private static byte[] desc(int tag, byte[] payload) {
        byte[] r = new byte[2 + payload.length];
        r[0] = (byte) tag;
        r[1] = (byte) payload.length;     // 一律 < 128
        System.arraycopy(payload, 0, r, 2, payload.length);
        return r;
    }

    private static byte[] concat(byte[]... arrs) {
        int n = 0; for (byte[] a : arrs) n += a.length;
        byte[] r = new byte[n]; int p = 0;
        for (byte[] a : arrs) { System.arraycopy(a, 0, r, p, a.length); p += a.length; }
        return r;
    }

    private static byte[] mp4aEntry(byte[] asc) {
        byte[] esdsBox = esds(asc);
        ByteBuffer b = ByteBuffer.allocate(8 + 28 + esdsBox.length).order(ByteOrder.BIG_ENDIAN);
        b.putInt(8 + 28 + esdsBox.length);
        b.put("mp4a".getBytes());
        b.put(zeros(6)); b.putShort((short) 1);
        b.put(zeros(8));
        b.putShort((short) 2);             // channelcount
        b.putShort((short) 16);            // samplesize
        b.putShort((short) 0); b.putShort((short) 0);
        b.putInt(48000 << 16);             // samplerate 16.16
        b.put(esdsBox);
        return b.array();
    }

    private static byte[] stsd(byte[] entry) {
        return full("stsd", 0, 0, be32(1), entry);
    }

    /** stts：把连续相同 delta 合并。 */
    private static byte[] stts(ArrayList<Long> deltas) {
        ArrayList<long[]> runs = new ArrayList<long[]>();
        for (long d : deltas) {
            long v = d < 1 ? 1 : d;
            if (!runs.isEmpty() && runs.get(runs.size() - 1)[1] == v) {
                runs.get(runs.size() - 1)[0]++;
            } else {
                runs.add(new long[]{1, v});
            }
        }
        ByteBuffer b = ByteBuffer.allocate(16 + runs.size() * 8).order(ByteOrder.BIG_ENDIAN);
        b.putInt(16 + runs.size() * 8); b.put("stts".getBytes());
        b.putInt(0);
        b.putInt(runs.size());
        for (long[] r : runs) { b.putInt((int) r[0]); b.putInt((int) r[1]); }
        return b.array();
    }

    private static byte[] stsz(ArrayList<Long> sizes) {
        ByteBuffer b = ByteBuffer.allocate(20 + sizes.size() * 4).order(ByteOrder.BIG_ENDIAN);
        b.putInt(20 + sizes.size() * 4); b.put("stsz".getBytes());
        b.putInt(0);
        b.putInt(0);                       // sample_size=0 → 逐样本给
        b.putInt(sizes.size());
        for (long s : sizes) b.putInt((int) s);
        return b.array();
    }

    /** 每样本一个 chunk：一条 (first_chunk=1, samples_per_chunk=1, desc=1) 覆盖全部。 */
    private static byte[] stsc(int sampleCount) {
        if (sampleCount == 0) return full("stsc", 0, 0, be32(0));
        return full("stsc", 0, 0, be32(1), be32(1), be32(1), be32(1));
    }

    private static byte[] stco(ArrayList<Long> offsets) {
        int n = offsets.size();
        ByteBuffer b = ByteBuffer.allocate(16 + n * 4).order(ByteOrder.BIG_ENDIAN);
        b.putInt(16 + n * 4); b.put("stco".getBytes());
        b.putInt(0);
        b.putInt(n);
        for (long o : offsets) b.putInt((int) o);
        return b.array();
    }

    private static byte[] stss(ArrayList<Boolean> sync) {
        ArrayList<Integer> nums = new ArrayList<Integer>();
        for (int i = 0; i < sync.size(); i++) if (sync.get(i)) nums.add(i + 1);
        ByteBuffer b = ByteBuffer.allocate(16 + nums.size() * 4).order(ByteOrder.BIG_ENDIAN);
        b.putInt(16 + nums.size() * 4); b.put("stss".getBytes());
        b.putInt(0);
        b.putInt(nums.size());
        for (int n : nums) b.putInt(n);
        return b.array();
    }

    private static byte[] trak(int trackId, long durationMs, int timescale, long mediaDuration,
                              String handler, byte[] sampleEntry, ArrayList<Long> sizes,
                              ArrayList<Long> deltas, ArrayList<Boolean> sync,
                              ArrayList<Long> offsets, int w, int h, boolean video) {
        byte[] stbl = box("stbl",
                stsd(sampleEntry),
                stts(deltas),
                stsc(sizes.size()),
                stsz(sizes),
                stco(offsets),
                video ? stss(sync) : zeros(0));
        byte[] minf = box("minf",
                video ? full("vmhd", 0, 1, zeros(8)) : full("smhd", 0, 0, zeros(4)),
                dinf(),
                stbl);
        byte[] mdia = box("mdia",
                mdhd(timescale, mediaDuration),
                hdlr(handler),
                minf);
        return box("trak", tkhd(trackId, durationMs, w, h, video), mdia);
    }

    // ---------- 组装 ----------

    /** 仅构建 moov（样本表）；不再读取/复制任何帧数据文件。 */
    private static byte[] buildMoov(byte[] hvcC, byte[] asc, int w, int h,
                                    ArrayList<Long> vSize, ArrayList<Long> vDelta,
                                    ArrayList<Boolean> vSync, ArrayList<Long> vOff,
                                    ArrayList<Long> aSize, ArrayList<Long> aOff) {
        long vDur = 0; for (long d : vDelta) vDur += (d < 1 ? 1 : d);

        // v1.5 的音频对齐逻辑保留：把音频轨截断到视频轨末尾，
        // 消除「最后几秒只有声音没有画面」。被裁掉的音频 mdat box 留在文件尾部，
        // 不被样本表引用，播放器按 box size 直接跳过（ISO BMFF 允许未引用 box）。
        ArrayList<Long> effASize = aSize, effAOff = aOff;
        if (!vSize.isEmpty() && vDur > 0) {
            long maxFrames = (vDur * AUDIO_TIMESCALE) / (1000L * AUDIO_SAMPLES_PER_FRAME);
            if (maxFrames < aSize.size()) {
                effASize = new ArrayList<Long>(aSize.subList(0, (int) maxFrames));
                effAOff = new ArrayList<Long>(aOff.subList(0, (int) maxFrames));
            }
        }
        long effADur = effASize.size() * AUDIO_SAMPLES_PER_FRAME;
        long effADurMs = (effADur * 1000L) / AUDIO_TIMESCALE;
        long durationMs = Math.max(vDur, effADurMs);
        long trimmedMs = (aSize.size() - effASize.size())
                * AUDIO_SAMPLES_PER_FRAME * 1000L / AUDIO_TIMESCALE;

        byte[] vTrak = trak(1, durationMs, VIDEO_TIMESCALE, vDur, "vide",
                hvc1Entry(hvcC, w, h), vSize, vDelta, vSync, vOff, w, h, true);
        byte[] aTrak = trak(2, durationMs, AUDIO_TIMESCALE, effADur, "soun",
                mp4aEntry(asc), effASize, uniformDeltas(effASize.size()), null,
                effAOff, 0, 0, false);
        byte[] moov = box("moov", mvhd(durationMs), vTrak, aTrak);
        lastTrimmedMs = trimmedMs;
        return moov;
    }

    /** finish 后回填：本次被裁掉的尾部纯音频时长（毫秒），供状态栏提示。 */
    private static volatile long lastTrimmedMs = 0;

    public static long trimmedAudioMs() { return lastTrimmedMs; }

    private static ArrayList<Long> uniformDeltas(int n) {
        ArrayList<Long> r = new ArrayList<Long>(n);
        for (int i = 0; i < n; i++) r.add(AUDIO_SAMPLES_PER_FRAME);
        return r;
    }

}
