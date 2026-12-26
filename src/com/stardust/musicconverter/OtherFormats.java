package com.stardust.musicconverter;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Extra encrypted containers, ported from unlock-music's decoding principles.
 * Everything is streaming and 100% offline: no native code, no third-party deps.
 *
 * Supported in addition to NCM (see {@link NcmCore}):
 *   kwm       酷我     文件内 8 字节密钥 → 32 字节掩码，按 0x20 循环异或
 *   xm        虾米     从 dataOffset 起逐字节 (b - key) ^ 0xFF
 *   mg3d      咪咕     在前 0x280 字节里搜索 32 字节十六进制密钥，逐字节相减
 *   uc        网易缓存 全文件 ^ 0xA3
 *   tm2/tm6   QQ iOS   还原被抹掉的前 8 字节 ftyp 头
 *   tm0/tm3   QQ iOS   本身即明文 MP3，直接透传
 *
 * kwm / uc / tm* all reduce to "skip header + XOR with a 256-byte keystream", so they
 * reuse NcmCore.convertFrom untouched; xm and mg3d need their own streaming loop.
 * QMC(v2) and KGM(v2) are intentionally absent: they depend on large key/mapping tables
 * that only exist inside unlock-music's wasm modules.
 */
final class OtherFormats {

    static final String C_NCM = "ncm", C_KWM = "kwm", C_XM = "xm", C_MG3D = "mg3d",
            C_UC = "uc", C_TM = "tm", C_RAW = "raw";

    private static final Set<String> EXTS = new HashSet<>(Arrays.asList(
            "ncm", "kwm", "xm", "mg3d", "uc", "tm0", "tm2", "tm3", "tm6"));

