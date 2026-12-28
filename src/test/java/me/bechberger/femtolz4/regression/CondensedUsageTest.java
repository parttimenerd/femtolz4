package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4FrameInputStream;
import me.bechberger.femtolz4.LZ4FrameOutputStream;
import me.bechberger.femtolz4.XXHash32;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** probes for the exact stream shapes used by condensed-data. */
class CondensedUsageTest {
    private static final byte[] EMPTY_DEFAULT_FRAME = emptyDefaultFrame();
    private static final byte[] COMPRESSED_DEFAULT_FRAME = compressedDefaultFrame();
    private static int childCompleted;

    @Test
    void condensedTinyWritePatternRoundTripsAtAllUsedCompressionLevels() throws Exception {
        for (int level : new int[]{1, 8, 9}) {
            ByteArrayOutputStream expected = new ByteArrayOutputStream();
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(
                    encoded, LZ4.compressorJava(level))) {
                for (int i = 0; i < 2_000_000; i++) {
                    int value = (i * 31 + i / 97) & 0xFF;
                    out.write(value);
                    expected.write(value);
                    if (i % 997 == 996) out.flush();
                }
            }
            ByteArrayOutputStream restored = new ByteArrayOutputStream();
            try (LZ4FrameInputStream in = new LZ4FrameInputStream(
                    new ByteArrayInputStream(encoded.toByteArray()), true)) {
                int b;
                while ((b = in.read()) >= 0) restored.write(b);
            }
            assertArrayEquals(expected.toByteArray(), restored.toByteArray(), "level=" + level);
        }
    }

    @Test
    void everyFlushedPrefixDecodesWhenRecoveryAddsAnEndMark() throws Exception {
        List<int[]> boundaries = new ArrayList<>();
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        LZ4FrameOutputStream out = new LZ4FrameOutputStream(encoded, LZ4.compressorJava(8));
        for (int i = 0; i < 20_000; i++) {
            int value = (i % 101 == 0) ? i : (i % 17);
            out.write(value);
            expected.write(value);
            if (i % 127 == 126 || i % 1021 == 1020) {
                out.flush();
                boundaries.add(new int[]{encoded.size(), expected.size()});
            }
        }
        out.close();
        byte[] bytes = encoded.toByteArray();
        byte[] original = expected.toByteArray();
        int consumed = 0;
        for (int[] boundary : boundaries) {
            if (boundary[0] == consumed) continue; // Two logical flushes can share one byte boundary.
            consumed = boundary[0];
            ByteArrayOutputStream recoverable = new ByteArrayOutputStream(boundary[0] + 4);
            recoverable.write(bytes, 0, boundary[0]);
            recoverable.write(new byte[4]);
            try (LZ4FrameInputStream in = new LZ4FrameInputStream(
                    new ByteArrayInputStream(recoverable.toByteArray()), true)) {
                byte[] prefix = in.readAllBytes();
                assertArrayEquals(Arrays.copyOf(original, boundary[1]), prefix,
                        "flushed prefix ending at byte " + boundary[0]);
            }
        }
    }

    @Test
    void blockingTailCanReadFlushedDataBeforeWriterCloses() throws Exception {
        PipedInputStream pipe = new PipedInputStream(16 * 1024);
        PipedOutputStream sink = new PipedOutputStream(pipe);
        LZ4FrameOutputStream out = new LZ4FrameOutputStream(sink, LZ4.compressorJava(1));
        byte[] first = "first-flushed-segment".getBytes(StandardCharsets.UTF_8);
        byte[] second = "second-segment-after-close".getBytes(StandardCharsets.UTF_8);
        out.write(first);
        out.flush();

        LZ4FrameInputStream in = new LZ4FrameInputStream(pipe, true);
        assertArrayEquals(first, in.readNBytes(first.length),
                "a flushed block must not require the writer to close first");
        out.write(second);
        out.close();
        assertArrayEquals(second, in.readAllBytes());
        assertEquals(-1, in.read());
        in.close();
    }

    @Test
    void growingTailCanReadFrameAppendedAfterTemporaryEof() throws Exception {
        byte[] first = "first".getBytes(StandardCharsets.UTF_8);
        byte[] second = "second".getBytes(StandardCharsets.UTF_8);
        Path dir = Files.createTempDirectory(Path.of("target"), "growing-tail-");
        Path file = dir.resolve("growing.lz4");
        try {
            Files.write(file, frame(first));
            try (InputStream bytes = Files.newInputStream(file);
                    LZ4FrameInputStream in = new LZ4FrameInputStream(bytes)) {
                assertArrayEquals(first, in.readAllBytes());
                assertEquals(-1, in.read());

                // FileInputStream permits reads after temporary EOF once a writer appends bytes.
                Files.write(file, frame(second), StandardOpenOption.APPEND);
                assertArrayEquals(second, in.readAllBytes(),
                        "concatenated-frame support must not latch stale file EOF");
            }
        } finally {
            Files.deleteIfExists(file);
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void referenceGrowingTailCanReadFrameAppendedAfterTemporaryEof() throws Exception {
        byte[] first = "first".getBytes(StandardCharsets.UTF_8);
        byte[] second = "second".getBytes(StandardCharsets.UTF_8);
        GrowableInputStream bytes = new GrowableInputStream(frame(first));
        net.jpountz.lz4.LZ4FrameInputStream in = new net.jpountz.lz4.LZ4FrameInputStream(bytes);
        assertArrayEquals(first, in.readAllBytes());
        assertEquals(-1, in.read());

        bytes.append(frame(second));
        assertArrayEquals(second, in.readAllBytes());
        in.close();
    }

    @Test
    void nativeCompressorCachesAreReleasedWhenShortLivedThreadsExit() throws Exception {
        assumeTrue(LZ4.isNativeAvailable(), "native library is not available in this test runtime");
        ChildResult result = runChild("native-thread-cache", "128m", "128");
        assertEquals(0, result.exitCode(), result.output());
    }

    @Test
    void oneThousandOpenReferenceReadersFitIn128MegabyteHeap() throws Exception {
        ChildResult result = runChild("reference-open-readers", "128m", "1000");
        assertEquals(0, result.exitCode(), result.output());
    }

    @ParameterizedTest
    @ValueSource(ints = {100, 1000})
    void openDefaultReadersFitIn128MegabyteHeap(int count) throws Exception {
        ChildResult result = runChild("open-readers", "128m", Integer.toString(count));
        assertEquals(0, result.exitCode(), result.output());
    }

    @Test
    void oneHundredClosedDefaultReadersDoNotRetainBlockBuffers() throws Exception {
        ChildResult result = runChild("closed-readers", "128m", "100");
        assertEquals(0, result.exitCode(), result.output());
    }

    @ParameterizedTest
    @ValueSource(ints = {100, 1000})
    void openCondensedWritersFitIn128MegabyteHeap(int count) throws Exception {
        ChildResult result = runChild("open-writers", "128m", Integer.toString(count));
        assertEquals(0, result.exitCode(), result.output());
    }

    @Test
    void oneHundredClosedCondensedWritersDoNotRetainBlockBuffers() throws Exception {
        ChildResult result = runChild("closed-writers", "128m", "100");
        assertEquals(0, result.exitCode(), result.output());
    }

    @Test
    void unclosedReadersAndWritersAreGarbageCollectableWhenUnreachable() throws Exception {
        ChildResult result = runChild("gc-unclosed", "128m", "1000");
        assertEquals(0, result.exitCode(), result.output());
    }

    /** Child entry point, public so ProcessBuilder can invoke it without Maven. */
    public static void main(String[] args) throws Exception {
        String mode = args[0];
        int count = Integer.parseInt(args[1]);
        try {
            switch (mode) {
                case "open-readers" -> readerChild(count, false);
                case "closed-readers" -> readerChild(count, true);
                case "open-writers" -> writerChild(count, false);
                case "closed-writers" -> writerChild(count, true);
                case "reference-open-readers" -> referenceReaderChild(count);
                case "native-thread-cache" -> nativeThreadCacheChild(count);
                case "gc-unclosed" -> gcChild(count);
                case "allocation-cost" -> allocationCostChild();
                default -> throw new IllegalArgumentException(mode);
            }
        } catch (OutOfMemoryError error) {
            System.out.println("OUT_OF_MEMORY mode=" + mode + " requested=" + count
                    + " completed=" + childCompleted);
            System.exit(90);
        }
    }

    private static void readerChild(int count, boolean close) throws Exception {
        List<LZ4FrameInputStream> retained = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            LZ4FrameInputStream in = new LZ4FrameInputStream(
                    new ByteArrayInputStream(close ? COMPRESSED_DEFAULT_FRAME : EMPTY_DEFAULT_FRAME), true);
            if (close) {
                if (in.readAllBytes().length != 100) throw new AssertionError("bad compressed fixture");
                in.close();
            }
            retained.add(in);
            childCompleted++;
        }
        System.out.println("created=" + retained.size() + " closed=" + close);
    }

    private static void writerChild(int count, boolean close) throws Exception {
        List<LZ4FrameOutputStream> retained = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            // This is Compression.LZ4FRAMED's MAX_COMPRESSION construction path.
            LZ4FrameOutputStream out = new LZ4FrameOutputStream(
                    OutputStream.nullOutputStream(), LZ4.compressor(LZ4.LEVEL_DEFAULT));
            if (close) {
                out.write(42);
                out.close();
            }
            retained.add(out);
            childCompleted++;
        }
        System.out.println("created=" + retained.size() + " closed=" + close);
    }

    private static void referenceReaderChild(int count) throws Exception {
        List<net.jpountz.lz4.LZ4FrameInputStream> retained = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            var in = new net.jpountz.lz4.LZ4FrameInputStream(
                    new ByteArrayInputStream(EMPTY_DEFAULT_FRAME), true);
            retained.add(in);
            childCompleted++;
        }
        System.out.println("created=" + retained.size());
    }

    private static void nativeThreadCacheChild(int count) throws Exception {
        if (!LZ4.isNativeAvailable()) {
            System.out.println("native unavailable");
            System.exit(77);
        }
        byte[] input = new byte[64 * 1024];
        new java.util.Random(0x5EED).nextBytes(input);
        byte[] compressed = new byte[LZ4.maxCompressedLength(input.length)];
        LZ4.Compressor shared = LZ4.compressor(9);
        for (int warmup = 0; warmup < 8; warmup++) {
            shared.compress(input, 0, input.length, compressed, 0, compressed.length);
        }
        System.gc();
        Thread.sleep(100);
        long baseline = residentBytes();
        for (int i = 0; i < count; i++) {
            Thread thread = new Thread(() ->
                    shared.compress(input, 0, input.length, compressed, 0, compressed.length));
            thread.start();
            thread.join();
        }
        System.gc();
        Thread.sleep(100);
        long after = residentBytes();
        long growth = after - baseline;
        System.out.println("nativeBaselineBytes=" + baseline + " nativeAfterBytes=" + after
                + " nativeGrowthBytes=" + growth + " deadThreads=" + count);
        long allowed = 8L * 1024 * 1024 + (long) count * 64 * 1024;
        if (growth > allowed) {
            throw new AssertionError("native compressor caches survived dead threads: growth="
                    + growth + " allowed=" + allowed);
        }
    }

    private static long residentBytes() throws Exception {
        Process process = new ProcessBuilder("/bin/ps", "-o", "rss=", "-p",
                Long.toString(ProcessHandle.current().pid())).redirectErrorStream(true).start();
        String output;
        try (InputStream in = process.getInputStream()) {
            output = new String(in.readNBytes(128), StandardCharsets.US_ASCII).trim();
        }
        if (process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0) {
            return Long.parseLong(output) * 1024;
        }
        throw new IOException("ps failed: " + output);
    }

    private static void gcChild(int count) throws Exception {
        for (int round = 0; round < 4; round++) {
            for (int i = 0; i < count; i++) {
                if ((i & 1) == 0) {
                    new LZ4FrameInputStream(new ByteArrayInputStream(EMPTY_DEFAULT_FRAME), true);
                } else {
                    new LZ4FrameOutputStream(OutputStream.nullOutputStream(), LZ4.compressorJava(1));
                }
            }
            System.gc();
            byte[] live = new byte[64 * 1024 * 1024];
            live[0] = 1;
            if (live[0] != 1) throw new AssertionError();
        }
    }

    private static void allocationCostChild() throws Exception {
        var bean = ManagementFactory.getThreadMXBean();
        if (!(bean instanceof com.sun.management.ThreadMXBean allocated)
                || !allocated.isThreadAllocatedMemorySupported()) {
            throw new IllegalStateException("allocation counter unavailable");
        }
        long thread = Thread.currentThread().getId();
        // Warm up class loading and ThreadMXBean accounting before measuring.
        new LZ4FrameOutputStream(OutputStream.nullOutputStream(), LZ4.compressorJava(9)).close();
        new LZ4FrameInputStream(new ByteArrayInputStream(EMPTY_DEFAULT_FRAME), true).close();
        long before = allocated.getThreadAllocatedBytes(thread);
        new LZ4FrameOutputStream(OutputStream.nullOutputStream(), LZ4.compressorJava(9)).close();
        long writer = allocated.getThreadAllocatedBytes(thread);
        new LZ4FrameInputStream(new ByteArrayInputStream(EMPTY_DEFAULT_FRAME), true).close();
        long reader = allocated.getThreadAllocatedBytes(thread);
        System.out.println("writerBytes=" + (writer - before) + " readerBytes=" + (reader - writer));
    }

    private static ChildResult runChild(String mode, String heap, String count) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process process = new ProcessBuilder(java, "-Xmx" + heap, "-cp",
                System.getProperty("java.class.path"), CondensedUsageTest.class.getName(),
                mode, count).redirectErrorStream(true).start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor();
            return new ChildResult(-1, "timed out");
        }
        String output;
        try (InputStream childOutput = process.getInputStream()) {
            output = new String(childOutput.readNBytes(2048), StandardCharsets.UTF_8);
        }
        return new ChildResult(process.exitValue(), output);
    }

    private record ChildResult(int exitCode, String output) { }

    private static byte[] frame(byte[] data) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(bytes, 64 * 1024, 1)) {
            out.write(data);
        }
        return bytes.toByteArray();
    }

    private static byte[] emptyDefaultFrame() {
        byte[] descriptor = {0x60, 0x70};
        return new byte[]{4, 0x22, 0x4D, 0x18, 0x60, 0x70,
                (byte) ((XXHash32.hash(descriptor, 0, 2) >>> 8) & 0xFF), 0, 0, 0, 0};
    }

    private static byte[] compressedDefaultFrame() {
        byte[] header = emptyDefaultFrame();
        // Four literals, an offset-one 91-byte match, and the mandatory five final literals.
        byte[] block = {0x4F, 42, 42, 42, 42, 1, 0, 72, 0x50, 42, 42, 42, 42, 42};
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(header, 0, 7); // Default-size header, without its end mark.
        frame.write(new byte[]{(byte) block.length, 0, 0, 0}, 0, 4);
        frame.write(block, 0, block.length);
        frame.write(new byte[4], 0, 4);
        return frame.toByteArray();
    }

    private static final class GrowableInputStream extends InputStream {
        private byte[] data;
        private int length;
        private int position;

        GrowableInputStream(byte[] initial) {
            data = initial.clone();
            length = initial.length;
        }

        void append(byte[] suffix) {
            if (length + suffix.length > data.length) {
                data = Arrays.copyOf(data, Math.max(length + suffix.length, data.length * 2));
            }
            System.arraycopy(suffix, 0, data, length, suffix.length);
            length += suffix.length;
        }

        @Override
        public int read() {
            return position < length ? data[position++] & 0xFF : -1;
        }

        @Override
        public int read(byte[] b, int off, int len) {
            if (len == 0) return 0;
            if (position >= length) return -1;
            int n = Math.min(len, length - position);
            System.arraycopy(data, position, b, off, n);
            position += n;
            return n;
        }
    }
}
