package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4Java;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** tiny-block allocation/performance and shared-compressor probes. */
class SmallBlockAndSharingTest {
    private static volatile int sink;

    @FunctionalInterface
    private interface BlockCompressor {
        int compress(byte[] src, int srcOff, int srcLen, byte[] dst, int dstOff, int maxDestLen);
    }

    @Test
    void sharedHighJavaCompressorSupportsSixteenIndependentWorkers() throws Exception {
        LZ4.Compressor shared = LZ4.compressorJava(9);
        assertSharedHighCompressor(shared::compress, shared.maxCompressedLength(256 * 1024));
    }

    @Test
    void sharedNativeHighCompressorSupportsSixteenIndependentWorkers() throws Exception {
        assumeTrue(LZ4.isNativeAvailable());
        LZ4.Compressor shared = LZ4.compressor(9);
        assertSharedHighCompressor(shared::compress, shared.maxCompressedLength(256 * 1024));
    }

    @Test
    void referenceSharedHighCompressorSupportsSixteenIndependentWorkers() throws Exception {
        var shared = LZ4Factory.safeInstance().highCompressor();
        assertSharedHighCompressor(shared::compress, shared.maxCompressedLength(256 * 1024));
    }

    private static void assertSharedHighCompressor(BlockCompressor shared, int maxCompressedLength)
            throws Exception {
        final int threads = 16;
        final int length = 256 * 1024;
        byte[][] inputs = new byte[threads][];
        byte[][] destinations = new byte[threads][];
        for (int i = 0; i < threads; i++) {
            inputs[i] = equalPrefixesWithDistinctTails(length, 0x12345678L + i);
            destinations[i] = new byte[maxCompressedLength];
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
                        for (int round = 0; round < 4 && firstFailure.get() == null; round++) {
                            barrier.await();
                            int n = shared.compress(inputs[id], 0, length,
                                    destinations[id], 0, destinations[id].length);
                            byte[] restored = LZ4Java.decompressJava(
                                    Arrays.copyOf(destinations[id], n), length);
                            assertArrayEquals(inputs[id], restored, "worker=" + id + ", round=" + round);
                        }
                    } catch (Throwable failure) {
                        firstFailure.compareAndSet(null, failure);
                        barrier.reset(); // Do not leave the surviving workers stuck at the next round.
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

    @Test
    void documentedNoAllocationOffsetOverloadDoesNotAllocateTablesPerCall() {
        byte[] source = new byte[100];
        byte[] destination = new byte[LZ4.maxCompressedLength(source.length)];
        for (int i = 0; i < 32; i++) {
            LZ4Java.compressJava(source, 0, source.length, destination, 0, 256);
        }
        var bean = ManagementFactory.getThreadMXBean();
        assertTrue(bean instanceof com.sun.management.ThreadMXBean);
        var allocated = (com.sun.management.ThreadMXBean) bean;
        long thread = Thread.currentThread().getId();
        long before = allocated.getThreadAllocatedBytes(thread);
        int calls = 16;
        for (int i = 0; i < calls; i++) {
            sink ^= LZ4Java.compressJava(source, 0, source.length, destination, 0, 256);
        }
        long perCall = (allocated.getThreadAllocatedBytes(thread) - before) / calls;
        System.out.println("documented-no-allocation bytes/call=" + perCall);
        assertTrue(perCall < 1024,
                "offset overload documented as no-allocation allocated " + perCall + " bytes/call");
    }

    @Test
    void tinyLiteralOnlyHighCompressionHasNoFullHashTableCliff() {
        LZ4.Compressor compressor = LZ4.compressorJava(9);
        byte[] six = new byte[6];
        byte[] ten = new byte[10];
        byte[] destination = new byte[LZ4.maxCompressedLength(ten.length)];
        int calls = 20_000;
        for (int i = 0; i < 1000; i++) {
            sink ^= compressor.compress(six, 0, six.length, destination, 0, destination.length);
            sink ^= compressor.compress(ten, 0, ten.length, destination, 0, destination.length);
        }
        long sixNanos = measureTinyCalls(compressor, six, destination, calls);
        long tenNanos = measureTinyCalls(compressor, ten, destination, calls);
        double ratio = (double) tenNanos / sixNanos;
        System.out.println("tiny literal calls=" + calls + " sixNs=" + sixNanos
                + " tenNs=" + tenNanos + " ratio=" + ratio);
        assertTrue(tenNanos < sixNanos * 4, "four more literals cost " + ratio + "x");
    }

    private static long measureTinyCalls(LZ4.Compressor compressor, byte[] source,
                                         byte[] destination, int calls) {
        long start = System.nanoTime();
        for (int i = 0; i < calls; i++) {
            sink ^= compressor.compress(source, 0, source.length, destination, 0, destination.length);
        }
        return System.nanoTime() - start;
    }

    private static byte[] equalPrefixesWithDistinctTails(int size, long seed) {
        byte[] result = new byte[size];
        Random random = new Random(seed);
        for (int i = 0; i < size; i++) {
            result[i] = (i & 7) < 4 ? (byte) "ABCD".charAt(i & 3) : (byte) random.nextInt();
        }
        return result;
    }
}
