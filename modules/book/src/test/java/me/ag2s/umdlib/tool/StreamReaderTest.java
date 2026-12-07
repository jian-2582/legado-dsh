package me.ag2s.umdlib.tool;

import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.InputStream;
import static org.junit.Assert.*;

public class StreamReaderTest {
    private static InputStream fragmented(byte[] bytes) {
        return new ByteArrayInputStream(bytes) {
            @Override public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, 1));
            }
        };
    }

    @Test(timeout = 5000)
    public void primitivesSurviveFragmentedReads() throws Exception {
        StreamReader r = new StreamReader(fragmented(new byte[] {1,2,3,4,5,6,7,8,9,10,11,12,(byte)255,(byte)254}));
        assertEquals(0x01020304, r.readInt());
        assertEquals(0x08070605, r.readIntLe());
        assertEquals(0x090a, r.readShort());
        assertEquals(0x0c0b, r.readShortLe());
        assertEquals(255, r.readUint8());
        assertEquals(-2, r.readByte());
        assertEquals(14, r.getOffset());
    }

    @Test(timeout = 5000)
    public void truncationThrowsAndCountsOnlyConsumedBytes() throws Exception {
        StreamReader r = new StreamReader(fragmented(new byte[] {1, 2}));
        assertThrows(EOFException.class, r::readIntLe);
        assertEquals(2, r.getOffset());
        assertThrows(EOFException.class, r::readByte);
        assertEquals(2, r.getOffset());
    }

    @Test
    public void emptyReadsAndRangesPreserveTheInput() throws Exception {
        StreamReader r = new StreamReader(fragmented(new byte[] {4, 5, 6}));
        assertArrayEquals(new byte[0], r.readBytes(0));
        assertThrows(IndexOutOfBoundsException.class, () -> r.read(new byte[2], 1, Integer.MAX_VALUE));
        assertThrows(IllegalArgumentException.class, () -> r.readBytes(-1));
        assertThrows(IllegalArgumentException.class, () -> r.skip(-1));
        assertEquals(0, r.getOffset());
        byte[] result = {9, 9, 9, 9, 9};
        assertSame(result, r.read(result, 1, 3));
        assertArrayEquals(new byte[] {9, 4, 5, 6, 9}, result);
        assertEquals(3, r.getOffset());
    }

    @Test(timeout = 5000)
    public void zeroProgressBulkReadsUseSingleByteFallback() throws Exception {
        StreamReader r = new StreamReader(new ByteArrayInputStream(new byte[] {1, 2, 3}) {
            @Override public synchronized int read(byte[] b, int off, int len) { return 0; }
        });
        assertArrayEquals(new byte[] {1, 2, 3}, r.readBytes(3));
        assertThrows(EOFException.class, () -> r.readBytes(1));
        assertEquals(3, r.getOffset());
    }

    @Test(timeout = 5000)
    public void skipHandlesStreamsThatCannotSkip() throws Exception {
        StreamReader r = new StreamReader(new ByteArrayInputStream(new byte[] {1, 2, 3}) {
            @Override public synchronized long skip(long n) { return 0; }
        });
        r.skip(2);
        assertEquals(3, r.readUint8());
        assertThrows(EOFException.class, () -> r.skip(1));
        assertEquals(3, r.getOffset());
    }

    @Test(timeout = 5000)
    public void skipTracksOffsetsBeyondTwoGiBWithoutAllocatingTheSkippedContent() throws Exception {
        StreamReader r = new StreamReader(new InputStream() {
            private long remaining = (long)Integer.MAX_VALUE + 5;
            @Override public int read() { if (remaining == 0) return -1; remaining--; return 0; }
            @Override public long skip(long n) {
                long count = Math.min(n, remaining); remaining -= count; return count;
            }
        });
        r.skip(Integer.MAX_VALUE);
        r.skip(4);
        assertEquals((long)Integer.MAX_VALUE + 4, r.getOffset());
        assertThrows(EOFException.class, () -> r.skip(2));
        assertEquals((long)Integer.MAX_VALUE + 5, r.getOffset());
    }

    @Test
    public void optionalRecordMarkerDoesNotInventBytesAtEof() throws Exception {
        StreamReader r = new StreamReader(new ByteArrayInputStream(new byte[] {(byte)255}));
        assertEquals(255, r.readUnsignedByteOrEof());
        assertEquals(-1, r.readUnsignedByteOrEof());
        assertEquals(-1, r.readUnsignedByteOrEof());
        assertEquals(1, r.getOffset());
    }
}
