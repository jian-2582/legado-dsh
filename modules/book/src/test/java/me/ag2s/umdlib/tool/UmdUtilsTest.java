package me.ag2s.umdlib.tool;

import org.junit.Test;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertThrows;

public class UmdUtilsTest {
    private static final byte[] TEXT = "第一章：阅读文本。\n".repeat(2048).getBytes(StandardCharsets.UTF_8);

    @Test(timeout = 5000)
    public void roundTripsUnicodeAcrossMultipleOutputBuffers() throws Exception {
        assertArrayEquals(TEXT, UmdUtils.decompress(compress(TEXT, false)));
    }

    @Test(timeout = 5000)
    public void acceptsValidEmptyZlibStream() throws Exception {
        assertArrayEquals(new byte[0], UmdUtils.decompress(compress(new byte[0], false)));
    }

    @Test(timeout = 5000)
    public void rejectsEveryTruncatedPrefix() {
        byte[] encoded = compress(TEXT, false);
        for (int length = 0; length < encoded.length; length++) {
            byte[] truncated = Arrays.copyOf(encoded, length);
            assertThrows("Accepted truncated prefix of length " + length, DataFormatException.class,
                    () -> UmdUtils.decompress(truncated));
        }
    }

    @Test(timeout = 5000)
    public void rejectsStreamsRequiringExternalDictionary() {
        byte[] encoded = compress(TEXT, true);
        assertThrows(DataFormatException.class, () -> UmdUtils.decompress(encoded));
    }

    @Test(timeout = 5000)
    public void rejectsCorruptChecksum() {
        byte[] encoded = compress(TEXT, false);
        encoded[encoded.length - 1] ^= 0xff;
        assertThrows(DataFormatException.class, () -> UmdUtils.decompress(encoded));
    }

    @Test(timeout = 5000)
    public void rejectsInvalidZlibHeader() {
        assertThrows(DataFormatException.class, () -> UmdUtils.decompress(new byte[] {1, 2, 3, 4}));
    }

    private static byte[] compress(byte[] text, boolean dictionary) {
        Deflater deflater = new Deflater();
        try {
            if (dictionary) deflater.setDictionary("UMD test dictionary".getBytes(StandardCharsets.UTF_8));
            deflater.setInput(text);
            deflater.finish();
            byte[] output = new byte[text.length + 128];
            return Arrays.copyOf(output, deflater.deflate(output));
        } finally {
            deflater.end();
        }
    }
}
