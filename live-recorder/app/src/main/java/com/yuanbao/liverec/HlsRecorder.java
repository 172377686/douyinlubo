package com.yuanbao.liverec;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;


import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 通用直播流录制器：HLS(m3u8) 与 FLV 直播流。
 * HLS：轮询 media playlist -> 去重下载 TS 分片 -> AES-128 解密 -> 本地 VOD m3u8 + 分片。
 * FLV：直接把 HTTP 流字节转存为 .flv。
 * 不解析、不绕过任何平台的流地址鉴权；地址由调用方提供。
 */
public class HlsRecorder {

    public interface Callback {
        void onStatus(String msg);
    }

    private static final String DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36";

    // 三类请求分别限额：playlist 必须小，分片可以大，密钥最小
    private static final int MAX_PLAYLIST = 1024 * 1024;        // 1MB
    private static final int MAX_SEGMENT = 64 * 1024 * 1024;     // 64MB
    private static final int MAX_KEY = 64 * 1024;

    private static final int MODE_UNKNOWN = 0;
    private static final int MODE_HLS = 1;
    private static final int MODE_FLV = 2;

    private final Context ctx;
    private final String playlistUrl;
    private final String referer;
    private final String userAgent;
    private final String cookie;
    private final Callback cb;
    private final String stem;      // 文件名前缀，不再用作子目录名
    private final String relPath;   // 直接就是保存目录本身

    private volatile boolean running = true;
    private final Set<String> seen = new HashSet<String>();
    private final ArrayList<Seg> written = new ArrayList<Seg>();
    private final Map<String, byte[]> keyCache = new HashMap<String, byte[]>();
    private Uri playlistUri;
    private int targetDuration = 2;
    private long totalBytes = 0;
    private int errors = 0;
    private int segFailures = 0;
    private long lastBeat = 0;
    private String probeContentType = "";
    private String probeHead = "";
    // FLV 探测时已建立的连接与已读头部，直接交给录制循环复用，避免重连
    private HttpURLConnection pendingConn;
    private InputStream pendingIn;
    private byte[] pendingHead;

    private static class Key {
        String uri;
        String iv;
    }

    private static class Seg {
        String uri;
        double duration;
        Key key;
        long absSeq;
        String localName;
    }

    private static class Playlist {
        boolean master;
        boolean endlist;
        int mediaSequence;
        int targetDuration;
        ArrayList<Variant> variants = new ArrayList<Variant>();
        ArrayList<Seg> segments = new ArrayList<Seg>();

        static class Variant {
            String uri;
            long bandwidth;
        }
    }

    public HlsRecorder(Context ctx, String url, String referer, String ua,
                       String cookie, Callback cb) {
        this.ctx = ctx;
        this.playlistUrl = url;
        this.referer = referer;
        this.userAgent = (ua == null || ua.length() == 0) ? DEFAULT_UA : ua;
        this.cookie = cookie;
        this.cb = cb;
        this.stem = "抖音直播_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.CHINA).format(new Date());
        this.relPath = "Movies/抖音直播";   // 固定保存目录，不再提供选择
    }

    public String getSession() { return stem; }
    public String getRelativePath() { return relPath; }
    private String playlistName() { return stem + ".m3u8"; }
    private String flvName() { return stem + ".flv"; }
    private String mp4Name() { return stem + ".mp4"; }

    public void stop() { running = false; }

    private void status(String s) {
        if (cb == null) return;
        try { cb.onStatus(s); }
        catch (Throwable t) { android.util.Log.e("HlsRec", "status failed", t); }
    }

    private static String brief(String u) {
        if (u == null) return "(null)";
        return u.length() > 90 ? u.substring(0, 90) + "…" : u;
    }

    private static String mb(long n) { return String.format(Locale.US, "%.2f", n / 1048576.0); }

    // ---------- HTTP ----------

    private static boolean isRedirect(int c) {
        return c == 301 || c == 302 || c == 303 || c == 307 || c == 308;
    }

