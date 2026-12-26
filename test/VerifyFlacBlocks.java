package com.stardust.musicconverter;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;

/**
 * Guards the FLAC metadata last-block-flag invariant:
 * exactly one block may carry the 0x80 "last" flag and it must be the final block,
 * otherwise decoders mislocate the audio frames and playback corrupts.
 * Builds a source FLAC whose LAST metadata block is a kept APPLICATION block,
 * which is precisely the case that previously leaked a stale last-flag.
 */
public class VerifyFlacBlocks {
    public static void main(String[] args) throws Exception {
        File f = File.createTempFile("ev-flac-blocks-", ".flac");
        f.delete();
        try (OutputStreamHelper out = new OutputStreamHelper(f)) {
            out.write("fLaC".getBytes("US-ASCII"));
            // STREAMINFO (type 0), not last, 34 bytes
            out.write(new byte[]{0x00, 0x00, 0x00, 0x22});
            out.write(new byte[34]);
            // APPLICATION (type 2) WITH the last flag set, 4 bytes payload
            out.write(new byte[]{(byte) 0x82, 0x00, 0x00, 0x04});
            out.write("test".getBytes("US-ASCII"));
            // fake audio frames
            out.write(new byte[]{(byte) 0xFF, (byte) 0xF8});
            out.write(new byte[100]);
        }

        NcmCore.Track t = new NcmCore.Track();
        t.format = "flac";
        t.title = "测试歌";
        t.artist = "歌手";
        t.album = "专辑";
        TagWriter.write(f, t);

        byte[] raw = Files.readAllBytes(f.toPath());
        if (raw.length < 4 || !"fLaC".equals(new String(raw, 0, 4, "US-ASCII")))
            throw new AssertionError("missing fLaC marker");
        int pos = 4, count = 0, lastFlags = 0, lastFlagIndex = -1;
        boolean hasComment = false, firstIsStreamInfo = false;
        while (pos + 4 <= raw.length) {
            int h = raw[pos] & 0xFF;
            boolean last = (h & 0x80) != 0;
            int type = h & 0x7F;
            int len = ((raw[pos + 1] & 0xFF) << 16) | ((raw[pos + 2] & 0xFF) << 8) | (raw[pos + 3] & 0xFF);
            if (count == 0) firstIsStreamInfo = (type == 0);
            if (type == 4) hasComment = true;
            if (last) { lastFlags++; lastFlagIndex = count; }
            count++;
            pos += 4 + len;
            if (last) break;
        }
        if (!firstIsStreamInfo) throw new AssertionError("first block is not STREAMINFO");
        if (!hasComment) throw new AssertionError("VORBIS_COMMENT block missing");
        if (lastFlags != 1) throw new AssertionError("expected exactly 1 last-flag, got " + lastFlags);
        if (lastFlagIndex != count - 1) throw new AssertionError("last-flag not on final block");
        f.delete();
        System.out.println("FLAC block invariant OK: blocks=" + count
                + " lastFlagOnFinal=true streamInfoFirst=true commentPresent=true");
        System.out.println("ALL FLAC BLOCK CHECKS PASSED");
    }

    static final class OutputStreamHelper implements AutoCloseable {
        private final FileOutputStream fos;
        OutputStreamHelper(File f) throws Exception { fos = new FileOutputStream(f); }
        void write(byte[] b) throws Exception { fos.write(b); }
        @Override public void close() throws java.io.IOException { fos.close(); }
    }
}