package me.bechberger.femtolz4.regression;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import me.bechberger.femtolz4.*;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Test;

/** One compressor instance shared by many threads: correct, parallel (no instance lock) and bounded in memory. */
class CompressorSharingTest {
    private static final LZ4Factory REF = LZ4Factory.safeInstance();
    /** Table families: 2-way fast, fast, chain 2 (unrolled), deeper chains. */
    private static final int[] FAMILIES = {0, 1, 2, 5, 256};

    private static byte[] data(int n, long seed) {
        byte[] b = new byte[n];
        Random r = new Random(seed);
        for (int i = 0; i < n; i++) b[i] = (byte) (r.nextInt(6) == 0 ? r.nextInt(256) : (i / 3) % 17);
        return b;
    }

    private static void roundTrip(LZ4.Compressor c, byte[] src) {
        byte[] dst = new byte[LZ4.maxCompressedLength(src.length)];
        int n = c.compress(src, 0, src.length, dst, 0, dst.length);
        byte[] viaRef = new byte[src.length];
        REF.fastDecompressor().decompress(dst, 0, viaRef, 0, src.length);
        assertArrayEquals(src, viaRef, "reference decoder disagrees");
        byte[] ours = new byte[src.length];
        assertEquals(src.length, LZ4.decompress(dst, 0, n, ours, 0, src.length));
        assertArrayEquals(src, ours);
    }

