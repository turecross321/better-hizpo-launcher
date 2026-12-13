package dev.hizpo.aa;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Minimal, zero-dependency protobuf wire encoder and decoder for ZBT, AA Wi-Fi, and AAP v2.
 */
public final class ProtoWire {
    public static final int WIRE_VARINT = 0;
    public static final int WIRE_64 = 1;
    public static final int WIRE_LEN = 2;
    public static final int WIRE_32 = 5;

    private ProtoWire() {}

    public static final class Writer {
        private final ByteArrayOutputStream out;

        public Writer() {
            this.out = new ByteArrayOutputStream(128);
        }

        public Writer(int cap) {
            this.out = new ByteArrayOutputStream(cap);
        }

        public Writer varintField(int field, long val) {
            writeTag(field, WIRE_VARINT);
            writeVarint(val);
            return this;
        }

        public Writer boolField(int field, boolean val) {
            return varintField(field, val ? 1L : 0L);
        }

        public Writer stringField(int field, String s) {
            if (s == null) return this;
            return bytesField(field, s.getBytes(StandardCharsets.UTF_8));
        }

        public Writer bytesField(int field, byte[] b) {
            if (b == null) b = new byte[0];
            writeTag(field, WIRE_LEN);
            writeVarint(b.length);
            out.write(b, 0, b.length);
            return this;
        }

        public Writer msgField(int field, Writer sub) {
            return bytesField(field, sub.toByteArray());
        }

        public void writeTag(int field, int wire) {
            writeVarint(((long) field << 3) | (wire & 7));
        }

        public void writeVarint(long v) {
            long u = v;
            while ((u & ~0x7FL) != 0L) {
                out.write((int) ((u & 0x7FL) | 0x80L));
                u >>>= 7;
            }
            out.write((int) u);
        }

        public byte[] toByteArray() {
            return out.toByteArray();
        }
    }

    public static final class Reader {
        private final byte[] buf;
        private int pos;
        private final int end;

        public Reader(byte[] buf) {
            this(buf, 0, buf == null ? 0 : buf.length);
        }

        public Reader(byte[] buf, int off, int len) {
            this.buf = buf != null ? buf : new byte[0];
            this.pos = off;
            this.end = Math.min(this.buf.length, off + len);
        }

        public boolean hasRemaining() {
            return pos < end;
        }

        public int readTag() {
            return (int) readVarint();
        }

        public long readVarint() {
            long res = 0;
            int shift = 0;
            while (pos < end && shift < 64) {
                int b = buf[pos++] & 0xff;
                res |= (long) (b & 0x7f) << shift;
                if ((b & 0x80) == 0) return res;
                shift += 7;
            }
            return res;
        }

        public byte[] readBytes() {
            int len = (int) readVarint();
            if (len <= 0 || pos + len > end) {
                pos = end;
                return new byte[0];
            }
            byte[] b = new byte[len];
            System.arraycopy(buf, pos, b, 0, len);
            pos += len;
            return b;
        }

        public String readString() {
            byte[] b = readBytes();
            return new String(b, StandardCharsets.UTF_8);
        }

        public boolean skip(int wire) {
            switch (wire) {
                case WIRE_VARINT:
                    readVarint();
                    return true;
                case WIRE_64:
                    pos = Math.min(end, pos + 8);
                    return true;
                case WIRE_LEN: {
                    int len = (int) readVarint();
                    if (len < 0 || pos + len > end) {
                        pos = end;
                        return false;
                    }
                    pos += len;
                    return true;
                }
                case WIRE_32:
                    pos = Math.min(end, pos + 4);
                    return true;
                default:
                    pos = end;
                    return false;
            }
        }
    }
}
