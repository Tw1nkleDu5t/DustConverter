package com.stardust.musicconverter;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Robustness regression for tag writing and the container-aware Track helpers:
 * a malformed existing tag must never cost us the restored audio.
 */
public class VerifyTagRobust {
    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        testTrackHelpers();
        testFileNamePerContainer();
        testDedupeRule();
        testExplainDecisionNull();
        testJsonTolerance();
        testBogusId3KeepsAudio();
        testMalformedFlacKeepsAudio();
        testValidFlacStillTagged();
        if (failures == 0) System.out.println("ALL TAG-ROBUSTNESS CHECKS PASSED");
        else { System.out.println(failures + " CHECK(S) FAILED"); System.exit(1); }
    }

    private static void check(String name, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + name);
        if (!ok) failures++;
    }

    private static File dir() throws Exception {
        File d = new File(System.getProperty("java.io.tmpdir"), "ev-tag-test");
        if (!d.exists() && !d.mkdirs()) throw new Exception("cannot create " + d);
        return d;
    }

    private static File write(String name, byte[] data) throws Exception {
        File f = new File(dir(), name);
        try (FileOutputStream out = new FileOutputStream(f)) { out.write(data); }
        return f;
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

    private static NcmCore.Track track(String format) {
        NcmCore.Track t = new NcmCore.Track();
        t.format = format;
        t.title = "贝贝";
        t.artist = "李荣浩";
        t.album = "耳朵";
        return t;
    }

    private static void testTrackHelpers() {
        String[][] expect = {
                {"flac", ".flac", "audio/flac", "FLAC", "FLAC 无损", "true"},
                {"mp3", ".mp3", "audio/mpeg", "MP3", "MP3", "false"},
                {"ogg", ".ogg", "audio/ogg", "OGG", "OGG", "false"},
                {"m4a", ".m4a", "audio/mp4", "M4A", "M4A", "false"},
                {"wav", ".wav", "audio/x-wav", "WAV", "WAV 无损", "true"},
                {"aac", ".aac", "audio/aac", "AAC", "AAC", "false"},
                {"wma", ".wma", "audio/x-ms-wma", "WMA", "WMA", "false"},
                {"dff", ".dff", "audio/x-dff", "DFF", "DFF 无损", "true"},
        };
        for (String[] e : expect) {
            NcmCore.Track t = track(e[0]);
            boolean ok = e[1].equals(t.ext()) && e[2].equals(t.mime())
                    && e[3].equals(t.formatLabel()) && e[4].equals(t.qualityLabel())
                    && e[5].equals(String.valueOf(t.isLossless()));
            check("track " + e[0] + " → ext/mime/label/lossless", ok);
        }
        NcmCore.Track mp3 = track("mp3");
        mp3.bitrate = 320000;
        check("mp3 320k label", "MP3 320K".equals(mp3.qualityLabel()));
    }

    private static void testFileNamePerContainer() {
        SmartOrganizer.Plan plan = new SmartOrganizer.Plan();
        plan.smartName = true;
        plan.template = "{artist} - {title} [{format}]";
        for (String[] e : new String[][]{{"ogg", "OGG"}, {"wav", "WAV"}, {"m4a", "M4A"}}) {
            NcmCore.Track t = track(e[0]);
            String name = SmartOrganizer.buildFileName(t, plan);
            check("filename for " + e[0] + " → " + name,
                    name.endsWith("." + e[0]) && name.contains("[" + e[1] + "]"));
        }
    }

    /** Dedupe must require an identical byte length, but only when both sizes are known. */
    private static void testDedupeRule() {
        String h = "9f86d081884c7d65";
        check("same size + same hash → duplicate",
                SmartOrganizer.isDuplicate(1024, h, 1024, h));
        check("different size → not duplicate",
                !SmartOrganizer.isDuplicate(1024, h, 2048, h));
        check("different hash → not duplicate",
                !SmartOrganizer.isDuplicate(1024, h, 1024, "deadbeef"));
        check("null hash → not duplicate",
                !SmartOrganizer.isDuplicate(1024, null, 1024, null));
        check("unknown size (0) still dedupes",
                SmartOrganizer.isDuplicate(0, h, 0, h));
        check("one unknown size still dedupes",
                SmartOrganizer.isDuplicate(1024, h, 0, h));
    }

    /** One malformed array element must not discard the whole document. */
    private static void testJsonTolerance() throws Exception {
        Object ok = JsonLite.parse("[{\"a\":1},{\"b\":2}]");
        check("well-formed array parses fully",
                ok instanceof java.util.List && ((java.util.List<?>) ok).size() == 2);

        Object bad = JsonLite.parse("[{\"a\":1},{\"b\":99999999999999999999},{\"c\":3}]");
        check("oversized number element skipped, siblings kept",
                bad instanceof java.util.List && ((java.util.List<?>) bad).size() == 2);

        Object esc = JsonLite.parse("[\"ok\",{\"x\":\"\\uZZZZ\"},\"tail\"]");
        check("bad unicode escape element skipped",
                esc instanceof java.util.List && ((java.util.List<?>) esc).size() == 2);

        boolean threw = false;
        try { JsonLite.parse("[{\"a\":1}"); } catch (Exception expected) { threw = true; }
        check("structurally broken document still rejected", threw);

        Object obj = JsonLite.parse("{\"n\":42,\"s\":\"x\"}");
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> m = (java.util.Map<String, Object>) obj;
        check("object str/num helpers still work",
                JsonLite.num(m, "n") == 42 && "x".equals(JsonLite.str(m, "s")));
    }

    /** An unparsed track must never crash the explanation shown in the step trace. */
    private static void testExplainDecisionNull() {
        SmartOrganizer.Plan plan = new SmartOrganizer.Plan();
        String s = SmartOrganizer.explainDecision(null, plan);
        check("explainDecision(null) does not crash", s != null && s.contains("未能解析"));
    }

    /** A bogus declared ID3 size used to drop the whole audio body. */
    private static void testBogusId3KeepsAudio() throws Exception {
        byte[] raw = new byte[10 + 200];
        raw[0] = 'I'; raw[1] = 'D'; raw[2] = '3'; raw[3] = 3; raw[4] = 0; raw[5] = 0;
        raw[6] = 0x7F; raw[7] = 0x7F; raw[8] = 0x7F; raw[9] = 0x7F;   // absurd tag size
        for (int i = 10; i < raw.length; i++) raw[i] = (byte) ((i * 17 + 3) & 0xFF);
        File f = write("bogus.mp3", raw);
        NcmCore.Track t = track("mp3");
        TagWriter.write(f, t);
        check("bogus ID3 → file untouched", Arrays.equals(raw, readAll(f)));
        check("bogus ID3 → warning recorded",
                t.warnings.toString().contains("ID3 标签长度异常"));
        if (!f.delete()) f.deleteOnExit();
    }

    /** A malformed FLAC block must not abort the conversion; the audio is kept. */
    private static void testMalformedFlacKeepsAudio() throws Exception {
        byte[] raw = new byte[4 + 4 + 200];
        System.arraycopy("fLaC".getBytes(StandardCharsets.US_ASCII), 0, raw, 0, 4);
        raw[4] = 0x00;                       // STREAMINFO, not last
        raw[5] = (byte) 0xFF; raw[6] = (byte) 0xFF; raw[7] = (byte) 0xFF;  // impossible length
        for (int i = 8; i < raw.length; i++) raw[i] = (byte) ((i * 29 + 11) & 0xFF);
        File tmp = write("malformed.flac", raw);
        NcmCore.Track t = track("flac");
        boolean threw = false;
        try {
            TagWriter.write(tmp, t);
        } catch (TagWriter.TagFormatException expected) {
            threw = true;
        }
        check("malformed FLAC → TagFormatException", threw);

        File dst = new File(dir(), "malformed-out.flac");
        if (dst.exists() && !dst.delete()) throw new Exception("cannot clear " + dst);
        NcmCore.finish(tmp, dst, t, true);
        check("malformed FLAC → audio still committed", Arrays.equals(raw, readAll(dst)));
        check("malformed FLAC → warning recorded",
                t.warnings.toString().contains("标签结构异常"));
        if (!dst.delete()) dst.deleteOnExit();
        if (!tmp.delete()) tmp.deleteOnExit();
    }

    /** A well-formed FLAC must still get its Vorbis comment block. */
    private static void testValidFlacStillTagged() throws Exception {
        byte[] streamInfo = new byte[34];
        byte[] audio = new byte[120];
        for (int i = 0; i < audio.length; i++) audio[i] = (byte) ((i * 7 + 1) & 0xFF);
        byte[] raw = new byte[4 + 4 + streamInfo.length + audio.length];
        System.arraycopy("fLaC".getBytes(StandardCharsets.US_ASCII), 0, raw, 0, 4);
        raw[4] = (byte) 0x80;                 // STREAMINFO + last-block flag
        raw[5] = 0; raw[6] = 0; raw[7] = (byte) streamInfo.length;
        System.arraycopy(audio, 0, raw, 8 + streamInfo.length, audio.length);
        File f = write("ok.flac", raw);
        TagWriter.write(f, track("flac"));
        byte[] out = readAll(f);
        check("valid FLAC → still starts with fLaC",
                "fLaC".equals(new String(out, 0, 4, StandardCharsets.US_ASCII)));
        check("valid FLAC → grew by a comment block", out.length > raw.length);
        check("valid FLAC → audio preserved at tail", endsWith(out, audio));
        check("valid FLAC → comment carries title",
                new String(out, StandardCharsets.ISO_8859_1).contains("TITLE="));
        if (!f.delete()) f.deleteOnExit();
    }

    private static boolean endsWith(byte[] data, byte[] tail) {
        if (data.length < tail.length) return false;
        for (int i = 0; i < tail.length; i++) {
            if (data[data.length - tail.length + i] != tail[i]) return false;
        }
        return true;
    }
}