    /** 打开连接、手工跟随重定向；调用方负责 disconnect。 */
    private HttpURLConnection open(String url) throws Exception {
        String cur = url;
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(12000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("User-Agent", userAgent);
            c.setRequestProperty("Accept", "*/*");
            if (referer != null && referer.length() > 0) c.setRequestProperty("Referer", referer);
            if (cookie != null && cookie.length() > 0) c.setRequestProperty("Cookie", cookie);
            int code;
            try {
                code = c.getResponseCode();
            } catch (Exception e) {
                c.disconnect();
                throw e;
            }
            if (isRedirect(code)) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null) throw new IllegalStateException("HTTP " + code + " 无 Location");
                cur = resolve(cur, loc);
                continue;
            }
            if (code != 200) {
                String extra = "";
                try {
                    InputStream es = c.getErrorStream();
                    if (es != null) {
                        byte[] b = new byte[256];
                        int n = es.read(b);
                        if (n > 0) extra = " / " + new String(b, 0, n, "UTF-8").trim();
                        es.close();
                    }
                } catch (Exception ignored) { }
                c.disconnect();
                throw new IllegalStateException("HTTP " + code + " @ " + brief(cur) + extra);
            }
            return c;
        }
        throw new IllegalStateException("重定向过多");
    }

    private byte[] fetch(String url, int limit, String limitMsg) throws Exception {
        HttpURLConnection c = open(url);
        try {
            InputStream in = c.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > limit) throw new IllegalStateException(limitMsg + "（已读 " + mb(total) + " MB）");
                out.write(buf, 0, n);
            }
            in.close();
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    private byte[] fetchPlaylist(String u) throws Exception {
        return fetch(u, MAX_PLAYLIST, "playlist 超过 1MB，该地址可能不是 m3u8 播放列表（疑似 FLV / 视频直链）");
    }

    private byte[] fetchSegment(String u) throws Exception {
        return fetch(u, MAX_SEGMENT, "分片超过 64MB");
    }

    /** 读少量头部判定流类型，避免把整段直播流当 playlist 下载。 */
    private int probe(String url) throws Exception {
        HttpURLConnection c = open(url);
        probeContentType = c.getContentType() == null ? "" : c.getContentType().toLowerCase(Locale.US);
        InputStream in = c.getInputStream();
        byte[] head = new byte[512];
        // 关键修复：网络流的 read(byte[]) 是单次底层读，不保证填满。
        // 实测直播 CDN 分段到达时首次只返回 60 字节，导致后面 detectVideoCodec
        // 看不到第一个 video tag，把 HEVC 流误判成 AVC 而错走 FLV 分支。
        // 必须循环读满 512（直播流连续推送，不会阻塞）。
        int n = 0, rounds = 0;
        while (n < head.length && rounds++ < 64) {
            int r = in.read(head, n, head.length - n);
            if (r < 0) break;
            n += r;
        }
        if (n <= 0) {
            in.close();
            c.disconnect();
            probeHead = "(空响应)";
            return MODE_UNKNOWN;
        }
        String text = new String(head, 0, n, "UTF-8").replace('\ufeff', ' ').trim();
        probeHead = text.length() > 120 ? text.substring(0, 120) : text;
        boolean isFlv = (n >= 3 && head[0] == 0x46 && head[1] == 0x4C && head[2] == 0x56)
                || probeContentType.contains("flv")
                || url.toLowerCase(Locale.US).contains(".flv");
        if (isFlv) {
            byte[] copy = new byte[n];
            System.arraycopy(head, 0, copy, 0, n);
            pendingHead = copy;
            pendingConn = c;
            pendingIn = in;   // 不关闭，交给 recordFlv 继续读
            return MODE_FLV;
        }
        in.close();
        c.disconnect();
        if (text.startsWith("#EXTM3U")) return MODE_HLS;
        if (probeContentType.contains("mpegurl") || probeContentType.contains("m3u8")) return MODE_HLS;
        return MODE_UNKNOWN;
    }

    private void releasePending() {
        try { if (pendingIn != null) pendingIn.close(); } catch (Exception ignored) { }
        try { if (pendingConn != null) pendingConn.disconnect(); } catch (Exception ignored) { }
        pendingIn = null; pendingConn = null; pendingHead = null;
    }

    private static String resolve(String base, String ref) {
        try {
            return new URL(new URL(base), ref).toString();
        } catch (Exception e) {
            if (ref != null && ref.startsWith("http")) return ref;
            return ref;
        }
    }

    // ---------- m3u8 解析 ----------

    private Playlist parse(String text, String base) {
        Playlist p = new Playlist();
        String[] lines = text.split("\\r?\\n");
        Key key = null;
        boolean pendingInf = false;
        double dur = 0;
        Playlist.Variant variant = null;

        for (String raw : lines) {
            String line = raw.trim();
            if (line.length() == 0) continue;
            if (line.startsWith("#EXT-X-TARGETDURATION:")) {
                p.targetDuration = parseInt(line.substring(line.indexOf(':') + 1), 2);
            } else if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                p.mediaSequence = parseInt(line.substring(line.indexOf(':') + 1), 0);
            } else if (line.equals("#EXT-X-ENDLIST")) {
                p.endlist = true;
            } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                p.master = true;
                variant = new Playlist.Variant();
                int bi = line.indexOf("BANDWIDTH=");
                if (bi >= 0) {
                    String s = line.substring(bi + 10).replaceAll("[^0-9].*$", "");
                    variant.bandwidth = parseLong(s, 0);
                }
            } else if (line.startsWith("#EXT-X-KEY:")) {
                if (line.contains("METHOD=NONE")) {
                    key = null;
                } else {
                    Key k = new Key();
                    k.uri = attr(line, "URI");
                    if (k.uri != null) k.uri = resolve(base, k.uri);
                    k.iv = attr(line, "IV");
                    key = k;
                }
            } else if (line.startsWith("#EXTINF:")) {
                String d = line.substring(8).replaceAll("[^0-9.].*$", "");
                dur = parseDouble(d, 0);
                pendingInf = true;
            } else if (line.startsWith("#")) {
                continue;
            } else {
                String u = resolve(base, line);
                if (p.master) {
                    if (variant != null && variant.uri == null) {
                        variant.uri = u;
                        p.variants.add(variant);
                        variant = null;
                    }
                } else if (pendingInf) {
                    Seg s = new Seg();
                    s.uri = u;
                    s.duration = dur;
                    s.key = key;
                    p.segments.add(s);
                    pendingInf = false;
                }
            }
        }
        for (int i = 0; i < p.segments.size(); i++) {
            p.segments.get(i).absSeq = (long) p.mediaSequence + i;
        }
        return p;
    }

    private static String attr(String line, String name) {
        int i = line.indexOf(name + "=");
        if (i < 0) return null;
        String s = line.substring(i + name.length() + 1).trim();
        if (s.startsWith("\"")) {
            int e = s.indexOf('"', 1);
            return e > 0 ? s.substring(1, e) : null;
        }
        return s.replaceAll("[,\\s].*$", "");
    }

    private static int parseInt(String s, int d) { try { return Integer.parseInt(s.trim()); } catch (Exception e) { return d; } }
    private static long parseLong(String s, long d) { try { return Long.parseLong(s.trim()); } catch (Exception e) { return d; } }
    private static double parseDouble(String s, double d) { try { return Double.parseDouble(s.trim()); } catch (Exception e) { return d; } }

    private static byte[] hex(String s) {
        if (s == null) return null;
        if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        while (s.length() < 32) s = "0" + s;
        try {
            byte[] b = new byte[16];
            for (int i = 0; i < 16; i++) b[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
            return b;
        } catch (Exception e) { return null; }
    }

    private static byte[] seqIv(long seq) {
        byte[] b = new byte[16];
        for (int i = 15; i >= 0 && seq != 0; i--) { b[i] = (byte) (seq & 0xff); seq >>>= 8; }
        return b;
    }

    private byte[] decrypt(byte[] data, Key key, long absSeq) throws Exception {
        if (key == null || key.uri == null) return data;
        byte[] k = keyCache.get(key.uri);
        if (k == null) {
            k = fetch(key.uri, MAX_KEY, "密钥文件超过 64KB");
            if (k.length != 16) throw new IllegalStateException("AES 密钥长度应为 16，实际 " + k.length);
            keyCache.put(key.uri, k);
        }
        byte[] iv = hex(key.iv);
        if (iv == null) iv = seqIv(absSeq);
        if (data.length % 16 != 0) throw new IllegalStateException("加密分片长度非 16 倍数");
        Cipher c = Cipher.getInstance("AES/CBC/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(k, "AES"), new IvParameterSpec(iv));
        return c.doFinal(data);
    }

    // ---------- 落盘 ----------

    private File dir() {
        File d = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_MOVIES), "抖音直播");
        if (!d.exists() && !d.mkdirs()) throw new IllegalStateException("无法创建保存目录");
        return d;
    }

    /**
     * 非 video/audio 的 mime（如 application/vnd.apple.mpegurl）不能插进 Video.Media，
     * 否则 MediaStore 会拒绝并返回 null / 抛异常，导致 m3u8 写不出、目录看起来没生成。
     */
    private Uri insert(String name, String mime) {
        Uri collection;
        if (mime.startsWith("video/") || mime.startsWith("audio/")) {
            collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        } else if (Build.VERSION.SDK_INT >= 29) {
            collection = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL);
        } else {
            collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        }
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Video.Media.DISPLAY_NAME, name);
        cv.put(MediaStore.Video.Media.MIME_TYPE, mime);
        cv.put(MediaStore.Video.Media.RELATIVE_PATH, relPath);
        cv.put(MediaStore.Video.Media.IS_PENDING, 1);
        return ctx.getContentResolver().insert(collection, cv);
    }

    private void publish(Uri uri) {
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Video.Media.IS_PENDING, 0);
        ctx.getContentResolver().update(uri, cv, null, null);
    }

    /** 输出文件句柄：流 + 可随机写的定位信息（供结束时回填 FLV 元数据）。 */
    private static class Output {
        OutputStream os;
        Uri uri;        // MediaStore 的 content Uri
        File file;      // SDK<29 的普通文件
    }

    private Output openOutput(String name, String mime) throws Exception {
        Output o = new Output();
        if (Build.VERSION.SDK_INT >= 29) {
            o.uri = insert(name, mime);
            if (o.uri == null) throw new IllegalStateException("MediaStore 无法创建 " + name + "（mime=" + mime + "）");
            o.os = ctx.getContentResolver().openOutputStream(o.uri, "w");
        } else {
            o.file = new File(dir(), name);
            o.os = new FileOutputStream(o.file);
        }
        if (o.os == null) throw new IllegalStateException("无法写入 " + name);
        return o;
    }

    private void publish(Output o) {
        if (o != null && o.uri != null && o.file == null && Build.VERSION.SDK_INT >= 29) {
            publish(o.uri);
        }
    }

    /** 在输出的绝对偏移 off 原地写 8 字节大端 double，不改变文件长度。 */
    private void patchDouble(Output o, long off, double v) throws Exception {
        if (o == null || off < 0) return;
        byte[] b = FlvRewriter.doubleBe(v);
        if (o.file != null) {
            java.io.RandomAccessFile rf = new java.io.RandomAccessFile(o.file, "rw");
            try { rf.seek(off); rf.write(b); } finally { rf.close(); }
        } else if (o.uri != null && Build.VERSION.SDK_INT >= 21) {
            android.os.ParcelFileDescriptor pfd =
                    ctx.getContentResolver().openFileDescriptor(o.uri, "rw");
            if (pfd == null) throw new IllegalStateException("无法以 rw 打开输出文件");
            try {
                android.system.Os.lseek(pfd.getFileDescriptor(), off,
                        android.system.OsConstants.SEEK_SET);
                FileOutputStream fo = new FileOutputStream(pfd.getFileDescriptor());
                try { fo.write(b); fo.flush(); } finally { fo.close(); }
            } finally {
                pfd.close();
            }
        }
    }

    private String writeSegment(String name, byte[] data) throws Exception {
        Output o = openOutput(name, "video/mp2t");
        try { o.os.write(data); o.os.flush(); } finally { o.os.close(); }
        publish(o);
        return name;
    }

    private void writePlaylist(boolean finalized) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("#EXTM3U\n#EXT-X-VERSION:3\n");
        sb.append("#EXT-X-TARGETDURATION:").append(Math.max(1, targetDuration)).append('\n');
        sb.append("#EXT-X-MEDIA-SEQUENCE:0\n");
        for (Seg s : written) {
            sb.append("#EXTINF:").append(String.format(Locale.US, "%.3f", s.duration)).append(",\n");
            sb.append(s.localName).append('\n');
        }
        if (finalized) sb.append("#EXT-X-ENDLIST\n");
        byte[] body = sb.toString().getBytes("UTF-8");

        String name = playlistName();
        if (Build.VERSION.SDK_INT >= 29) {
            // 一直复用同一个 Uri 全量覆写；"w" 在多数 provider 上可用
            if (playlistUri == null) {
                playlistUri = insert(name, "application/vnd.apple.mpegurl");
                if (playlistUri == null) throw new IllegalStateException("MediaStore 无法创建 m3u8");
            }
            OutputStream os = ctx.getContentResolver().openOutputStream(playlistUri, "w");
            if (os == null) throw new IllegalStateException("无法写入 m3u8");
            try { os.write(body); os.flush(); } finally { os.close(); }
            if (finalized) publish(playlistUri);
        } else {
            FileOutputStream os = new FileOutputStream(new File(dir(), name));
            try { os.write(body); } finally { os.close(); }
        }
    }

    /** 从探测到的头部里找第一个 video tag，读 CodecID（7=AVC，12=HEVC）。 */
    private int detectVideoCodec(byte[] head) {
        if (head == null) return 7;
        try {
            int off = ((head[5] & 0xff) << 24) | ((head[6] & 0xff) << 16)
                    | ((head[7] & 0xff) << 8) | (head[8] & 0xff);
            int p = off + 4;   // 跳过 FLV header 与 PrevTagSize0
            for (int guard = 0; guard < 32 && p + 11 <= head.length; guard++) {
                int type = head[p] & 0xff;
                int sz = ((head[p + 1] & 0xff) << 16) | ((head[p + 2] & 0xff) << 8)
                        | (head[p + 3] & 0xff);
                if (type == 9 && p + 11 < head.length) return head[p + 11] & 0x0f;
                p += 11 + sz + 4;
            }
        } catch (Exception ignored) { }
        return -1;
    }

    /**
     * 兜底：若探测头内仍找不到 video tag（script tag 异常大、前面 tag 很多），
     * 继续从 pendingIn 追加读取直到能判定 codec。读到的字节全部并入 pendingHead，
     * 录制时由 SequenceInputStream 完整回放，不丢任何数据。
     */
    private int ensureCodec() {
        int codec = detectVideoCodec(pendingHead);
        int guard = 0;
        while (codec < 0 && pendingIn != null && guard++ < 16) {
            try {
                byte[] more = new byte[4096];
                int n = pendingIn.read(more);
                if (n <= 0) break;
                byte[] merged = new byte[(pendingHead == null ? 0 : pendingHead.length) + n];
                if (pendingHead != null) System.arraycopy(pendingHead, 0, merged, 0, pendingHead.length);
                System.arraycopy(more, 0, merged, merged.length - n, n);
                pendingHead = merged;
                codec = detectVideoCodec(pendingHead);
            } catch (Exception e) {
                break;
            }
        }
        return codec;
    }

    // ---------- 主流程 ----------

    public void run() {
        try {
            status("正在探测地址类型：" + brief(playlistUrl));
            int mode;
            try {
                mode = probe(playlistUrl);
            } catch (Exception e) {
                releasePending();
                status("连接失败：" + e.getMessage());
                return;
            }

            if (mode == MODE_FLV) {
                int codec = ensureCodec();
                status("视频编码探测：CodecID=" + codec + "（7=AVC/H.264，12=HEVC/H.265）");
                if (codec == 12) {
                    status("检测到 HEVC/H.265 原画流（enhanced-FLV CodecID=12），改封装为标准 MP4");
                    recordHevcMp4(playlistUrl);
                } else {
                    if (codec < 0) status("未在探测数据中定位 video tag，按 AVC 尝试（将运行时复核）");
                    recordFlv(playlistUrl);
                }
                return;
            }
            releasePending();
            if (mode == MODE_UNKNOWN) {
                // 内容不像 m3u8：给出可诊断的信息，不再把整段流当 playlist 下载
                status("返回内容不是 m3u8 播放列表（Content-Type=" + probeContentType +
                        "，开头：" + probeHead + "）。请填入 .m3u8 地址；若解析站给的是 .flv 地址，本版可直接录制 FLV。");
                return;
            }
            recordHls(playlistUrl);
        } catch (Throwable t) {
            status("录制线程异常结束（" + t.getClass().getSimpleName() + "）：" + t.getMessage());
        }
    }

    // ---------- HLS 录制 ----------

    private void recordHls(String url) {
        String plUrl = url;
        boolean endedByPlaylist = false;
        try {
            // 先落一份空 m3u8，确保文件立刻可见，后续失败也留有产物
            try {
                writePlaylist(false);
                status("已创建文件：" + relPath + "/" + playlistName());
            } catch (Exception e) {
                status("创建目录/初始 m3u8 失败：" + e.getMessage());
            }

            status("正在获取 playlist：" + brief(plUrl));
            Playlist first = parse(new String(fetchPlaylist(plUrl), "UTF-8"), plUrl);
            if (first.master) {
                Playlist.Variant best = null;
                for (Playlist.Variant v : first.variants) {
                    if (best == null || v.bandwidth > best.bandwidth) best = v;
                }
                if (best == null || best.uri == null) throw new IllegalStateException("master 无可用清晰度");
                plUrl = best.uri;
                status("已选清晰度 BANDWIDTH=" + best.bandwidth + "，正在读取分片列表");
            }
            if (first.segments.isEmpty() && !first.master) {
                status("playlist 已读取，但当前没有分片（可能未开播或地址已过期）");
            }
            status("HLS 录制中 · 保存到 " + relPath);

            while (running) {
                Playlist pl;
                try {
                    pl = parse(new String(fetchPlaylist(plUrl), "UTF-8"), plUrl);
                    errors = 0;
                } catch (Exception e) {
                    errors++;
                    status("刷新 playlist 失败(" + errors + "/10)：" + e.getMessage());
                    if (errors > 10) break;
                    sleep(1000);
                    continue;
                }
                targetDuration = pl.targetDuration > 0 ? pl.targetDuration : 2;
                int added = 0;
                for (Seg s : pl.segments) {
                    if (!running) break;
                    String sig = pl.mediaSequence > 0 ? s.uri + "#" + s.absSeq : s.uri;
                    if (seen.contains(sig)) continue;
                    seen.add(sig);
                    try {
                        byte[] data = decrypt(fetchSegment(s.uri), s.key, s.absSeq);
                        s.localName = writeSegment(
                                stem + String.format(Locale.US, "_seg%05d.ts", written.size()), data);
                        written.add(s);
                        totalBytes += data.length;
                        added++;
                        segFailures = 0;
                    } catch (Exception e) {
                        segFailures++;
                        status("分片失败(" + segFailures + ")：" + e.getMessage());
                        if (segFailures >= 8) {
                            status("连续分片失败，停止录制，请检查地址/请求头/保存目录");
                            running = false;
                        }
                    }
                }
                if (added > 0) {
                    try { writePlaylist(false); }
                    catch (Exception e) { status("写入 m3u8 失败：" + e.getMessage()); }
                    status("已录制 " + written.size() + " 分片 / " + mb(totalBytes) + " MB" +
                            (keyCache.isEmpty() ? "" : "（AES-128 已解密）"));
                    lastBeat = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - lastBeat > 10000) {
                    status("监听中 · 窗口 " + pl.segments.size() + " 分片 / 已录 " + written.size());
                    lastBeat = System.currentTimeMillis();
                }
                if (pl.endlist) { endedByPlaylist = true; break; }
                sleep(Math.max(300L, targetDuration * 500L));
            }
            try { writePlaylist(true); }
            catch (Exception e) { status("封口 m3u8 失败：" + e.getMessage()); }
            status("已保存：" + relPath + "/" + playlistName() + "（" + written.size() + " 分片" +
                    (endedByPlaylist ? "，直播已结束" : "，已停止") + "）");
        } catch (Exception e) {
            try { writePlaylist(true); } catch (Exception ignored) { }
            status("HLS 录制结束（" + e.getClass().getSimpleName() + "）：" + e.getMessage() +
                    " | 已录 " + written.size() + " 分片");
        }
    }

    // ---------- HEVC 原画流 → 标准 MP4 ----------

    /**
     * 抖音「原画」档常是 enhanced-RTMP 的 HEVC(CodecID=12) 塞进 FLV 容器。
     * 标准 FLV 播放器不认 CodecID=12，会把视频流整个丢掉 → 黑屏但进度条在读。
     * 这里不重编码，只把 HEVC NALU 与 AAC 帧重新装进 MP4(hvc1/mp4a)。
     */
    private void recordHevcMp4(String url) {
        final String name = mp4Name();
        Output out = null;
        Mp4Muxer.Recorder mx = null;
        int retries = 0;
        long beat = System.currentTimeMillis();
        long wallStart = System.currentTimeMillis();
        boolean accepting = false;
        boolean sawVideoSeq = false;
        boolean sawAudioSeq = false;
        long lastVideoSrc = -1;
        String gateAlarm = "";

        try {
            out = openOutput(name, "video/mp4");
            mx = new Mp4Muxer.Recorder(out.os);   // 录制期直接写最终文件，停止只追加 moov
            status("HEVC 录制中 · 转封装为 MP4 " + relPath + "/" + name);
            while (running) {
                HttpURLConnection c = null;
                InputStream in = null;
                try {
                    if (pendingIn != null) {
                        c = pendingConn;
                        final byte[] ph = pendingHead == null ? new byte[0] : pendingHead;
                        in = new java.io.SequenceInputStream(
                                new java.io.ByteArrayInputStream(ph), pendingIn);
                        pendingIn = null; pendingConn = null; pendingHead = null;
                    } else {
                        c = open(url);
                        in = c.getInputStream();
                    }
                    // 跳过源流的 FLV header + PrevTagSize0（MP4 有自己的头）
                    if (readFully(in, 9) == null || readFully(in, 4) == null) {
                        throw new IllegalStateException("FLV 头部未读完整");
                    }

                    while (running) {
                        byte[] h = readFully(in, 11);
                        if (h == null) break;
                        int sz = ((h[1] & 0xff) << 16) | ((h[2] & 0xff) << 8) | (h[3] & 0xff);
                        if (sz > 16 * 1024 * 1024) throw new IllegalStateException("FLV tag 异常大小 " + sz);
                        byte[] data = readFully(in, sz);
                        if (data == null) break;
                        if (readFully(in, 4) == null) break;
                        int type = h[0] & 0xff;
                        long src = ((long) (h[4] & 0xff)) | ((long) (h[5] & 0xff) << 8)
                                | ((long) (h[6] & 0xff) << 16) | ((long) (h[7] & 0xff) << 24);

                        if (type == 9 && data.length > 5) {
                            int codec = data[0] & 0x0f;
                            int frameType = (data[0] >> 4) & 0x0f;
                            int pkt = data[1] & 0xff;
                            if (codec != 12) continue;      // 码率切换混入 AVC 时跳过
                            if (pkt == 0) {
                                mx.setVideoConfig(Arrays.copyOfRange(data, 5, data.length), 0, 0);
                                sawVideoSeq = true;
                                continue;
                            }
                            if (pkt != 1) continue;
                            long delta = 40;
                            if (lastVideoSrc >= 0) {
                                long d = src - lastVideoSrc;
                                if (d > 0 && d <= 1000) delta = d;
                            }
                            lastVideoSrc = src;
                            boolean sync = frameType == 1;
                            if (!accepting) {
                                if (sawVideoSeq && sync) {
                                    accepting = true;
                                    status("已收到 HEVC 序列头(hvcC) + 首个 IDR，开始写入 MP4");
                                } else {
                                    continue;   // 丢弃 IDR 之前无法独立解码的帧
                                }
                            }
                            mx.addVideo(Arrays.copyOfRange(data, 5, data.length), delta, sync);
                        } else if (type == 8 && data.length > 2) {
                            int pkt = data[1] & 0xff;
                            if (pkt == 0) {
                                mx.setAudioConfig(Arrays.copyOfRange(data, 2, data.length));
                                sawAudioSeq = true;
                            } else if (pkt == 1 && accepting) {
                                mx.addAudio(Arrays.copyOfRange(data, 2, data.length));
                            }
                        }
                        if (System.currentTimeMillis() - beat > 4000) {
                            status("已录 " + mx.videoFrames() + " 视频帧 / " + mx.audioFrames() +
                                    " 音频帧 / " + (System.currentTimeMillis() - wallStart) / 1000 + "s");
                            beat = System.currentTimeMillis();
                        }
                    }
                    retries = 0;
                    if (!running) break;
                    status("连接中断，3 秒后重连（已录 " + mx.videoFrames() + " 帧）");
                } catch (Exception e) {
                    retries++;
                    status("读取失败(" + retries + "/6)：" + e.getMessage() +
                            " | 已录 " + (mx == null ? 0 : mx.videoFrames()) + " 帧");
                    if (retries > 5) break;
                } finally {
                    try { if (in != null) in.close(); } catch (Exception ignored) { }
                    try { if (c != null) c.disconnect(); } catch (Exception ignored) { }
                }
                sleep(3000);
            }

            if (!accepting) {
                gateAlarm = " / 警告：未收到 HEVC 序列头或 IDR，文件可能不可播";
            }
            mx.finish();
            out.os = null;
            publish(out);
            long trimmed = Mp4Muxer.trimmedAudioMs();
            String trimInfo = trimmed > 0
                    ? " / 已对齐音视频时长，裁掉尾部 " + String.format(Locale.US, "%.1f", trimmed / 1000.0)
                      + "s 纯音频" : "";
            status("已保存：" + relPath + "/" + name + "（" + mx.videoFrames() + " 视频帧 / " +
                    mx.audioFrames() + " 音频帧 / 时长 " +
                    (System.currentTimeMillis() - wallStart) / 1000 + "s / HEVC→MP4 转封装" +
                    trimInfo + gateAlarm + "）");
        } catch (Exception e) {
            status("MP4 录制结束（" + e.getClass().getSimpleName() + "）：" + e.getMessage());
            if (out != null && out.os != null) { try { out.os.close(); } catch (Exception ignored) { } }
            if (mx != null) mx.abort();
            if (out != null) {
                // 直接写最终文件后，异常会留下「有 mdat 无 moov」的半成品；
                // 不再 publish，而是删掉该条目，避免目录里残留不可播文件
                try {
                    if (out.uri != null && Build.VERSION.SDK_INT >= 29) {
                        ctx.getContentResolver().delete(out.uri, null, null);
                    } else if (out.file != null) {
                        out.file.delete();
                    }
                } catch (Exception ignored) { }
            }
        } finally {
            releasePending();
        }
    }

    // ---------- FLV 录制 ----------

    private void recordFlv(String url) {
        final String name = flvName();
        Output out = null;
        FlvRewriter rw = null;
        int retries = 0;
        long beat = System.currentTimeMillis();
        long wallStart = System.currentTimeMillis();
        boolean headerWritten = false;

        // 「黑屏但进度条在读」的根因：从直播中途接入，开头一段不是 IDR，
        // 且 CDN 可能未下发 AVC 序列头(SPS/PPS)。解码器没有参考帧与编码参数，
        // 只能按时间轴空跑。因此缓冲到「AVC 序列头 + 首个 IDR」才开始写文件。
        boolean accepting = false;
        boolean sawVideoSeq = false;
        boolean gateWarned = false;
        String gateAlarm = "";
        final ArrayList<byte[]> gateHeaders = new ArrayList<byte[]>();
        final ArrayList<byte[]> gateDatas = new ArrayList<byte[]>();
        final long gateStart = System.currentTimeMillis();

        try {
            out = openOutput(name, "video/x-flv");
            rw = new FlvRewriter(out.os);
            status("FLV 录制中 · 按 tag 规范化写入 " + relPath + "/" + name);
            while (running) {
                HttpURLConnection c = null;
                InputStream in = null;
                try {
                    if (pendingIn != null) {
                        c = pendingConn;
                        final byte[] ph = pendingHead == null ? new byte[0] : pendingHead;
                        in = new java.io.SequenceInputStream(
                                new java.io.ByteArrayInputStream(ph), pendingIn);
                        pendingIn = null;
                        pendingConn = null;
                        pendingHead = null;
                    } else {
                        c = open(url);
                        in = c.getInputStream();
                    }

                    // 每个连接的开头都是 FLV header(9) + PrevTagSize0(4)
                    byte[] flvHeader = readFully(in, 9);
                    byte[] prev0 = readFully(in, 4);
                    if (flvHeader == null || prev0 == null) {
                        throw new IllegalStateException("FLV 头部未读完整");
                    }
                    if (!headerWritten) {
                        rw.write(flvHeader);
                        rw.write(prev0);
                        rw.injectMetadata();   // 自带一份可回填的 onMetaData
                        headerWritten = true;
                        status("FLV 头与元数据已建立，正在等 AVC 序列头 + 首个 IDR 关键帧");
                    }

                    // 严格按 tag 边界写入，停止时不会留下半个 tag
                    while (running) {
                        byte[] h = readFully(in, 11);
                        if (h == null) break;
                        int sz = ((h[1] & 0xff) << 16) | ((h[2] & 0xff) << 8) | (h[3] & 0xff);
                        if (sz > 16 * 1024 * 1024) throw new IllegalStateException("FLV tag 异常大小 " + sz);
                        byte[] data = readFully(in, sz);
                        if (data == null) break;
                        if (readFully(in, 4) == null) break;   // PrevTagSize
                        int type = h[0] & 0xff;
                        if (type == 18 || (type != 8 && type != 9)) continue;
                        // 运行时复核：探测阶段万一仍未识别出 HEVC，宁可停止也不产出黑屏 FLV
                        if (type == 9 && data.length > 0 && (data[0] & 0x0f) == 12) {
                            throw new IllegalStateException(
                                    "运行时检测到 HEVC(CodecID=12) 却走的是 FLV 分支，已停止写入以防黑屏文件；请升级到最新版重试");
                        }

                        if (!accepting) {
                            boolean vSeq = type == 9 && data.length > 1 && (data[1] & 0xff) == 0;
                            boolean aSeq = type == 8 && data.length > 1 && (data[1] & 0xff) == 0;
                            // AVC 序列头自身 FrameType=1，必须排除，否则会被误判成 IDR
                            boolean idr = type == 9 && data.length > 1
                                    && (data[1] & 0xff) != 0
                                    && ((data[0] >> 4) & 0x0f) == 1;
                            if (vSeq) {
                                sawVideoSeq = true;
                                gateHeaders.add(h); gateDatas.add(data);
                            } else if (aSeq) {
                                gateHeaders.add(h); gateDatas.add(data);
                            }
                            boolean timeout = System.currentTimeMillis() - gateStart > 12000;
                            if ((sawVideoSeq && idr) || timeout) {
                                if (timeout && !sawVideoSeq) {
                                    gateWarned = true;
                                    gateAlarm = " / 警告：源未下发 AVC 序列头(SPS/PPS)，很可能黑屏，建议改用同一直播间的 m3u8 地址";
                                    status("等待 AVC 序列头/IDR 超时，未收到 SPS/PPS；进入尽力模式，产物可能无法解码");
                                } else if (timeout) {
                                    gateWarned = true;
                                    gateAlarm = " / 警告：未等到 IDR 关键帧，开头可能无法解码";
                                    status("等待 IDR 超时，进入尽力模式");
                                }
                                accepting = true;
                                // 先把缓存的序列头写出，保证解码器拿得到编码参数
                                for (int i = 0; i < gateHeaders.size(); i++) {
                                    byte[] hh = gateHeaders.get(i), dd = gateDatas.get(i);
                                    rw.tag(hh, dd);
                                    rw.write(FlvRewriter.int32be(11 + dd.length));
                                }
                                gateHeaders.clear(); gateDatas.clear();
                                if (!gateWarned) {
                                    status("已收到 AVC 序列头 + 首个 IDR，开始写入可独立解码的帧");
                                }
                                rw.tag(h, data);
                                rw.write(FlvRewriter.int32be(11 + sz));
                            }
                            // 未准入前，IDR 之前的 P/B 帧直接丢弃（它们没有参考帧）
                        } else {
                            rw.tag(h, data);                    // 增量重建 timestamp
                            rw.write(FlvRewriter.int32be(11 + sz));
                        }
                        if (System.currentTimeMillis() - beat > 4000) {
                            rw.flush();
                            status("已录 " + rw.tagCount() + " tag / " + mb(rw.position()) +
                                    " MB / 时长 " + String.format(Locale.US, "%.1f", rw.durationSeconds()) + "s");
                            beat = System.currentTimeMillis();
                        }
                    }
                    retries = 0;
                    if (!running) break;
                    status("FLV 连接中断，3 秒后重连（已写 " + mb(rw.position()) + " MB）");
                } catch (Exception e) {
                    retries++;
                    status("FLV 读取失败(" + retries + "/6)：" + e.getMessage() +
                            " | 已写 " + mb(rw == null ? 0 : rw.position()) + " MB");
                    if (retries > 5) break;
                } finally {
                    try { if (in != null) in.close(); } catch (Exception ignored) { }
                    try { if (c != null) c.disconnect(); } catch (Exception ignored) { }
                }
                sleep(3000);
            }

            rw.flush();
            try { out.os.close(); } catch (Exception ignored) { }
            out.os = null;

            // 回填元数据：duration / filesize 都是 8 字节 double，原地写不改文件长度
            double wallDur = (System.currentTimeMillis() - wallStart) / 1000.0;
            double rebuilt = rw.durationSeconds();
            double dur = rebuilt;
            String calib = "";
            // 源流时基异常时（如用 90kHz 而非毫秒），重建时间轴会整体偏离，用墙钟时长校准元数据
            if (dur <= 0.05 || (wallDur > 1 && (dur > wallDur * 2 || dur < wallDur / 2))) {
                dur = wallDur;
                calib = " / 时长已按录制墙钟校准";
            }
            String patch;
            try {
                patchDouble(out, rw.durationSlot(), dur);
                patchDouble(out, rw.filesizeSlot(), (double) rw.position());
                patch = "元数据已回填";
            } catch (Exception e) {
                patch = "元数据回填失败：" + e.getMessage() + "（timestamp 已重建，多数播放器仍可播）";
            }
            String seqWarn = "";
            if (rw.videoSeqCount() == 0) {
                seqWarn = " / 警告：未收到 AVC 序列头(SPS/PPS)，播放器可能无法解码，建议用 VLC 试播或从开播前接入";
            }
            if (rw.tagCount() == 0) {
                seqWarn = " / 未写入任何音视频帧，文件不可播放；请换 m3u8 档位或在开播前接入";
            }
            publish(out);
            status("已保存：" + relPath + "/" + name + "（" + mb(rw.position()) + " MB / " +
                    rw.tagCount() + " tag / " + rw.keyframeCount() + " 关键帧 / 时长 " +
                    String.format(Locale.US, "%.1f", dur) + "s / " + patch + calib + seqWarn + gateAlarm + "）");
        } catch (Exception e) {
            status("FLV 录制结束（" + e.getClass().getSimpleName() + "）：" + e.getMessage() +
                    " | 已写 " + mb(rw == null ? 0 : rw.position()) + " MB");
            if (out != null) {
                if (out.os != null) { try { out.os.flush(); out.os.close(); } catch (Exception ignored) { } }
                try {
                    if (rw != null) {
                        double dur = rw.durationSeconds();
                        patchDouble(out, rw.durationSlot(), dur);
                        patchDouble(out, rw.filesizeSlot(), (double) rw.position());
                    }
                } catch (Exception ignored) { }
                try { publish(out); } catch (Exception ignored) { }
            }
        } finally {
            releasePending();
        }
    }

    /** 精确读满 len 字节；停止录制或流结束时返回 null（丢弃不完整片段）。 */
    private byte[] readFully(InputStream in, int len) throws Exception {
        byte[] b = new byte[len];
        int off = 0;
        while (off < len && running) {
            int n = in.read(b, off, len - off);
            if (n < 0) return null;
            off += n;
        }
        return off == len ? b : null;
    }

    private void sleep(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (running && System.currentTimeMillis() < end) {
            try { Thread.sleep(Math.min(200L, Math.max(1L, end - System.currentTimeMillis()))); }
            catch (InterruptedException e) { return; }
        }
    }
}
