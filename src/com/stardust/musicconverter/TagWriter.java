package com.stardust.musicconverter;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Dependency-free ID3v2.3 / FLAC Vorbis Comment + cover writer. */
final class TagWriter {

    /** Structural problem in the existing tags; the caller may keep the audio as-is. */
    static final class TagFormatException extends Exception {
        private static final long serialVersionUID = 1L;
        TagFormatException(String message) { super(message); }
    }

    static void write(File file, NcmCore.Track t) throws Exception {
        if ("flac".equals(t.format)) writeFlac(file, t);
        else if ("mp3".equals(t.format)) writeMp3(file, t);
        // ogg / m4a / wav / aac / wma / dff: no tag writer here, keep the audio untouched
    }

    // ---------------- MP3 / ID3v2.3 ----------------

    private static void writeMp3(File file, NcmCore.Track t) throws Exception {
        byte[] audio = new byte[(int) Math.min(file.length(), Integer.MAX_VALUE)];
        try (InputStream in = new FileInputStream(file)) {
            int got = 0;
            while (got < audio.length) {
                int n = in.read(audio, got, audio.length - got);
                if (n < 0) break;
                got += n;
            }
            if (got != audio.length) throw new Exception("读取 MP3 失败");
        }
        int start = 0;
        if (audio.length >= 10 && audio[0] == 'I' && audio[1] == 'D' && audio[2] == '3') {
            int sz = ((audio[6] & 0x7F) << 21) | ((audio[7] & 0x7F) << 14)
                   | ((audio[8] & 0x7F) << 7) | (audio[9] & 0x7F);
            long end = 10L + sz + ((audio[5] & 0x10) != 0 ? 10 : 0);
            // A bogus declared size must never swallow the audio: leave the file untouched.
            if (end > audio.length) {
                t.warnings.add("原文件 ID3 标签长度异常，已保留原音频不写标签");
                return;
            }
            start = (int) end;
        }
        ByteArrayOutputStream tag = new ByteArrayOutputStream();
        if (notEmpty(t.title)) tag.write(textFrame("TIT2", t.title));
        if (notEmpty(t.artist)) tag.write(textFrame("TPE1", t.artist));
        if (notEmpty(t.album)) tag.write(textFrame("TALB", t.album));
        if (t.durationMs > 0) tag.write(textFrame("TLEN", String.valueOf(t.durationMs)));
        if (t.cover != null && t.cover.length > 0) tag.write(apicFrame(t.cover));

        byte[] body = tag.toByteArray();
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(new byte[]{'I', 'D', '3', 3, 0, 0});
            out.write(new byte[]{
                (byte) ((body.length >> 21) & 0x7F),
                (byte) ((body.length >> 14) & 0x7F),
                (byte) ((body.length >> 7) & 0x7F),
                (byte) (body.length & 0x7F)
            });
            out.write(body);
            out.write(audio, start, audio.length - start);
        }
    }

    private static byte[] textFrame(String id, String value) throws Exception {
        byte[] utf16 = ("\uFEFF" + value).getBytes(StandardCharsets.UTF_16LE);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(id.getBytes(StandardCharsets.US_ASCII));
        writeU32BE(b, utf16.length + 1);
        b.write(0x01); // UTF-16 with BOM
        b.write(utf16);
        return b.toByteArray();
    }

    private static byte[] apicFrame(byte[] image) throws Exception {
        boolean png = image.length > 8 && image[0] == (byte) 0x89 && image[1] == 'P'
                && image[2] == 'N' && image[3] == 'G';
        String mime = png ? "image/png" : "image/jpeg";
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        payload.write(0x00); // latin1
        payload.write(mime.getBytes(StandardCharsets.US_ASCII));
        payload.write(0x00);
        payload.write(0x03); // front cover
        payload.write(0x00); // empty description
        payload.write(image);
        byte[] p = payload.toByteArray();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write("APIC".getBytes(StandardCharsets.US_ASCII));
        writeU32BE(b, p.length);
        b.write(p);
        return b.toByteArray();
    }

    // ---------------- FLAC metadata blocks ----------------

    private static void writeFlac(File file, NcmCore.Track t) throws Exception {
        byte[] raw = new byte[(int) Math.min(file.length(), Integer.MAX_VALUE)];
        try (InputStream in = new FileInputStream(file)) {
            int got = 0;
            while (got < raw.length) {
                int n = in.read(raw, got, raw.length - got);
                if (n < 0) break;
                got += n;
            }
            if (got != raw.length) throw new Exception("读取 FLAC 失败");
        }
        if (raw.length < 42 || !"fLaC".equals(new String(raw, 0, 4, StandardCharsets.US_ASCII)))
            throw new TagFormatException("FLAC 头无效");

        byte[] streamInfo = null;
        List<byte[]> keep = new ArrayList<>();
        int pos = 4;
        boolean last = false;
        while (!last && pos + 4 <= raw.length) {
            int header = raw[pos] & 0xFF;
            last = (header & 0x80) != 0;
            int type = header & 0x7F;
            int len = ((raw[pos + 1] & 0xFF) << 16) | ((raw[pos + 2] & 0xFF) << 8) | (raw[pos + 3] & 0xFF);
            int dataStart = pos + 4;
            if (dataStart + len > raw.length) throw new TagFormatException("FLAC 元数据块越界");
            if (type == 0) {
                streamInfo = java.util.Arrays.copyOfRange(raw, dataStart, dataStart + len);
            } else if (type != 4 && type != 6 && type != 127) {
                byte[] kb = java.util.Arrays.copyOfRange(raw, pos, dataStart + len);
                // Clear the original last-block flag; only the final emitted block may carry it,
                // otherwise decoders stop early and mislocate the audio frames.
                kb[0] = (byte) (kb[0] & 0x7F);
                keep.add(kb);
            }
            pos = dataStart + len;
        }
        if (streamInfo == null) throw new TagFormatException("FLAC 缺少 STREAMINFO");

        List<byte[]> blocks = new ArrayList<>();
        blocks.add(makeBlock(0, streamInfo));
        blocks.add(makeBlock(4, vorbisComment(t)));
        if (t.cover != null && t.cover.length > 0) blocks.add(makeBlock(6, flacPicture(t.cover)));
        blocks.addAll(keep);

        try (OutputStream out = new FileOutputStream(file)) {
            out.write("fLaC".getBytes(StandardCharsets.US_ASCII));
            for (int i = 0; i < blocks.size(); i++) {
                byte[] b = blocks.get(i);
                if (i == blocks.size() - 1) b[0] = (byte) (b[0] | 0x80);
                out.write(b);
            }
            out.write(raw, pos, raw.length - pos);
        }
    }

    private static byte[] makeBlock(int type, byte[] data) {
        byte[] b = new byte[4 + data.length];
        b[0] = (byte) type;
        b[1] = (byte) ((data.length >> 16) & 0xFF);
        b[2] = (byte) ((data.length >> 8) & 0xFF);
        b[3] = (byte) (data.length & 0xFF);
        System.arraycopy(data, 0, b, 4, data.length);
        return b;
    }

    private static byte[] vorbisComment(NcmCore.Track t) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] vendor = "ChenZhuanYin".getBytes(StandardCharsets.UTF_8);
        writeU32LE(b, vendor.length);
        b.write(vendor);
        List<String> comments = new ArrayList<>();
        if (notEmpty(t.title)) comments.add("TITLE=" + t.title);
        if (notEmpty(t.artist)) comments.add("ARTIST=" + t.artist);
        if (notEmpty(t.album)) comments.add("ALBUM=" + t.album);
        if (t.durationMs > 0) comments.add("DURATION=" + t.durationMs);
        writeU32LE(b, comments.size());
        for (String c : comments) {
            byte[] cb = c.getBytes(StandardCharsets.UTF_8);
            writeU32LE(b, cb.length);
            b.write(cb);
        }
        return b.toByteArray();
    }

    private static byte[] flacPicture(byte[] image) throws Exception {
        boolean png = image.length > 8 && image[0] == (byte) 0x89 && image[1] == 'P'
                && image[2] == 'N' && image[3] == 'G';
        byte[] mime = (png ? "image/png" : "image/jpeg").getBytes(StandardCharsets.US_ASCII);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        writeU32BE(b, 3); // front cover
        writeU32BE(b, mime.length);
        b.write(mime);
        writeU32BE(b, 0); // description length
        writeU32BE(b, 0); // width
        writeU32BE(b, 0); // height
        writeU32BE(b, 0); // color depth
        writeU32BE(b, 0); // indexed colors
        writeU32BE(b, image.length);
        b.write(image);
        return b.toByteArray();
    }

    private static void writeU32BE(OutputStream o, int v) throws Exception {
        o.write((v >>> 24) & 0xFF); o.write((v >>> 16) & 0xFF);
        o.write((v >>> 8) & 0xFF); o.write(v & 0xFF);
    }

    private static void writeU32LE(OutputStream o, int v) throws Exception {
        o.write(v & 0xFF); o.write((v >>> 8) & 0xFF);
        o.write((v >>> 16) & 0xFF); o.write((v >>> 24) & 0xFF);
    }

    private static boolean notEmpty(String s) { return s != null && !s.trim().isEmpty(); }
}
