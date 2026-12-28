package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4Exception;
import me.bechberger.femtolz4.LZ4FrameInputStream;
import me.bechberger.femtolz4.LZ4FrameOutputStream;
import me.bechberger.femtolz4.LZ4Java;
import me.bechberger.femtolz4.XXHash32;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** reproducers for root causes shared with previously confirmed findings. */
class FrameAndCliEdgeCaseTest {
    private static final LZ4Factory REFERENCE = LZ4Factory.safeInstance();

    @Test
    void mainRefusesToDecompressAFileOntoItself() throws Exception {
        Path directory = Files.createTempDirectory(Path.of("target"), "main-");
        Path input = directory.resolve("segment.lz4");
        try {
            byte[] original = frame("irreplaceable JFR segment".getBytes(StandardCharsets.UTF_8));
            Files.write(input, original);
            ChildResult result = runChild("main-decompress-same-file", input.toString());
            assertAll(
                    () -> assertArrayEquals(original, Files.readAllBytes(input),
                            "decompression must not destroy its input"),
                    () -> assertNotEquals(0, result.exitCode(),
                            "same input/output path must be rejected: " + result.output()));
        } finally {
            Files.deleteIfExists(input);
            Files.deleteIfExists(directory);
        }
    }

    @Test
    void frameHeaderWithoutAnyEndMarkIsTruncationNotAnEmptyFrame() throws Exception {
        ByteArrayOutputStream headerOnly = new ByteArrayOutputStream();
        headerOnly.writeBytes(new byte[]{4, 0x22, 0x4D, 0x18, 0x60, 0x40});
        byte[] descriptor = {0x60, 0x40};
        headerOnly.write((XXHash32.hash(descriptor, 0, descriptor.length) >>> 8) & 0xFF);
        byte[] encoded = headerOnly.toByteArray();
        assertThrows(Exception.class, () -> referenceFrameDecode(encoded),
                "reference header-only truncation oracle");
        assertThrows(LZ4Exception.class, () -> femtoFrameDecode(encoded),
                "a header alone is not a complete empty frame");
    }

    @Test
    void frameRejectsCompressedBlockEndingImmediatelyAfterMatch() throws Exception {
        byte[] malformedBlock = {0x10, 0x41, 0x01, 0x00};
        byte[] encoded = singleCompressedBlockFrame(malformedBlock);
        assertThrows(Exception.class, () -> referenceFrameDecode(encoded),
                "reference frame truncation oracle");
        assertThrows(LZ4Exception.class, () -> femtoFrameDecode(encoded),
                "a frame data block must not end immediately after a match");
    }

    @Test
    void nativeBlockDecoderRejectsInputEndingImmediatelyAfterMatch() {
        assumeTrue(LZ4.isNativeAvailable());
        byte[] malformedBlock = {0x10, 0x41, 0x01, 0x00};
        byte[] destination = new byte[13];
        assertThrows(net.jpountz.lz4.LZ4Exception.class,
                () -> REFERENCE.safeDecompressor().decompress(malformedBlock, 0,
                        malformedBlock.length, new byte[13], 0, 13));
        assertThrows(LZ4Exception.class,
                () -> LZ4.decompress(malformedBlock, 0, malformedBlock.length,
                        destination, 0, destination.length));
    }

    @Test
    void reusableNativeFastJavaFallbackDoesNotAllocateHashTablesPerCall() {
        assumeTrue(LZ4.isNativeAvailable());
        byte[] source = new byte[4096];
        new Random(0x12A110C).nextBytes(source);
        byte[] repeated = "ABCDABCD".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(repeated, 0, source, 0, repeated.length);
        System.arraycopy(repeated, 0, source, 512, repeated.length);
        byte[] destination = new byte[LZ4.maxCompressedLength(source.length)];
        LZ4.Compressor compressor = LZ4.compressor(1);
        for (int i = 0; i < 32; i++) {
            compressor.compress(source, 0, source.length, destination, 0, destination.length);
        }
        var bean = ManagementFactory.getThreadMXBean();
        assertTrue(bean instanceof com.sun.management.ThreadMXBean);
        var allocated = (com.sun.management.ThreadMXBean) bean;
        long thread = Thread.currentThread().getId();
        long before = allocated.getThreadAllocatedBytes(thread);
        int calls = 16;
        for (int i = 0; i < calls; i++) {
            compressor.compress(source, 0, source.length, destination, 0, destination.length);
        }
        long perCall = (allocated.getThreadAllocatedBytes(thread) - before) / calls;
        assertTrue(perCall < 1024,
                "reusable native-handle Java fallback allocated " + perCall + " bytes/call");
    }

    @Test
    void sharedFastJavaCompressorSupportsSixteenIndependentWorkers() throws Exception {
        assertSharedCompressor(LZ4.compressJava());
    }

