package me.ag2s.umdlib.umd;

import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import me.ag2s.umdlib.domain.UmdBook;
import static org.junit.Assert.*;

public class UmdReaderTest {
    private static final String TITLE = "测试书";

    private static byte[] fixture(boolean endRecord) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[] {(byte)0x89,(byte)0x9b,(byte)0x9a,(byte)0xde,35,1,0,0,8,1,0,0});
        byte[] title = TITLE.getBytes(StandardCharsets.UTF_16LE);
        out.write(new byte[] {35,2,0,0,(byte)(5+title.length)});
        out.write(title);
        if (endRecord) {
            int size = out.size()+9;
            out.write(new byte[] {35,12,0,0,9,(byte)size,0,0,0});
        }
        return out.toByteArray();
    }

    @Test(timeout = 5000)
    public void fragmentedBookMatchesOrdinaryStreamThroughEof() throws Exception {
        for (boolean endRecord : new boolean[] {false, true}) {
            byte[] bytes = fixture(endRecord);
            InputStream fragmented = new ByteArrayInputStream(bytes) {
                @Override public synchronized int read(byte[] b, int off, int len) {
                    return super.read(b, off, Math.min(1,len));
                }
            };
            UmdBook ordinary = new UmdReader().read(new ByteArrayInputStream(bytes));
            UmdBook actual = new UmdReader().read(fragmented);
            assertEquals(TITLE, ordinary.getHeader().getTitle());
            assertEquals(ordinary.getHeader().getTitle(), actual.getHeader().getTitle());
            assertEquals(1, actual.getHeader().getUmdType());
        }
    }

    @Test(timeout = 5000)
    public void incompleteHeaderIsRejectedInsteadOfPadded() throws Exception {
        byte[] complete = fixture(false);
        for (int length=0; length<4; length++) {
            byte[] truncated=Arrays.copyOf(complete,length);
            assertThrows(EOFException.class, () -> new UmdReader().read(new ByteArrayInputStream(truncated)));
        }
    }

    @Test(timeout = 5000)
    public void incompleteTitleIsRejectedInsteadOfPadded() throws Exception {
        byte[] complete=fixture(false);
        byte[] truncated=Arrays.copyOf(complete,complete.length-2);
        assertThrows(EOFException.class, () -> new UmdReader().read(new ByteArrayInputStream(truncated)));
    }

    @Test(timeout = 5000)
    public void incompleteEndRecordIsRejected() throws Exception {
        byte[] complete=fixture(true);
        byte[] truncated=Arrays.copyOf(complete,complete.length-2);
        assertThrows(EOFException.class, () -> new UmdReader().read(new ByteArrayInputStream(truncated)));
    }

    @Test(timeout = 5000)
    public void unknownAdditionalPayloadIsSkippedBeforeReadingTheNextTitle() throws Exception {
        byte[] titleRecord = Arrays.copyOfRange(fixture(false), 12, fixture(false).length);
        for (byte[] ignored : new byte[][] {
                {35, 100, 0, 0, 5, 36, 1, 0, 0, 0, 12, 0, 0, 0, 7, 8, 9},
                {35, 14, 0, 0, 6, 0, 36, 1, 0, 0, 0, 12, 0, 0, 0, 7, 8, 9},
                {35, 13, 0, 0, 8, 7, 8, 9}}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(Arrays.copyOf(fixture(false), 12));
            out.write(ignored);
            out.write(titleRecord);
            assertEquals(TITLE, new UmdReader().read(new ByteArrayInputStream(out.toByteArray())).getHeader().getTitle());
        }
    }

    @Test(timeout = 5000)
    public void invalidSectionLengthsAreRejected() throws Exception {
        for (int length = 0; length < 5; length++) {
            byte[] bytes = {(byte) 0x89, (byte) 0x9b, (byte) 0x9a, (byte) 0xde, 35, 100, 0, 0, (byte) length};
            assertThrows(java.io.IOException.class, () -> new UmdReader().read(new ByteArrayInputStream(bytes)));
        }
        for (int length : new int[] {0, 8, Integer.MIN_VALUE, -1}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(Arrays.copyOf(fixture(false), 12));
            out.write(new byte[] {35, 100, 0, 0, 5, 36, 1, 0, 0, 0,
                (byte) length, (byte) (length >>> 8), (byte) (length >>> 16), (byte) (length >>> 24)});
            assertThrows(java.io.IOException.class, () -> new UmdReader().read(new ByteArrayInputStream(out.toByteArray())));
        }
    }

    @Test(timeout = 5000)
    public void truncatedIgnoredPayloadsAreRejected() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(Arrays.copyOf(fixture(false), 12));
        out.write(new byte[] {35, 100, 0, 0, 5, 36, 1, 0, 0, 0, 12, 0, 0, 0, 7, 8});
        assertThrows(EOFException.class, () -> new UmdReader().read(new ByteArrayInputStream(out.toByteArray())));
    }

    @Test(timeout = 5000)
    public void fixedFieldsCannotBorrowBytesFromTheNextRecord() throws Exception {
        byte[] bytes = fixture(false);
        bytes[8] = 5;
        assertThrows(java.io.IOException.class, () -> new UmdReader().read(new ByteArrayInputStream(bytes)));
    }

    @Test(timeout = 5000)
    public void contentIdAndLicensePayloadsAreConsumedWithoutDebugLogging() throws Exception {
        for (int type : new int[] {10, 241}) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(Arrays.copyOf(fixture(false), 12));
            out.write(new byte[] {35, (byte) type, 0, 0, 21});
            out.write(new byte[16]);
            byte[] complete = fixture(false);
            out.write(Arrays.copyOfRange(complete, 12, complete.length));
            assertEquals(TITLE, new UmdReader().read(new ByteArrayInputStream(out.toByteArray())).getHeader().getTitle());
        }
    }
}
