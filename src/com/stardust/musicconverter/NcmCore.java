package com.stardust.musicconverter;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java port of the NCM container还原 pipeline described by ncmdump (C++20).
 * Steps: magic -> AES key unwrap -> 256-byte keystream -> AES metadata -> cover frame -> XOR audio.
 * No network, no native libraries, no third-party dependencies.
 */
final class NcmCore {
    static final byte[] MAGIC = "CTENFDAM".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] CORE_KEY = {
        0x68,0x7A,0x48,0x52,0x41,0x6D,0x73,0x6F,0x35,0x6B,0x49,0x6E,0x62,0x61,0x78,0x57
    };
    private static final byte[] META_KEY = {
        0x23,0x31,0x34,0x6C,0x6A,0x6B,0x5F,0x21,0x5C,0x5D,0x26,0x30,0x55,0x3C,0x27,0x28
    };
    private static final String STREAM_PREFIX = "neteasecloudmusic";
    private static final int MAX_FIELD = 64 * 1024 * 1024;
    private static final char[] B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    /** Reverse Base64 lookup table; replaces a per-character linear scan. */
    private static final int[] B64_INV = new int[128];
    static {
        java.util.Arrays.fill(B64_INV, -1);
        for (int i = 0; i < B64.length; i++) B64_INV[B64[i]] = i;
    }

    static final class Track {
        File source;
        String container = "ncm";   // decoder that handles this file (see OtherFormats)
        String title = "";
        String artist = "";
        String album = "";
        String format = "flac";      // restored audio container: flac/mp3/ogg/m4a/wav/aac/wma/dff
        long bitrate = 0;
        long durationMs = 0;
        long musicId = 0;
        byte[] cover;
        byte[] mask;                 // 256-byte repeating keystream (XOR models)
        long audioStart;
        long audioSize;
        int extraKey = -1;           // xm: per-byte subtract key
        int extraOffset = 0;         // xm: encryption starts at this audio index
        boolean preserveTags = false; // non-NCM containers already ship their own tags
        String rawJson;
        String albumPicUrl = "";
        String fallbackName = "";
        final List<String> warnings = new ArrayList<>();

        String displayTitle() {
            if (!isBlank(title)) return title;
            String n = source != null ? source.getName() : fallbackName;
            return isBlank(n) ? "未命名歌曲" : stripExt(n);
        }
        String displayArtist() {
            return isBlank(artist) ? "未知歌手" : artist;
        }
        String displayAlbum() {
            return isBlank(album) ? "未知专辑" : album;
        }
        boolean isLossless() {
            return "flac".equals(format) || "wav".equals(format) || "dff".equals(format);
        }
        /** Output file extension for the restored audio. */
        String ext() {
            return "." + (isBlank(format) ? "mp3" : format);
        }
        String mime() {
            switch (isBlank(format) ? "mp3" : format) {
                case "flac": return "audio/flac";
                case "mp3": return "audio/mpeg";
                case "ogg": return "audio/ogg";
                case "m4a": return "audio/mp4";
                case "wav": return "audio/x-wav";
                case "aac": return "audio/aac";
                case "wma": return "audio/x-ms-wma";
                case "dff": return "audio/x-dff";
                default: return "application/octet-stream";
            }
        }
        /** Upper-case container label used in file names and reports. */
        String formatLabel() {
            return isBlank(format) ? "MP3" : format.toUpperCase(java.util.Locale.ROOT);
        }
        String qualityLabel() {
            if ("flac".equals(format)) return "FLAC 无损";
            if ("wav".equals(format)) return "WAV 无损";
            if ("dff".equals(format)) return "DFF 无损";
            if (!"mp3".equals(format)) return formatLabel();
            if (bitrate >= 320000) return "MP3 320K";
            if (bitrate >= 192000) return "MP3 192K";
            return bitrate > 0 ? "MP3 " + (bitrate / 1000) + "K" : "MP3";
        }
        String durationText() {
            long s = durationMs / 1000;
            return String.format(java.util.Locale.ROOT, "%02d:%02d", s / 60, s % 60);
        }
    }

    static boolean looksLikeNcm(File f) {
        if (!f.isFile() || f.length() < 32) return false;
        try (InputStream in = new FileInputStream(f)) {
            byte[] head = new byte[8];
            return in.read(head) == 8 && Arrays.equals(head, MAGIC);
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Parse header, keys, metadata and cover without writing anything. */
    static Track inspect(File file) throws Exception {
        return inspect(file, file.getName());
    }

    static Track inspect(File file, String fallbackName) throws Exception {
        try (FileInputStream fis = new FileInputStream(file)) {
            Track t = inspect(fis.getChannel(), fallbackName);
            t.source = file;
            return t;
        }
    }

    static Track inspect(FileChannel ch) throws Exception {
        return inspect(ch, "");
    }

    /** Seekable-channel variant: works with local files and SAF ParcelFileDescriptor. */
    static Track inspect(FileChannel ch, String fallbackName) throws Exception {
        Track t = new Track();
        t.fallbackName = fallbackName != null ? fallbackName : "";
        long fileLen = ch.size();
        ch.position(0);
        byte[] magic = readExact(ch, 8);
        if (!Arrays.equals(magic, MAGIC)) throw new Exception("不是有效的 NCM 文件（文件头不匹配）");
        skipExact(ch, 2);

        long coreLen = readU32LE(ch);
        if (coreLen == 0 || coreLen > MAX_FIELD) throw new Exception("密钥区长度异常");
        t.mask = audioMask(readExact(ch, (int) coreLen));

        long metaLen = readU32LE(ch);
        if (metaLen > MAX_FIELD) throw new Exception("元数据长度异常");
        if (metaLen > 0) {
            try {
                parseMetadata(decodeMetadata(readExact(ch, (int) metaLen)), t);
            } catch (Exception e) {
                t.warnings.add("元数据解析失败：" + e.getMessage());
            }
        } else {
            t.warnings.add("文件未附带歌曲信息标签");
        }

        skipExact(ch, 5);
        long coverFrame = readU32LE(ch);
        long coverLen = readU32LE(ch);
        if (coverLen > coverFrame || coverFrame > MAX_FIELD * 4L)
            throw new Exception("封面帧长度异常");
        if (coverLen > 0) {
            t.cover = readExact(ch, (int) coverLen);
        } else {
            t.warnings.add("文件未内嵌专辑封面");
        }
        skipExact(ch, coverFrame - coverLen);

        t.audioStart = ch.position();
        t.audioSize = fileLen - t.audioStart;
        if (t.audioSize < 4) throw new Exception("音频数据区为空或已损坏");

        byte[] header = readExact(ch, 4);
        xor(header, t.mask, 0);
        if ("fLaC".equals(new String(header, StandardCharsets.US_ASCII))) {
            t.format = "flac";
        } else if ((header[0] == 'I' && header[1] == 'D' && header[2] == '3')
                || ((header[0] & 0xFF) == 0xFF && (header[1] & 0xE0) == 0xE0)) {
            t.format = "mp3";
        } else {
            throw new Exception("无法识别音频格式（既非 FLAC 也非 MP3）");
        }
        if (t.title.isEmpty() || t.artist.isEmpty()) inferFromFilename(t, fallbackName);
        if (t.cover == null && !t.albumPicUrl.isEmpty())
            t.warnings.add("内嵌封面缺失，元数据含封面链接（离线模式不联网补全）");
        return t;
    }

    /** Local fallback (inspired by unlockmusic GetMetaFromFile): "歌手 - 歌名.ncm". */
    private static void inferFromFilename(Track t, String fallbackName) {
        String name = !t.fallbackName.isEmpty() ? t.fallbackName
                : (fallbackName != null && !fallbackName.isEmpty() ? fallbackName
                : (t.source != null ? t.source.getName() : ""));
        String stem = stripExt(name);
        int p = stem.indexOf(" - ");
        if (p > 0) {
            String a = stem.substring(0, p).trim();
            String title = stem.substring(p + 3).trim();
            if (t.artist.isEmpty() && !a.isEmpty()) {
                t.artist = a;
                t.warnings.add("歌手由文件名补全");
            }
            if (t.title.isEmpty() && !title.isEmpty()) {
                t.title = title;
                t.warnings.add("歌名由文件名补全");
            }
        } else if (t.title.isEmpty() && !stem.isEmpty()) {
            t.title = stem;
            t.warnings.add("歌名由文件名补全");
        }
    }

    /** Decrypt audio stream into dst; optionally embed tags/cover. Uses temp file + atomic rename. */
    static void convert(Track t, File dst, boolean writeTags) throws Exception {
        try (InputStream in = new FileInputStream(t.source)) {
            convertFrom(in, t, dst, writeTags);
        }
    }

    interface Progress {
        void onBytes(long done, long total);
    }

    /** Stream variant for SAF Uri sources; writes to a private temp file then commits to dst. */
    static void convertFrom(InputStream in, Track t, File dst, boolean writeTags) throws Exception {
        convertFrom(in, t, dst, writeTags, null);
    }

    static void convertFrom(InputStream in, Track t, File dst, boolean writeTags, Progress cb) throws Exception {
        File parent = dst.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs())
            throw new Exception("无法创建输出目录：" + parent.getPath());
        File tmp = new File(parent, ".chenzhuanyin-" + System.nanoTime() + ".tmp");
        try {
            skipAudioStart(in, t);
            try (OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                long offset = 0;
                while (offset < t.audioSize) {
                    int want = (int) Math.min(buf.length, t.audioSize - offset);
                    int got = readFully(in, buf, want);
                    if (got != want) throw new Exception("音频流意外截断");
                    xorOffset(buf, got, t.mask, offset);
                    out.write(buf, 0, got);
                    offset += got;
                    if (cb != null) cb.onBytes(offset, t.audioSize);
                }
            }
            finish(tmp, dst, t, writeTags);
        } finally {
            // finish() renames tmp onto dst; if it fell back to copyFile the temp file is
            // still there, so always clean up instead of leaking it into the cache dir.
            tmp.delete();
        }
    }

    /** Advance a stream to the audio payload, tolerating providers whose skip() returns 0. */
    static void skipAudioStart(InputStream in, Track t) throws Exception {
        long skipped = 0;
        byte[] discard = new byte[16 * 1024];
        while (skipped < t.audioStart) {
            long want = t.audioStart - skipped;
            long n = in.skip(want);
            if (n > 0) { skipped += n; continue; }
            int r = in.read(discard, 0, (int) Math.min(discard.length, want));
            if (r <= 0) throw new Exception("读取源文件失败");
            skipped += r;
        }
    }

    /** Tag the decoded temp file, then atomically move it onto dst. */
    static void finish(File tmp, File dst, Track t, boolean writeTags) throws Exception {
        // Only rewrite tags when the container actually carried metadata (NCM). Restored
        // kwm/xm/uc/tm payloads already contain their original tags — clobbering them with
        // filename guesses would lose the real artist/album/cover.
        if (writeTags && !t.preserveTags && (hasMetadata(t) || t.cover != null)) {
            try {
                TagWriter.write(tmp, t);
            } catch (OutOfMemoryError oom) {
                // Tag writing buffers the whole file; on huge tracks keep the restored
                // audio instead of crashing, and surface a warning.
                t.warnings.add("文件过大，内存不足，已跳过标签写入");
            } catch (TagWriter.TagFormatException badTags) {
                // A malformed existing tag must never cost us the restored audio. Real I/O
                // failures still propagate so a truncated file is never committed.
                t.warnings.add("原文件标签结构异常，已保留还原音频：" + badTags.getMessage());
            }
        }
        if (dst.exists() && !dst.delete()) throw new Exception("目标文件已存在且无法替换");
        if (!tmp.renameTo(dst)) {
            copyFile(tmp, dst);
        }
    }

    private static boolean hasMetadata(Track t) {
        return notBlank(t.title) || notBlank(t.artist) || notBlank(t.album);
    }

    // ---------------- crypto ----------------

    private static byte[] audioMask(byte[] encrypted) throws Exception {
        byte[] xored = xorWith(encrypted, (byte) 0x64);
        byte[] key = aesDecrypt(CORE_KEY, xored);
        String keyText = new String(key, StandardCharsets.UTF_8);
        if (!keyText.startsWith(STREAM_PREFIX)) throw new Exception("音频密钥校验失败");
        byte[] stream = keyText.substring(STREAM_PREFIX.length()).getBytes(StandardCharsets.UTF_8);
        if (stream.length == 0) throw new Exception("音频密钥为空");

        int[] box = new int[256];
        for (int i = 0; i < 256; i++) box[i] = i;
        int j = 0;
        for (int i = 0; i < 256; i++) {
            j = (j + box[i] + (stream[i % stream.length] & 0xFF)) & 0xFF;
            int tmp = box[i]; box[i] = box[j]; box[j] = tmp;
        }
        byte[] mask = new byte[256];
        for (int i = 0; i < 256; i++) {
            int index = (i + 1) & 0xFF;
            int a = box[index];
            mask[i] = (byte) box[(a + box[(a + index) & 0xFF]) & 0xFF];
        }
        return mask;
    }

    private static String decodeMetadata(byte[] encrypted) throws Exception {
        byte[] xored = xorWith(encrypted, (byte) 0x63);
        if (xored.length <= 22) throw new Exception("元数据头长度异常");
        byte[] b64 = Arrays.copyOfRange(xored, 22, xored.length);
        byte[] aesInput = base64Decode(b64);
        byte[] plain = aesDecrypt(META_KEY, aesInput);
        return new String(plain, StandardCharsets.UTF_8);
    }

    /** Handles both "music:" (song) and "dj:" (radio/podcast -> mainMusic) prefixes. */
    private static void parseMetadata(String plain, Track t) throws Exception {
        int colon = plain.indexOf(':');
        if (colon < 0) throw new Exception("元数据前缀无效");
        String prefix = plain.substring(0, colon);
        String json = plain.substring(colon + 1);
        Map<String, Object> m = JsonLite.object(json);
        if ("dj".equals(prefix)) {
            Object main = m.get("mainMusic");
            if (!(main instanceof Map)) throw new Exception("电台元数据缺少主曲目");
            @SuppressWarnings("unchecked")
            Map<String, Object> cast = (Map<String, Object>) main;
            m = cast;
        } else if (!"music".equals(prefix)) {
            throw new Exception("元数据前缀无效");
        }
        t.rawJson = json;
        t.title = JsonLite.str(m, "musicName");
        t.album = JsonLite.str(m, "album");
        t.albumPicUrl = JsonLite.str(m, "albumPic");
        t.bitrate = JsonLite.num(m, "bitrate");
        t.durationMs = JsonLite.num(m, "duration");
        t.musicId = JsonLite.num(m, "musicId");
        Object artist = m.get("artist");
        if (artist instanceof List) {
            StringBuilder sb = new StringBuilder();
            for (Object entry : (List<?>) artist) {
                if (entry instanceof List && !((List<?>) entry).isEmpty()) {
                    Object name = ((List<?>) entry).get(0);
                    if (name instanceof String && !((String) name).isEmpty()) {
                        if (sb.length() > 0) sb.append('/');
                        sb.append(name);
                    }
                }
            }
            t.artist = sb.toString();
        }
    }

    private static byte[] aesDecrypt(byte[] key, byte[] input) throws Exception {
        if (input.length == 0 || input.length % 16 != 0) throw new Exception("AES 密文块长度错误");
        Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
        byte[] out = c.doFinal(input);
        int pad = out[out.length - 1] & 0xFF;
        if (pad == 0 || pad > 16) throw new Exception("AES 填充校验失败");
        for (int i = out.length - pad; i < out.length; i++) {
            if ((out[i] & 0xFF) != pad) throw new Exception("AES 填充校验失败");
        }
        return Arrays.copyOf(out, out.length - pad);
    }

    private static byte[] base64Decode(byte[] src) throws Exception {
        int len = 0;
        for (byte b : src) {
            char c = (char) (b & 0xFF);
            if (c == '=' || Character.isWhitespace(c)) continue;
            if (c >= 128 || B64_INV[c] < 0) throw new Exception("Base64 字符非法");
            len++;
        }
        byte[] out = new byte[len * 3 / 4];
        int acc = 0, bits = 0, pos = 0;
        for (byte b : src) {
            char c = (char) (b & 0xFF);
            if (c == '=' || Character.isWhitespace(c)) continue;
            acc = (acc << 6) | B64_INV[c];
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out[pos++] = (byte) (acc >> bits);
            }
        }
        return out;
    }

    // ---------------- io helpers ----------------

    static byte[] readExact(FileChannel ch, int n) throws Exception {
        if (n < 0 || n > MAX_FIELD) throw new Exception("字段长度越界");
        byte[] b = new byte[n];
        ByteBuffer bb = ByteBuffer.wrap(b);
        while (bb.hasRemaining()) {
            int r = ch.read(bb);
            if (r < 0) throw new Exception("文件意外结束");
        }
        return b;
    }

    private static void skipExact(FileChannel ch, long n) throws Exception {
        if (n < 0 || ch.position() + n > ch.size()) throw new Exception("文件意外结束");
        ch.position(ch.position() + n);
    }

    private static long readU32LE(FileChannel ch) throws Exception {
        byte[] b = readExact(ch, 4);
        return (b[0] & 0xFFL) | ((b[1] & 0xFFL) << 8) | ((b[2] & 0xFFL) << 16) | ((b[3] & 0xFFL) << 24);
    }

    static int readFully(InputStream in, byte[] buf, int want) throws Exception {
        int got = 0;
        while (got < want) {
            int n = in.read(buf, got, want - got);
            if (n < 0) break;
            got += n;
        }
        return got;
    }

    private static void copyFile(File from, File to) throws Exception {
        try (InputStream in = new FileInputStream(from); OutputStream out = new FileOutputStream(to)) {
            byte[] b = new byte[64 * 1024];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        }
    }

    static void xor(byte[] data, byte[] mask, long offset) {
        xorOffset(data, data.length, mask, offset);
    }

    private static void xorOffset(byte[] data, int len, byte[] mask, long offset) {
        for (int i = 0; i < len; i++) {
            data[i] = (byte) (data[i] ^ mask[(int) ((offset + i) & 255)]);
        }
    }

    private static byte[] xorWith(byte[] src, byte key) {
        byte[] out = new byte[src.length];
        for (int i = 0; i < src.length; i++) out[i] = (byte) (src[i] ^ key);
        return out;
    }

    static String stripExt(String name) {
        int i = name.lastIndexOf('.');
        return i > 0 ? name.substring(0, i) : name;
    }

    private static boolean isBlank(String s) { return s == null || s.trim().isEmpty(); }
    private static boolean notBlank(String s) { return !isBlank(s); }
}