    @Test
    void sharedInstanceOfEveryTableFamilyDecodesCorrectlyUnderSixteenThreads() throws Exception {
        for (int chain : FAMILIES) {
            LZ4Java shared = new LZ4Java(chain);
            ExecutorService pool = Executors.newFixedThreadPool(16);
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < 16; t++) {
                final int seed = t;
                fs.add(pool.submit(() -> {
                    for (int i = 0; i < 150; i++) roundTrip(shared, data(13 + (seed * 7919 + i * 977) % 30_000, seed * 1000L + i));
                    return null;
                }));
            }
            for (Future<?> f : fs) f.get(120, TimeUnit.SECONDS);
            pool.shutdownNow();
        }
    }

    private static double throughput(List<? extends LZ4.Compressor> perThread, int threads, byte[] src) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads), go = new CountDownLatch(1);
        List<Future<Long>> fs = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            LZ4.Compressor c = perThread.get(t);
            fs.add(pool.submit(() -> {
                byte[] dst = new byte[LZ4.maxCompressedLength(src.length)];
                for (int i = 0; i < 50; i++) c.compress(src, 0, src.length, dst, 0, dst.length); // warm up
                ready.countDown();
                go.await();
                long t0 = System.nanoTime();
                for (int i = 0; i < 400; i++) c.compress(src, 0, src.length, dst, 0, dst.length);
                return System.nanoTime() - t0;
            }));
        }
        ready.await();
        go.countDown();
        long worst = 0;
        for (Future<Long> f : fs) worst = Math.max(worst, f.get(300, TimeUnit.SECONDS));
        pool.shutdownNow();
        return threads * 400.0 * src.length / worst; // bytes per ns, whole machine
    }

    @Test
    void oneSharedInstanceScalesLikeSeparateInstances() throws Exception {
        int threads = Math.min(16, Runtime.getRuntime().availableProcessors());
        assumeTrue(threads >= 4, "needs at least 4 cores");
        byte[] src = data(64 * 1024, 5);
        for (int chain : new int[] {1, 5}) {
            double best = 0;
            double shared = 0, separate = 0;
            for (int attempt = 0; attempt < 3; attempt++) {
                LZ4Java one = new LZ4Java(chain);
                shared = throughput(Collections.nCopies(threads, one), threads, src);
                List<LZ4Java> many = new ArrayList<>();
                for (int i = 0; i < threads; i++) many.add(new LZ4Java(chain));
                separate = throughput(many, threads, src);
                best = Math.max(best, shared / separate);
                if (best >= 0.6) break;
            }
            System.out.printf("chain=%d threads=%d shared/separate = %.2f (last shared %.3f GB/s, separate %.3f GB/s)%n",
                    chain, threads, best, shared, separate);
            assertTrue(best >= 0.6, "chain " + chain + ": a shared instance reaches only " + best + " of separate instances");
        }
    }

    private static long usedHeapMiB() {
        for (int i = 0; i < 3; i++) { System.gc(); try { Thread.sleep(50); } catch (InterruptedException e) { } }
        Runtime rt = Runtime.getRuntime();
        return (rt.totalMemory() - rt.freeMemory()) >> 20;
    }

    @Test
    void manyShortLivedThreadsLeaveNothingBehind() throws Exception {
        LZ4Java shared = new LZ4Java(5);
        byte[] src = data(70_000, 9);
        long before = usedHeapMiB();
        AtomicInteger done = new AtomicInteger();
        for (int batch = 0; batch < 100; batch++) {
            List<Thread> ts = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                Thread t = new Thread(() -> {
                    byte[] dst = new byte[LZ4.maxCompressedLength(src.length)];
                    shared.compress(src, 0, src.length, dst, 0, dst.length);
                    LZ4.compress(src, 0, src.length, dst, 0, 5);
                    done.incrementAndGet();
                });
                ts.add(t);
                t.start();
            }
            for (Thread t : ts) t.join();
        }
        assertEquals(10_000, done.get());
        long after = usedHeapMiB();
        assertTrue(after - before < 48, "heap grew by " + (after - before) + " MiB after 10 000 short-lived threads");
    }

    @Test
    void retainedTablesAreBoundedWhileManyThreadsAreAlive() throws Exception {
        byte[] src = data(70_000, 11);
        long before = usedHeapMiB();
        int threads = 200;
        CountDownLatch compressed = new CountDownLatch(threads), release = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            Thread t = new Thread(() -> {
                byte[] dst = new byte[LZ4.maxCompressedLength(src.length)];
                LZ4.compress(src, 0, src.length, dst, 0, 5);
                compressed.countDown();
                try { release.await(); } catch (InterruptedException e) { }
            });
            ts.add(t);
            t.start();
        }
        compressed.await();
        long during = usedHeapMiB();
        release.countDown();
        for (Thread t : ts) t.join();
        assertTrue(during - before < 96, "200 live threads that compressed once retain " + (during - before)
                + " MiB (one table set per thread would be ~150 MiB)");
    }

    @Test
    void tenThousandVirtualThreadsShareOneInstance() throws Exception {
        Method factory;
        try {
            factory = Executors.class.getMethod("newVirtualThreadPerTaskExecutor");
        } catch (NoSuchMethodException e) {
            assumeTrue(false, "virtual threads need JDK 21");
            return;
        }
        LZ4Java shared = new LZ4Java(1);
        LZ4Java sharedHigh = new LZ4Java(9);
        long before = usedHeapMiB();
        ExecutorService vt = (ExecutorService) factory.invoke(null);
        try {
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < 10_000; i++) {
                final int seed = i;
                fs.add(vt.submit(() -> {
                    byte[] src = data(2000 + seed % 5000, seed);
                    roundTrip(seed % 2 == 0 ? shared : sharedHigh, src);
                    return null;
                }));
            }
            for (Future<?> f : fs) f.get(300, TimeUnit.SECONDS);
        } finally {
            vt.shutdown();
        }
        assertTrue(usedHeapMiB() - before < 64, "virtual threads retained memory");
    }

    @Test
    void nestedBorrowOnTheSameThreadGetsASecondWorker() throws Exception {
        Method borrow = Class.forName("me.bechberger.femtolz4.LZ4Java").getDeclaredMethod("borrowWorker", int.class);
        Method release = Class.forName("me.bechberger.femtolz4.LZ4Java").getDeclaredMethod("releaseWorker", int.class, LZ4Java.class);
        borrow.setAccessible(true);
        release.setAccessible(true);
        for (int chain : FAMILIES) {
            Object a = borrow.invoke(null, chain);
            Object b = borrow.invoke(null, chain);
            assertNotSame(a, b, "a second borrow while the first worker is in use must not hand it out again");
            release.invoke(null, chain, a);
            release.invoke(null, chain, b);
            Object c = borrow.invoke(null, chain);
            assertTrue(c == a || c == b, "released workers are reused");
            release.invoke(null, chain, c);
        }
    }

    @Test
    void failedCompressionReturnsItsTablesInAUsableState() {
        LZ4Java c = new LZ4Java(5);
        byte[] src = data(5000, 3);
        for (int i = 0; i < 20; i++) {
            // a destination that is too small makes the encoder fail half way (LZ4Exception from the limit check)
            assertThrows(RuntimeException.class, () -> c.compress(src, 0, src.length, new byte[20], 0, 20));
            roundTrip(c, src);
        }
    }

    @Test
    void outputDoesNotDependOnWhichChainDepthUsedTheTablesBefore() {
        byte[] src = data(60_000, 21);
        int[] depths = {3, 256, 4, 64, 2, 9, 256};
        byte[][] first = new byte[depths.length][];
        for (int i = 0; i < depths.length; i++) {
            first[i] = compressed(new LZ4Java(depths[i]), src);
        }
        // a second round goes through workers that have been used with other depths
        for (int round = 0; round < 3; round++) {
            for (int i = depths.length - 1; i >= 0; i--) {
                assertArrayEquals(first[i], compressed(new LZ4Java(depths[i]), src), "depth " + depths[i] + " after other depths");
            }
        }
        assertTrue(first[1].length < first[0].length, "depth 256 must compress better than depth 3");
    }

    private static byte[] compressed(LZ4.Compressor c, byte[] src) {
        byte[] dst = new byte[LZ4.maxCompressedLength(src.length)];
        int n = c.compress(src, 0, src.length, dst, 0, dst.length);
        return Arrays.copyOf(dst, n);
    }
}