    @Test
    void sharedTwoWayJavaCompressorSupportsSixteenIndependentWorkers() throws Exception {
        assertSharedCompressor(new LZ4Java(0));
    }

    @Test
    void sharedChainTwoJavaCompressorSupportsSixteenIndependentWorkers() throws Exception {
        assertSharedCompressor(new LZ4Java(2));
    }

    private static void assertSharedCompressor(LZ4.Compressor shared) throws Exception {
        final int threads = 16;
        final int length = 256 * 1024;
        byte[][] inputs = new byte[threads][];
        byte[][] destinations = new byte[threads][];
        for (int i = 0; i < threads; i++) {
            inputs[i] = equalPrefixesWithDistinctTails(length, 0x12345678L + i);
            destinations[i] = new byte[shared.maxCompressedLength(length)];
        }
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        try {
            List<Callable<Void>> tasks = new ArrayList<>();
            for (int worker = 0; worker < threads; worker++) {
                final int id = worker;
                tasks.add(() -> {
                    try {
                        for (int round = 0; round < 8 && firstFailure.get() == null; round++) {
                            barrier.await();
                            int n = shared.compress(inputs[id], 0, length,
                                    destinations[id], 0, destinations[id].length);
                            byte[] restored = LZ4Java.decompressJava(
                                    Arrays.copyOf(destinations[id], n), length);
                            assertArrayEquals(inputs[id], restored, "worker=" + id + ", round=" + round);
                        }
                    } catch (Throwable failure) {
                        firstFailure.compareAndSet(null, failure);
                        barrier.reset();
                    }
                    return null;
                });
            }
            for (Future<Void> future : pool.invokeAll(tasks)) {
                try {
                    future.get();
                } catch (java.util.concurrent.ExecutionException failure) {
                    firstFailure.compareAndSet(null, failure.getCause());
                }
            }
        } finally {
            pool.shutdownNow();
        }
        if (firstFailure.get() != null) throw new AssertionError("shared compressor raced", firstFailure.get());
    }

    private static byte[] equalPrefixesWithDistinctTails(int size, long seed) {
        byte[] result = new byte[size];
        Random random = new Random(seed);
        for (int i = 0; i < size; i++) {
            result[i] = (i & 7) < 4 ? (byte) "ABCD".charAt(i & 3) : (byte) random.nextInt();
        }
        return result;
    }

    private static byte[] singleCompressedBlockFrame(byte[] block) {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.writeBytes(new byte[]{4, 0x22, 0x4D, 0x18, 0x60, 0x40});
        byte[] descriptor = {0x60, 0x40};
        frame.write((XXHash32.hash(descriptor, 0, descriptor.length) >>> 8) & 0xFF);
        writeLE32(frame, block.length);
        frame.writeBytes(block);
        writeLE32(frame, 0);
        return frame.toByteArray();
    }

    private static byte[] frame(byte[] data) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(bytes, 64 * 1024, 1)) {
            out.write(data);
        }
        return bytes.toByteArray();
    }

    private static byte[] femtoFrameDecode(byte[] encoded) throws IOException {
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(encoded))) {
            return in.readAllBytes();
        }
    }

    private static byte[] referenceFrameDecode(byte[] encoded) throws IOException {
        try (net.jpountz.lz4.LZ4FrameInputStream in =
                     new net.jpountz.lz4.LZ4FrameInputStream(new ByteArrayInputStream(encoded))) {
            return in.readAllBytes();
        }
    }

    private static void writeLE32(ByteArrayOutputStream out, int value) {
        out.write(value);
        out.write(value >>> 8);
        out.write(value >>> 16);
        out.write(value >>> 24);
    }

    /** Child entry point, public so ProcessBuilder can invoke it without Maven. */
    public static void main(String[] args) throws Exception {
        if (args[0].equals("main-decompress-same-file")) {
            me.bechberger.femtolz4.Main.main(new String[]{"decompress", args[1], args[1]});
            return;
        }
        throw new IllegalArgumentException(args[0]);
    }

    private static ChildResult runChild(String mode, String... args) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String[] command = new String[6 + args.length];
        command[0] = java;
        command[1] = "-Xmx64m";
        command[2] = "-cp";
        command[3] = System.getProperty("java.class.path");
        command[4] = FrameAndCliEdgeCaseTest.class.getName();
        command[5] = mode;
        System.arraycopy(args, 0, command, 6, args.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor();
            return new ChildResult(-1, "timed out");
        }
        String output;
        try (InputStream in = process.getInputStream()) {
            output = new String(in.readNBytes(2048), StandardCharsets.UTF_8);
        }
        return new ChildResult(process.exitValue(), output);
    }

    private record ChildResult(int exitCode, String output) {}
}
