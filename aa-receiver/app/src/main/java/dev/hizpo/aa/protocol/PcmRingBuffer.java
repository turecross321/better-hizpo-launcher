package dev.hizpo.aa.protocol;

/**
 * Fixed-capacity, frame-aligned byte ring buffer for zero-allocation PCM audio jitter buffering.
 * Not thread-safe on its own; callers synchronize externally.
 */
final class PcmRingBuffer {
    private final byte[] buf;
    private final int frameBytes;
    private int readPos;
    private int writePos;
    private int size;
    private long droppedBytes;

    PcmRingBuffer(int capacityBytes, int frameBytes) {
        if (frameBytes <= 0) throw new IllegalArgumentException("frameBytes must be > 0");
        int alignedCap = (capacityBytes / frameBytes) * frameBytes;
        if (alignedCap < frameBytes) throw new IllegalArgumentException("capacity too small");
        this.buf = new byte[alignedCap];
        this.frameBytes = frameBytes;
    }

    int capacity() {
        return buf.length;
    }

    int available() {
        return size;
    }

    int availableFramesBytes() {
        return (size / frameBytes) * frameBytes;
    }

    long droppedBytes() {
        return droppedBytes;
    }

    void clear() {
        readPos = 0;
        writePos = 0;
        size = 0;
    }

    /**
     * Appends {@code len} bytes from {@code src[off..off+len)}.
     * If the ring does not have enough free space, drops the oldest frame-aligned bytes
     * to preserve channel/sample alignment and keep latency bounded.
     */
    void write(byte[] src, int off, int len) {
        if (src == null || len <= 0) return;
        if (off < 0 || off + len > src.length) {
            throw new IndexOutOfBoundsException("off=" + off + " len=" + len + " src=" + src.length);
        }
        if (len >= buf.length) {
            // Keep only the newest capacity bytes, aligned to frameBytes so channels stay in phase.
            int keep = buf.length;
            int discardFromSrc = len - keep;
            int alignedDiscard = ((discardFromSrc + frameBytes - 1) / frameBytes) * frameBytes;
            if (alignedDiscard >= len) {
                droppedBytes += size + len;
                clear();
                return;
            }
            int keepLen = len - alignedDiscard;
            droppedBytes += size + alignedDiscard;
            System.arraycopy(src, off + alignedDiscard, buf, 0, keepLen);
            readPos = 0;
            writePos = keepLen == buf.length ? 0 : keepLen;
            size = keepLen;
            return;
        }

        int overflow = (size + len) - buf.length;
        if (overflow > 0) {
            int drop = ((overflow + frameBytes - 1) / frameBytes) * frameBytes;
            if (drop > size) drop = size;
            readPos = (readPos + drop) % buf.length;
            size -= drop;
            droppedBytes += drop;
        }

        int first = Math.min(len, buf.length - writePos);
        System.arraycopy(src, off, buf, writePos, first);
        int second = len - first;
        if (second > 0) {
            System.arraycopy(src, off + first, buf, 0, second);
        }
        writePos = (writePos + len) % buf.length;
        size += len;
    }

    /**
     * Reads up to {@code maxLen} bytes (rounded down to a multiple of {@code frameBytes}) into {@code dst}.
     * Returns the number of bytes read (always a multiple of {@code frameBytes}).
     */
    int readAligned(byte[] dst, int off, int maxLen) {
        if (dst == null || maxLen < frameBytes) return 0;
        int avail = availableFramesBytes();
        int toRead = Math.min(avail, (maxLen / frameBytes) * frameBytes);
        if (toRead <= 0) return 0;
        int first = Math.min(toRead, buf.length - readPos);
        System.arraycopy(buf, readPos, dst, off, first);
        int second = toRead - first;
        if (second > 0) {
            System.arraycopy(buf, 0, dst, off + first, second);
        }
        readPos = (readPos + toRead) % buf.length;
        size -= toRead;
        return toRead;
    }
}