    private static final byte[] KWM_MAGIC = "yeelion-kuwo-tme".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] KWM_MAGIC2 = {
            'y', 'e', 'e', 'l', 'i', 'o', 'n', '-', 'k', 'u', 'w', 'o', 0, 0, 0, 0};
    private static final String KWM_PRESET = "MoOtOiTvINGwd2E6n0E1i7L5t2IoOoNk";
    private static final byte[] XM_MAGIC = "ifmt".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] TM_HEADER = {0, 0, 0, 0x20, 'f', 't', 'y', 'p'};
    private static final int HEAD_LEN = 0x480;

    private OtherFormats() {}

    // ---------------- candidate & sniffing ----------------

    static boolean isCandidateName(String name) {
        String ext = extOf(name);
        return !ext.isEmpty() && EXTS.contains(ext);
    }

    /** True when a renamed file still carries a magic we can decode (deep sniff). */
    static boolean magicMatches(byte[] head) {
        if (head == null || head.length < 16) return false;
        if (startsWith(head, NcmCore.MAGIC)) return true;
        if (startsWith(head, KWM_MAGIC) || startsWith(head, KWM_MAGIC2)) return true;
        return startsWith(head, XM_MAGIC) && isXmGuard(head);
    }

    /** Mirrors unlock-music's SniffAudioExt. */
    static String sniffAudioExt(byte[] d, String fallback) {
        if (d == null || d.length < 4) return fallback;
        if (startsWith(d, new byte[]{'I', 'D', '3'})) return "mp3";
        if (startsWith(d, new byte[]{'f', 'L', 'a', 'C'})) return "flac";
        if (startsWith(d, new byte[]{'O', 'g', 'g', 'S'})) return "ogg";
        if (d.length >= 8 && d[4] == 'f' && d[5] == 't' && d[6] == 'y' && d[7] == 'p') return "m4a";
        if (startsWith(d, new byte[]{'R', 'I', 'F', 'F'})) return "wav";
        if (startsWith(d, new byte[]{0x30, 0x26, (byte) 0xB2, 0x75, (byte) 0x8E, 0x66,
                (byte) 0xCF, 0x11, (byte) 0xA6, (byte) 0xD9, 0x00, (byte) 0xAA, 0x00, 0x62,
                (byte) 0xCE, 0x6C})) return "wma";
        if (startsWith(d, new byte[]{'F', 'R', 'M', '8'})) return "dff";
        if ((d[0] & 0xFF) == 0xFF) {
            int b1 = d[1] & 0xFF;
            // ADTS AAC first: 0xFF 0xF1 (MPEG-4) / 0xFF 0xF9 (MPEG-2).
            if (b1 == 0xF1 || b1 == 0xF9) return "aac";
            // Otherwise a bare MPEG audio frame sync (0xFF 0xEx..0xFF) means MP3.
            if ((b1 & 0xE0) == 0xE0) return "mp3";
        }
        return fallback;
    }

    // ---------------- inspection ----------------

    /** Dispatch by container; NCM is handed back to NcmCore unchanged. */
    static NcmCore.Track inspectAny(FileChannel ch, String fallbackName) throws Exception {
        long len = ch.size();
        if (len < 32) throw new Exception("文件过小，不是受支持的加密音频");
        ch.position(0);
        byte[] head = NcmCore.readExact(ch, (int) Math.min(len, HEAD_LEN));
        if (startsWith(head, NcmCore.MAGIC)) return NcmCore.inspect(ch, fallbackName);

        NcmCore.Track t = new NcmCore.Track();
        t.fallbackName = fallbackName == null ? "" : fallbackName;
        if (startsWith(head, KWM_MAGIC) || startsWith(head, KWM_MAGIC2)) {
            inspectKwm(head, len, t);
        } else if (startsWith(head, XM_MAGIC) && isXmGuard(head)) {
            inspectXm(head, len, t);
        } else {
            String ext = extOf(fallbackName);
            if ("mg3d".equals(ext)) inspectMg3d(head, len, t);
            else if ("uc".equals(ext)) inspectUc(head, len, t);
            else if ("tm2".equals(ext) || "tm6".equals(ext)) inspectTm(head, len, t);
            else if ("tm0".equals(ext) || "tm3".equals(ext)) inspectRaw(head, len, t);
            else if ("ncm".equals(ext)) throw new Exception("不是有效的 NCM 文件（文件头不匹配）");
            else if ("kwm".equals(ext)) throw new Exception("KWM 文件头已损坏（缺少 yeelion-kuwo 标识）");
            else if ("xm".equals(ext)) throw new Exception("XM 文件头已损坏（缺少 ifmt / 0xFEFEFEFE 校验）");
            else throw new Exception("不是受支持的加密音频格式（识别到 ."
                    + (ext.isEmpty() ? "未知" : ext) + "）");
        }
        inferFromFilename(t, fallbackName);
        t.preserveTags = true;
        t.warnings.add("由 " + t.container.toUpperCase(Locale.ROOT)
                + " 容器还原 · 保留音频自带标签（文件名仅用于命名）");
        return t;
    }

    private static void inspectKwm(byte[] head, long len, NcmCore.Track t) throws Exception {
        if (head.length < 0x20 || len <= 0x400) throw new Exception("KWM 头部不完整");
        byte[] mask32 = kwmMask(Arrays.copyOfRange(head, 0x18, 0x20));
        byte[] mask = new byte[256];
        for (int i = 0; i < 256; i++) mask[i] = mask32[i & 31];
        t.container = C_KWM;
        t.mask = mask;
        t.audioStart = 0x400;
        t.audioSize = len - 0x400;
        if (t.audioSize < 16) throw new Exception("KWM 音频区为空");
        t.format = sniffAudioExt(xorProbe(head, 0x400, 64, mask), "mp3");
    }

    /** 8-byte little-endian file key → 32-byte mask (PreDefinedKey ^ padded decimal key). */
    private static byte[] kwmMask(byte[] keyBytes) {
        long v = 0;
        for (int i = 7; i >= 0; i--) v = (v << 8) | (keyBytes[i] & 0xFFL);
        String keyStr = Long.toUnsignedString(v);
        StringBuilder sb = new StringBuilder(keyStr);
        while (sb.length() < 32) sb.append(keyStr);   // padEnd(32, keyStr)
        if (sb.length() > 32) sb.setLength(32);        // slice(0, 32)
        byte[] mask = new byte[32];
        for (int i = 0; i < 32; i++) mask[i] = (byte) (KWM_PRESET.charAt(i) ^ sb.charAt(i));
        return mask;
    }

    private static void inspectXm(byte[] head, long len, NcmCore.Track t) throws Exception {
        if (head.length < 0x10 || len <= 0x10) throw new Exception("XM 头部不完整");
        String type = new String(head, 4, 4, StandardCharsets.US_ASCII);
        if (" WAV".equals(type)) t.format = "wav";
        else if ("FLAC".equals(type)) t.format = "flac";
        else if (" MP3".equals(type)) t.format = "mp3";
        else if (" A4M".equals(type)) t.format = "m4a";
        else throw new Exception("未知的 XM 文件类型：" + type.trim());
        t.container = C_XM;
        t.extraKey = head[0x0F] & 0xFF;
        t.extraOffset = (head[0x0C] & 0xFF) | ((head[0x0D] & 0xFF) << 8) | ((head[0x0E] & 0xFF) << 16);
        t.audioStart = 0x10;
        t.audioSize = len - 0x10;
        if (t.audioSize < 16) throw new Exception("XM 音频区为空");
        if (t.extraOffset > t.audioSize) throw new Exception("XM 数据偏移超出音频长度");
    }

    private static void inspectMg3d(byte[] head, long len, NcmCore.Track t) throws Exception {
        if (head.length < 0x100) throw new Exception("MG3D 头部不完整");
        byte[] key = null;
        for (int i = 0x20; i < 0x20 * 20 && key == null; i += 0x20) {
            if (i + 0x20 > head.length) break;
            byte[] cand = Arrays.copyOfRange(head, i, i + 0x20);
            if (!allUpperHex(cand)) continue;
            byte[] probe = Arrays.copyOfRange(head, 0, 0x100);
            for (int j = 0; j < probe.length; j++) probe[j] = (byte) (probe[j] - cand[j & 31]);
            if (mg3dHeaderValid(probe)) key = cand;
        }
        if (key == null) throw new Exception("MG3D 未找到可用密钥");
        byte[] mask = new byte[256];
        for (int i = 0; i < 256; i++) mask[i] = key[i & 31];
        t.container = C_MG3D;
        t.mask = mask;
        t.audioStart = 0;
        t.audioSize = len;
        t.format = "wav";
    }

    private static void inspectUc(byte[] head, long len, NcmCore.Track t) {
        byte[] mask = new byte[256];
        Arrays.fill(mask, (byte) 163);
        t.container = C_UC;
        t.mask = mask;
        t.audioStart = 0;
        t.audioSize = len;
        t.format = sniffAudioExt(xorProbe(head, 0, 64, mask), "mp3");
    }

    private static void inspectTm(byte[] head, long len, NcmCore.Track t) throws Exception {
        if (head.length < 8) throw new Exception("TM 头部不完整");
        byte[] mask = new byte[256];
        for (int i = 0; i < 8; i++) mask[i] = (byte) (head[i] ^ TM_HEADER[i]);
        t.container = C_TM;
        t.mask = mask;
        t.audioStart = 0;
        t.audioSize = len;
        t.format = sniffAudioExt(xorProbe(head, 0, 64, mask), "m4a");
    }

    private static void inspectRaw(byte[] head, long len, NcmCore.Track t) {
        t.container = C_RAW;
        t.mask = new byte[256];
        t.audioStart = 0;
        t.audioSize = len;
        t.format = sniffAudioExt(Arrays.copyOfRange(head, 0, Math.min(head.length, 64)), "mp3");
    }

    // ---------------- conversion ----------------

    /** Decode into dst using the transform that matches the container. */
    static void convertAny(InputStream in, NcmCore.Track t, File dst, boolean writeTags,
                           NcmCore.Progress cb) throws Exception {
        if (C_XM.equals(t.container)) streamXm(in, t, dst, writeTags, cb);
        else if (C_MG3D.equals(t.container)) streamMg3d(in, t, dst, writeTags, cb);
        else NcmCore.convertFrom(in, t, dst, writeTags, cb);   // ncm / kwm / uc / tm / raw
    }

    private static void streamXm(InputStream in, NcmCore.Track t, File dst, boolean writeTags,
                                 NcmCore.Progress cb) throws Exception {
        final int key = t.extraKey & 0xFF;
        final long start = Math.max(0, t.extraOffset);
        stream(in, t, dst, writeTags, cb, new ByteTransform() {
            @Override public byte apply(byte b, long index) {
                if (index < start) return b;                       // plaintext audio header
                return (byte) (((b - key) & 0xFF) ^ 0xFF);
            }
        });
    }

    private static void streamMg3d(InputStream in, NcmCore.Track t, File dst, boolean writeTags,
                                   NcmCore.Progress cb) throws Exception {
        final byte[] mask = t.mask;
        stream(in, t, dst, writeTags, cb, new ByteTransform() {
            @Override public byte apply(byte b, long index) {
                return (byte) (b - mask[(int) (index & 255)]);
            }
        });
    }

    private interface ByteTransform {
        byte apply(byte b, long index);
    }

    private static void stream(InputStream in, NcmCore.Track t, File dst, boolean writeTags,
                               NcmCore.Progress cb, ByteTransform tf) throws Exception {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs())
            throw new Exception("无法创建输出目录：" + parent.getPath());
        File tmp = new File(parent, ".chenzhuanyin-" + System.nanoTime() + ".tmp");
        try {
            NcmCore.skipAudioStart(in, t);
            try (OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                long offset = 0;
                while (offset < t.audioSize) {
                    int want = (int) Math.min(buf.length, t.audioSize - offset);
                    int got = NcmCore.readFully(in, buf, want);
                    if (got != want) throw new Exception("音频流意外截断");
                    for (int i = 0; i < got; i++) buf[i] = tf.apply(buf[i], offset + i);
                    out.write(buf, 0, got);
                    offset += got;
                    if (cb != null) cb.onBytes(offset, t.audioSize);
                }
            }
            NcmCore.finish(tmp, dst, t, writeTags);
        } finally {
            tmp.delete();   // no-op after a successful rename; cleans up the copyFile fallback
        }
    }

    // ---------------- helpers ----------------

    private static byte[] xorProbe(byte[] head, int from, int max, byte[] mask) {
        int n = Math.max(0, Math.min(max, head.length - from));
        byte[] probe = Arrays.copyOfRange(head, from, from + n);
        for (int i = 0; i < n; i++) probe[i] ^= mask[i];
        return probe;
    }

    private static boolean isXmGuard(byte[] head) {
        return head.length >= 12 && head[8] == (byte) 0xFE && head[9] == (byte) 0xFE
                && head[10] == (byte) 0xFE && head[11] == (byte) 0xFE;
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data == null || data.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) if (data[i] != prefix[i]) return false;
        return true;
    }

    private static boolean allUpperHex(byte[] b) {
        for (byte x : b) {
            int c = x & 0xFF;
            if (!((c >= 0x30 && c <= 0x39) || (c >= 0x41 && c <= 0x46))) return false;
        }
        return true;
    }

    private static boolean printableAscii(int c) { return c >= 0x20 && c <= 0x7E; }

    private static int u32le(byte[] p, int off) {
        return (p[off] & 0xFF) | ((p[off + 1] & 0xFF) << 8)
                | ((p[off + 2] & 0xFF) << 16) | ((p[off + 3] & 0xFF) << 24);
    }

    /** unlock-music's MG3D probe: the key must turn the head into a sane RIFF/WAVE header. */
    private static boolean mg3dHeaderValid(byte[] p) {
        if (p.length < 0x100) return false;
        if (!startsWith(p, new byte[]{'R', 'I', 'F', 'F'})) return false;
        byte[] wave = {'W', 'A', 'V', 'E', 'f', 'm', 't', ' '};
        for (int i = 0; i < 8; i++) if (p[8 + i] != wave[i]) return false;
        int fmtSize = u32le(p, 0x10);
        if (fmtSize != 16 && fmtSize != 18 && fmtSize != 40) return false;
        int first = 0x14 + fmtSize;
        if (first + 8 > p.length) return false;
        for (int i = first; i < first + 4; i++) if (!printableAscii(p[i] & 0xFF)) return false;
        int second = first + 8 + u32le(p, first + 4);
        if (second <= p.length) {
            for (int i = second; i < Math.min(second + 4, p.length); i++) {
                if (!printableAscii(p[i] & 0xFF)) return false;
            }
        }
        return true;
    }

    private static void inferFromFilename(NcmCore.Track t, String name) {
        if (name == null || name.isEmpty()) return;
        String stem = NcmCore.stripExt(name);
        int p = stem.indexOf(" - ");
        if (p > 0) {
            String a = stem.substring(0, p).trim();
            String title = stem.substring(p + 3).trim();
            if (!a.isEmpty()) t.artist = a;
            if (!title.isEmpty()) t.title = title;
        } else if (!stem.isEmpty()) {
            t.title = stem;
        }
    }

    private static String extOf(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }
}
