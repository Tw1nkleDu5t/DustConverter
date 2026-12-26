package com.stardust.musicconverter;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Synthetic-fixture regression for the extra containers ported from unlock-music:
 * kwm / xm / mg3d / uc / tm2 / tm0. Each case builds a container from known plaintext,
 * runs the real inspect + convert path, and compares the restored audio byte-for-byte.
 */
public class VerifyOther {
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        testCandidateNames();
        testSniff();
        testKwm();
        testXm();
        testMg3d();
        testUc();
        testTm2();
        testTm0();
        testUnsupported();
        if (failures == 0) System.out.println("ALL OTHER-FORMAT CHECKS PASSED");
        else { System.out.println(failures + " CHECK(S) FAILED"); System.exit(1); }
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + name);
        if (!ok) failures++;
    }

    private static byte[] plainFlac(int body) {
        byte[] p = new byte[4 + body];
        System.arraycopy("fLaC".getBytes(StandardCharsets.US_ASCII), 0, p, 0, 4);
        for (int i = 4; i < p.length; i++) p[i] = (byte) ((i * 31 + 7) & 0xFF);
        return p;
    }

    private static void roundTrip(String fileName, byte[] raw, byte[] expected,
                                  String container, String format) throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"), "ev-other-test");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("cannot create " + dir);
        File src = new File(dir, fileName);
        try (FileOutputStream out = new FileOutputStream(src)) { out.write(raw); }

        NcmCore.Track t;
        try (FileInputStream fis = new FileInputStream(src)) {
            t = OtherFormats.inspectAny(fis.getChannel(), fileName);
        }
        check(fileName + " → container " + container, container.equals(t.container));
        check(fileName + " → format " + format, format.equals(t.format));
        check(fileName + " → ext " + "." + format, ("." + format).equals(t.ext()));

        File dst = new File(dir, "out-" + fileName + ".bin");
        if (dst.exists() && !dst.delete()) throw new Exception("cannot clear " + dst);
        // writeTags=true on purpose: non-NCM payloads must keep their own tags untouched,
        // so the restored bytes still have to match the plaintext exactly.
        try (FileInputStream in = new FileInputStream(src)) {
            OtherFormats.convertAny(in, t, dst, true, null);
        }
        check(fileName + " → restored audio matches plaintext",
                Arrays.equals(expected, readAll(dst)));
        check(fileName + " → keeps embedded tags", t.preserveTags);
        if (!src.delete()) src.deleteOnExit();
        if (!dst.delete()) dst.deleteOnExit();
    }

    private static byte[] readAll(File f) throws Exception {
        byte[] all = new byte[(int) f.length()];
        try (FileInputStream in = new FileInputStream(f)) {
            int got = 0;
            while (got < all.length) {
                int n = in.read(all, got, all.length - got);
                if (n < 0) break;
                got += n;
            }
            if (got != all.length) throw new Exception("short read");
        }
        return all;
    }

    private static void testCandidateNames() {
        check("candidate .ncm", OtherFormats.isCandidateName("a.ncm"));
        check("candidate .KWM", OtherFormats.isCandidateName("a.KWM"));
        check("candidate .mg3d", OtherFormats.isCandidateName("a.mg3d"));
        check("candidate .tm6", OtherFormats.isCandidateName("a.tm6"));
        check("reject .mp3", !OtherFormats.isCandidateName("a.mp3"));
        check("reject extensionless", !OtherFormats.isCandidateName("abc"));
        byte[] kwm = new byte[16];
        System.arraycopy("yeelion-kuwo-tme".getBytes(StandardCharsets.US_ASCII), 0, kwm, 0, 16);
        check("magic kwm", OtherFormats.magicMatches(kwm));
        byte[] xm = new byte[16];
        System.arraycopy("ifmt".getBytes(StandardCharsets.US_ASCII), 0, xm, 0, 4);
        xm[8] = xm[9] = xm[10] = xm[11] = (byte) 0xFE;
        check("magic xm", OtherFormats.magicMatches(xm));
        check("magic rejects junk", !OtherFormats.magicMatches(new byte[16]));
    }

    private static void testSniff() {
        check("sniff flac", "flac".equals(OtherFormats.sniffAudioExt(
                "fLaCxxxx".getBytes(StandardCharsets.US_ASCII), "mp3")));
        check("sniff mp3", "mp3".equals(OtherFormats.sniffAudioExt(
                "ID3xxxxx".getBytes(StandardCharsets.US_ASCII), "wav")));
        check("sniff m4a", "m4a".equals(OtherFormats.sniffAudioExt(
                new byte[]{0, 0, 0, 0x20, 'f', 't', 'y', 'p'}, "mp3")));
        check("sniff wav", "wav".equals(OtherFormats.sniffAudioExt(
                "RIFFxxxx".getBytes(StandardCharsets.US_ASCII), "mp3")));
        check("sniff adts aac", "aac".equals(OtherFormats.sniffAudioExt(
                new byte[]{(byte) 0xFF, (byte) 0xF1, 0x50, (byte) 0x80}, "mp3")));
        check("sniff bare mp3 frame is not aac", "mp3".equals(OtherFormats.sniffAudioExt(
                new byte[]{(byte) 0xFF, (byte) 0xFB, (byte) 0x90, 0x00}, "wav")));
        check("sniff dff", "dff".equals(OtherFormats.sniffAudioExt(
                "FRM8xxxx".getBytes(StandardCharsets.US_ASCII), "mp3")));
        check("sniff fallback", "mp3".equals(OtherFormats.sniffAudioExt(
                new byte[]{1, 2, 3, 4}, "mp3")));
    }

    /** Mask independently precomputed from unlock-music's kwm.ts derivation. */
    private static void testKwm() throws Exception {
        byte[] plain = plainFlac(300);
        byte[] mask32 = {122, 93, 121, 70, 124, 81, 97, 79, 126, 119, 119, 68, 92, 0, 125, 3,
                88, 7, 119, 7, 91, 4, 116, 0, 77, 5, 112, 95, 124, 87, 124, 83};
        byte[] raw = new byte[0x400 + plain.length];
        System.arraycopy("yeelion-kuwo-tme".getBytes(StandardCharsets.US_ASCII), 0, raw, 0, 16);
        byte[] key = {0x08, 0x07, 0x06, 0x05, 0x04, 0x03, 0x02, 0x01};
        System.arraycopy(key, 0, raw, 0x18, 8);
        for (int i = 0; i < plain.length; i++) raw[0x400 + i] = (byte) (plain[i] ^ mask32[i & 31]);
        roundTrip("song.kwm", raw, plain, "kwm", "flac");
    }

    private static void testXm() throws Exception {
        byte[] plain = plainFlac(300);
        int key = 0x5A;
        int dataOffset = 4;
        byte[] raw = new byte[0x10 + plain.length];
        System.arraycopy("ifmt".getBytes(StandardCharsets.US_ASCII), 0, raw, 0, 4);
        System.arraycopy("FLAC".getBytes(StandardCharsets.US_ASCII), 0, raw, 4, 4);
        raw[8] = raw[9] = raw[10] = raw[11] = (byte) 0xFE;
        raw[0x0C] = (byte) (dataOffset & 0xFF);
        raw[0x0D] = (byte) ((dataOffset >> 8) & 0xFF);
        raw[0x0E] = (byte) ((dataOffset >> 16) & 0xFF);
        raw[0x0F] = (byte) key;
        for (int i = 0; i < plain.length; i++) {
            byte b = plain[i];
            if (i >= dataOffset) b = (byte) (((b ^ 0xFF) + key) & 0xFF);
            raw[0x10 + i] = b;
        }
        roundTrip("song.xm", raw, plain, "xm", "flac");
    }

    private static void testMg3d() throws Exception {
        byte[] plain = new byte[0x100 + 300];
        System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII), 0, plain, 0, 4);
        plain[4] = 0x24; plain[5] = 0x08;
        System.arraycopy("WAVEfmt ".getBytes(StandardCharsets.US_ASCII), 0, plain, 8, 8);
        plain[0x10] = 16;                       // fmt chunk size
        System.arraycopy("data".getBytes(StandardCharsets.US_ASCII), 0, plain, 0x24, 4);
        int dataSize = 300;                     // keeps the 2nd chunk past the probe window
        plain[0x28] = (byte) (dataSize & 0xFF);
        plain[0x29] = (byte) ((dataSize >> 8) & 0xFF);
        for (int i = 0x2C; i < plain.length; i++) plain[i] = (byte) ((i * 13 + 5) & 0xFF);
        for (int i = 0x40; i < 0x60; i++) plain[i] = 0;   // raw here must equal the key bytes

        byte[] key = "0123456789ABCDEF0123456789ABCDEF".getBytes(StandardCharsets.US_ASCII);
        byte[] raw = new byte[plain.length];
        for (int i = 0; i < plain.length; i++) raw[i] = (byte) ((plain[i] + key[i & 31]) & 0xFF);
        roundTrip("song.mg3d", raw, plain, "mg3d", "wav");
    }

    private static void testUc() throws Exception {
        byte[] plain = plainFlac(200);
        byte[] raw = new byte[plain.length];
        for (int i = 0; i < plain.length; i++) raw[i] = (byte) (plain[i] ^ 163);
        roundTrip("song.uc", raw, plain, "uc", "flac");
    }

    private static void testTm2() throws Exception {
        byte[] plain = new byte[8 + 200];
        System.arraycopy(new byte[]{0, 0, 0, 0x20, 'f', 't', 'y', 'p'}, 0, plain, 0, 8);
        for (int i = 8; i < plain.length; i++) plain[i] = (byte) ((i * 7 + 1) & 0xFF);
        byte[] raw = plain.clone();
        for (int i = 0; i < 8; i++) raw[i] = (byte) (plain[i] ^ 0x5A);
        roundTrip("song.tm2", raw, plain, "tm", "m4a");
    }

    private static void testTm0() throws Exception {
        byte[] plain = new byte[10 + 200];
        System.arraycopy("ID3".getBytes(StandardCharsets.US_ASCII), 0, plain, 0, 3);
        for (int i = 3; i < plain.length; i++) plain[i] = (byte) ((i * 11 + 3) & 0xFF);
        roundTrip("song.tm0", plain.clone(), plain, "raw", "mp3");
    }

    private static void testUnsupported() throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"), "ev-other-test");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("cannot create " + dir);
        File src = new File(dir, "song.qmc0");
        byte[] junk = new byte[128];
        try (FileOutputStream out = new FileOutputStream(src)) { out.write(junk); }
        boolean rejected = false;
        try (FileInputStream fis = new FileInputStream(src)) {
            OtherFormats.inspectAny(fis.getChannel(), "song.qmc0");
        } catch (Exception e) {
            rejected = e.getMessage() != null && e.getMessage().contains("不是受支持的加密音频");
        }
        check("qmc0 rejected with a friendly message", rejected);
        if (!src.delete()) src.deleteOnExit();
    }
}
