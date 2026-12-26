package com.stardust.musicconverter;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/** Synthetic NCM fixtures covering unlockmusic-inspired compatibility paths. */
public class VerifyExtra {
    private static final byte[] CORE = {
        0x68,0x7A,0x48,0x52,0x41,0x6D,0x73,0x6F,0x35,0x6B,0x49,0x6E,0x62,0x61,0x78,0x57
    };
    private static final byte[] META = {
        0x23,0x31,0x34,0x6C,0x6A,0x6B,0x5F,0x21,0x5C,0x5D,0x26,0x30,0x55,0x3C,0x27,0x28
    };

    public static void main(String[] args) throws Exception {
        byte[] audio = new byte[1024];
        System.arraycopy("fLaC".getBytes(StandardCharsets.US_ASCII), 0, audio, 0, 4);
        for (int i = 4; i < audio.length; i++) audio[i] = (byte) (i * 7);

        // 1. music: prefix + albumPic URL, no embedded cover
        String m1 = "music:{\"musicName\":\"测试歌\",\"artist\":[[\"甲\",1],[\"乙\",2]],"
                + "\"album\":\"专辑A\",\"albumPic\":\"https://example.com/c.jpg\","
                + "\"bitrate\":311454,\"duration\":180000,\"format\":\"FLAC\"}";
        NcmCore.Track t1 = inspectBytes(build(m1, audio), "测试.ncm");
        check("测试歌".equals(t1.title), "music title");
        check("甲/乙".equals(t1.artist), "music artist");
        check("专辑A".equals(t1.album), "music album");
        check(t1.albumPicUrl.contains("example.com"), "albumPicUrl");
        check(t1.warnings.toString().contains("离线模式不联网补全"), "offline cover notice");
        System.out.println("music: prefix OK -> " + t1.displayTitle() + " / " + t1.displayArtist());

        // 2. dj: prefix (radio / podcast)
        String m2 = "dj:{\"mainMusic\":{\"musicName\":\"电台节目\",\"artist\":[[\"主播\",9]],\"album\":\"电台\"}}";
        NcmCore.Track t2 = inspectBytes(build(m2, audio), "电台.ncm");
        check("电台节目".equals(t2.title), "dj title");
        check("主播".equals(t2.artist), "dj artist");
        System.out.println("dj: prefix OK -> " + t2.displayTitle() + " / " + t2.displayArtist());

        // 3. no metadata -> filename inference + smart naming
        NcmCore.Track t3 = inspectBytes(build(null, audio), "周杰伦 - 晴天.ncm");
        check("晴天".equals(t3.title), "inferred title");
        check("周杰伦".equals(t3.artist), "inferred artist");
        check(SmartOrganizer.buildFileName(t3, new SmartOrganizer.Plan()).equals("周杰伦 - 晴天.flac"),
                "smart filename");
        SmartOrganizer.Plan plain = new SmartOrganizer.Plan();
        plain.smartName = false;
        check(SmartOrganizer.buildFileName(t3, plain).equals("周杰伦 - 晴天.flac"), "plain filename");
        System.out.println("filename inference OK -> " + SmartOrganizer.buildFileName(t3, new SmartOrganizer.Plan()));
        System.out.println("ALL COMPATIBILITY CHECKS PASSED");
    }

    private static NcmCore.Track inspectBytes(byte[] data, String name) throws Exception {
        File f = File.createTempFile("ev-extra-", ".ncm");
        try {
            Files.write(f.toPath(), data);
            try (FileInputStream in = new FileInputStream(f)) {
                return NcmCore.inspect(in.getChannel(), name);
            }
        } finally {
            f.delete();
        }
    }

    private static byte[] build(String plainMeta, byte[] audioPlain) throws Exception {
        byte[] corePlain = "neteasecloudmusicdemokey".getBytes(StandardCharsets.UTF_8);
        byte[] coreCipher = aesEnc(CORE, corePlain);
        for (int i = 0; i < coreCipher.length; i++) coreCipher[i] ^= 0x64;

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write("CTENFDAM".getBytes(StandardCharsets.US_ASCII));
        out.write(new byte[]{0, 0});
        u32le(out, coreCipher.length);
        out.write(coreCipher);

        byte[] metaField = new byte[0];
        if (plainMeta != null) {
            byte[] cipher = aesEnc(META, plainMeta.getBytes(StandardCharsets.UTF_8));
            String b64 = Base64.getEncoder().encodeToString(cipher);
            byte[] pre = ("163 key(Don't modify):" + b64).getBytes(StandardCharsets.ISO_8859_1);
            metaField = pre.clone();
            for (int i = 0; i < metaField.length; i++) metaField[i] ^= 0x63;
        }
        u32le(out, metaField.length);
        out.write(metaField);
        out.write(new byte[5]);
        u32le(out, 0); // cover frame
        u32le(out, 0); // cover data

        byte[] mask = mask("demokey".getBytes(StandardCharsets.UTF_8));
        byte[] encAudio = audioPlain.clone();
        for (int i = 0; i < encAudio.length; i++) encAudio[i] ^= mask[i & 255];
        out.write(encAudio);
        return out.toByteArray();
    }

    private static byte[] mask(byte[] key) {
        int[] box = new int[256];
        for (int i = 0; i < 256; i++) box[i] = i;
        int j = 0;
        for (int i = 0; i < 256; i++) {
            j = (j + box[i] + (key[i % key.length] & 0xFF)) & 0xFF;
            int t = box[i]; box[i] = box[j]; box[j] = t;
        }
        byte[] mask = new byte[256];
        for (int i = 0; i < 256; i++) {
            int idx = (i + 1) & 0xFF;
            int a = box[idx];
            mask[i] = (byte) box[(a + box[(a + idx) & 0xFF]) & 0xFF];
        }
        return mask;
    }

    private static byte[] aesEnc(byte[] key, byte[] plain) throws Exception {
        int pad = 16 - (plain.length % 16);
        byte[] p = Arrays.copyOf(plain, plain.length + pad);
        Arrays.fill(p, plain.length, p.length, (byte) pad);
        Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
        return c.doFinal(p);
    }

    private static void u32le(OutputStream o, int v) throws Exception {
        o.write(v & 0xFF); o.write((v >>> 8) & 0xFF);
        o.write((v >>> 16) & 0xFF); o.write((v >>> 24) & 0xFF);
    }

    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError("FAILED: " + name);
    }
}
