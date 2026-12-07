package me.ag2s.umdlib.tool;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/** Reads complete UMD fields and tracks the bytes actually consumed. */
public class StreamReader {
    private final InputStream is;
    private long offset;
    private long size;

    public StreamReader(InputStream inputStream) throws IOException {
        this.is = Objects.requireNonNull(inputStream, "inputStream");
    }

    public long getOffset() { return offset; }
    public void setOffset(long offset) { this.offset = offset; }
    public long getSize() { return size; }
    public void setSize(long size) { this.size = size; }

    /** Record boundaries may end at EOF; data fields use the strict methods below. */
    public int readUnsignedByteOrEof() throws IOException {
        int value = is.read();
        if (value >= 0) offset++;
        return value;
    }

    public short readUint8() throws IOException {
        int value = readUnsignedByteOrEof();
        if (value < 0) throw unexpectedEnd();
        return (short) value;
    }

    public byte readByte() throws IOException {
        return (byte) readUint8();
    }

    public byte[] readBytes(int len) throws IOException {
        if (len < 0) throw new IllegalArgumentException("Length must be >= 0: " + len);
        return read(new byte[len]);
    }

    public String readHex(int len) throws IOException {
        if (len < 1) throw new IllegalArgumentException("Length must be > 0: " + len);
        return UmdUtils.toHex(readBytes(len));
    }

    public short readShort() throws IOException {
        byte[] b = readBytes(2);
        return (short) ((b[0] & 0xff) << 8 | (b[1] & 0xff));
    }

    public short readShortLe() throws IOException {
        byte[] b = readBytes(2);
        return (short) ((b[1] & 0xff) << 8 | (b[0] & 0xff));
    }

    public int readInt() throws IOException {
        byte[] b = readBytes(4);
        return (b[0] & 0xff) << 24 | (b[1] & 0xff) << 16 | (b[2] & 0xff) << 8 | (b[3] & 0xff);
    }

    public int readIntLe() throws IOException {
        byte[] b = readBytes(4);
        return (b[3] & 0xff) << 24 | (b[2] & 0xff) << 16 | (b[1] & 0xff) << 8 | (b[0] & 0xff);
    }

    public void skip(int len) throws IOException {
        if (len < 0) throw new IllegalArgumentException("Length must be >= 0: " + len);
        long remaining = len;
        while (remaining > 0) {
            long skipped = is.skip(remaining);
            if (skipped > 0) {
                offset += skipped;
                remaining -= skipped;
            } else {
                readByte();
                remaining--;
            }
        }
    }

    public byte[] read(byte[] b) throws IOException {
        return read(b, 0, b.length);
    }

    public byte[] read(byte[] b, int off, int len) throws IOException {
        if (off < 0 || len < 0 || off > b.length - len) throw new IndexOutOfBoundsException();
        int consumed = 0;
        while (consumed < len) {
            int count = is.read(b, off + consumed, len - consumed);
            if (count < 0) throw unexpectedEnd();
            if (count == 0) {
                // Some stream adapters return zero temporarily; make progress without spinning.
                b[off + consumed] = readByte();
                consumed++;
            } else {
                offset += count;
                consumed += count;
            }
        }
        return b;
    }

    private EOFException unexpectedEnd() {
        return new EOFException("Unexpected end of UMD input at byte " + offset);
    }
}
