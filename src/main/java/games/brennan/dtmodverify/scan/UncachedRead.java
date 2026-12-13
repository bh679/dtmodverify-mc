package games.brennan.dtmodverify.scan;

import com.sun.nio.file.ExtendedOpenOption;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Reads a file past the operating system's file cache ({@code O_DIRECT} on Linux, {@code F_NOCACHE}
 * on macOS, {@code FILE_FLAG_NO_BUFFERING} on Windows, via {@link ExtendedOpenOption#DIRECT}), so a
 * re-hash sees the bytes on disk rather than a cached copy that may have gone bad in memory.
 *
 * <p>Direct I/O needs every read to start at a block boundary into a block-aligned buffer of a
 * whole number of blocks. Sequential reads of one such buffer keep the file position aligned; only
 * the last read at end of file comes back short, which direct I/O allows.</p>
 *
 * <p>Not every platform or file system supports it. {@link #open} then throws, and the caller falls
 * back to an ordinary read — this class never decides that a file cannot be hashed.</p>
 */
final class UncachedRead {

    /** Bytes per read, before rounding to the block size. */
    static final int CHUNK = 1 << 20;

    private UncachedRead() {}

    /**
     * An input stream over {@code file} that bypasses the file cache.
     *
     * @throws UnsupportedOperationException when the JDK or platform has no direct I/O
     * @throws IOException                   when the file system refuses it, or the file cannot be opened
     */
    static InputStream open(Path file) throws IOException {
        long block = Files.getFileStore(file).getBlockSize();
        if (block <= 0 || block > CHUNK) throw new IOException("unusable block size " + block);
        FileChannel ch = FileChannel.open(file, StandardOpenOption.READ, ExtendedOpenOption.DIRECT);
        try {
            ByteBuffer raw = ByteBuffer.allocateDirect(CHUNK + (int) block);
            ByteBuffer buf = raw.alignedSlice((int) block);
            int usable = (int) (buf.capacity() / block * block);
            return new DirectStream(ch, buf, usable);
        } catch (RuntimeException e) {
            ch.close();
            throw e;
        }
    }

    /** Sequential whole-buffer reads, handed out a slice at a time. */
    private static final class DirectStream extends InputStream {
        private final FileChannel ch;
        private final ByteBuffer buf;
        private final int usable;
        private boolean eof;

        DirectStream(FileChannel ch, ByteBuffer buf, int usable) {
            this.ch = ch;
            this.buf = buf;
            this.usable = usable;
            buf.limit(0);
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] dst, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (!buf.hasRemaining() && !fill()) return -1;
            int n = Math.min(len, buf.remaining());
            buf.get(dst, off, n);
            return n;
        }

        /** Refill the buffer from the channel; false at end of file. */
        private boolean fill() throws IOException {
            if (eof) return false;
            buf.clear().limit(usable);
            int want = buf.remaining();
            int r = ch.read(buf);
            // A short read can only be the end of the file; reading on from there would start off a
            // block boundary, which direct I/O refuses, so stop rather than ask again.
            if (r < want) eof = true;
            buf.flip();
            return r > 0;
        }

        @Override
        public void close() throws IOException {
            ch.close();
        }
    }
}
