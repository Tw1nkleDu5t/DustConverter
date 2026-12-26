package com.stardust.musicconverter;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;

public class VerifyCore {
    public static void main(String[] args) throws Exception {
        File sample = new File(args[0]);
        NcmCore.Track t = NcmCore.inspect(sample);
        System.out.println("title=" + t.title + " artist=" + t.artist + " album=" + t.album);
        System.out.println("format=" + t.format + " bitrate=" + t.bitrate + " duration=" + t.durationMs);
        System.out.println("audioSize=" + t.audioSize + " cover=" + (t.cover == null ? 0 : t.cover.length));
        System.out.println("warnings=" + t.warnings);
        check("贝贝".equals(t.title), "title");
        check("李荣浩".equals(t.artist), "artist");
        check("耳朵".equals(t.album), "album");
        check(t.audioSize == 155727, "audioSize");
        check(t.cover != null && t.cover.length == 318181, "cover size");
        check("flac".equals(t.format), "format");

        File out = File.createTempFile("chenzhuanyin-verify-", ".flac");
        out.delete();
        NcmCore.convert(t, out, true);
        byte[] head = Files.readAllBytes(out.toPath());
        check("fLaC".equals(new String(head, 0, 4, StandardCharsets.US_ASCII)), "flac magic");
        String text = new String(head, 0, Math.min(head.length, 600000), StandardCharsets.UTF_8);
        check(text.contains("TITLE=贝贝"), "flac title tag");
        check(text.contains("ARTIST=李荣浩"), "flac artist tag");
        check(text.contains("ALBUM=耳朵"), "flac album tag");
        check(head.length > t.audioSize + 318181, "flac embedded cover");
        System.out.println("FLAC output OK, bytes=" + head.length);
        out.delete();

        // Synthetic MP3 frames test across 256-byte mask boundary
        ByteArrayOutputStream audio = new ByteArrayOutputStream();
        for (int i = 0; i < 90; i++) {
            audio.write(new byte[]{(byte) 0xff, (byte) 0xfb, (byte) 0x90, 0x00});
            audio.write(new byte[413]);
        }
        byte[] plain = audio.toByteArray();
        byte[] enc = plain.clone();
        NcmCore.xor(enc, t.mask, 0);
        byte[] orig = Files.readAllBytes(sample.toPath());
        byte[] synth = new byte[(int) t.audioStart + enc.length];
        System.arraycopy(orig, 0, synth, 0, (int) t.audioStart);
        System.arraycopy(enc, 0, synth, (int) t.audioStart, enc.length);
        File mp3ncm = File.createTempFile("chenzhuanyin-mp3-", ".ncm");
        Files.write(mp3ncm.toPath(), synth);
        NcmCore.Track mt = NcmCore.inspect(mp3ncm);
        check("mp3".equals(mt.format), "mp3 format detect");
        File mp3out = File.createTempFile("chenzhuanyin-verify-", ".mp3");
        mp3out.delete();
        NcmCore.convert(mt, mp3out, true);
        byte[] mp3bytes = Files.readAllBytes(mp3out.toPath());
        check("ID3".equals(new String(mp3bytes, 0, 3, StandardCharsets.US_ASCII)), "ID3 header");
        String id3 = new String(mp3bytes, 0, Math.min(mp3bytes.length, 1000), StandardCharsets.UTF_16LE);
        check(id3.contains("李荣浩"), "ID3 artist");
        int id3size = ((mp3bytes[6] & 0x7F) << 21) | ((mp3bytes[7] & 0x7F) << 14)
                | ((mp3bytes[8] & 0x7F) << 7) | (mp3bytes[9] & 0x7F);
        check(mp3bytes.length - (10 + id3size) == plain.length, "MP3 audio payload exact");
        System.out.println("MP3 output OK, bytes=" + mp3bytes.length);
        mp3out.delete();
        mp3ncm.delete();
        System.out.println("ALL CORE CHECKS PASSED");
    }

    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError("FAILED: " + name);
    }
}
