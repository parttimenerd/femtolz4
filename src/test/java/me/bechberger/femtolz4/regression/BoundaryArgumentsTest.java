package me.bechberger.femtolz4.regression;

import static org.junit.jupiter.api.Assertions.*;

import java.util.*;
import java.util.concurrent.*;
import me.bechberger.femtolz4.*;
import org.junit.jupiter.api.Test;

/** Arguments at the exact limits, and one shared handle under contention. */
class BoundaryArgumentsTest {

    private static byte[] data(int n) {
        byte[] b = new byte[n];
        Random r = new Random(n);
        for (int i = 0; i < n; i++) b[i] = (byte) (r.nextInt(5) == 0 ? r.nextInt(256) : i % 9);
        return b;
    }

    @Test
    void compressAtTheExactLimits() {
        for (int n : new int[] {0, 1, 4, 11, 12, 13, 64, 300, 5000}) {
            byte[] src = data(n);
            for (int level : new int[] {1, 5, 9}) {
                for (LZ4.Compressor c : new LZ4.Compressor[] {LZ4.compressor(level), LZ4.compressorJava(level)}) {
                    byte[] big = new byte[LZ4.maxCompressedLength(n) + 8];
                    int len = c.compress(src, 0, n, big, 3, big.length - 3);
                    assertTrue(len >= 1);
                    // off + len == array length on the source side (srcOff == src.length when empty)
                    byte[] padded = new byte[n + 7];
                    System.arraycopy(src, 0, padded, 7, n);
                    byte[] out = new byte[LZ4.maxCompressedLength(n)];
                    assertEquals(len, c.compress(padded, 7, n, out, 0, out.length), "n=" + n);
                    // maxDestLen == needed: fits; needed - 1: LZ4Exception and nothing written
                    byte[] exact = new byte[len];
                    assertEquals(len, c.compress(src, 0, n, exact, 0, len));
                    byte[] tight = new byte[len - 1 + 2];
                    Arrays.fill(tight, (byte) 0x77);
                    assertThrows(LZ4Exception.class, () -> c.compress(src, 0, n, tight, 1, len - 1), "n=" + n);
                    for (byte b : tight) assertEquals(0x77, b, "dst touched on failure, n=" + n);
                    // dstOff + maxDestLen beyond the array, negative values, null
                    assertThrows(IndexOutOfBoundsException.class, () -> c.compress(src, 0, n, exact, 1, len));
                    assertThrows(IndexOutOfBoundsException.class, () -> c.compress(src, 0, n, exact, 0, -1));
                    assertThrows(IndexOutOfBoundsException.class, () -> c.compress(src, n + 1, 0, exact, 0, len));
                    assertThrows(IndexOutOfBoundsException.class, () -> c.compress(src, 1, n, exact, 0, len));
                    assertThrows(NullPointerException.class, () -> c.compress(null, 0, 0, exact, 0, len));
                    assertThrows(NullPointerException.class, () -> c.compress(src, 0, n, null, 0, len));
                }
            }
        }
    }

    @Test
    void decompressAtTheExactLimits() {
        for (int n : new int[] {0, 1, 12, 13, 300, 5000}) {
            byte[] src = data(n);
            byte[] comp = LZ4.compress(src);
            byte[] exact = new byte[n];
            assertEquals(n, LZ4.decompress(comp, 0, comp.length, exact, 0, n));
            assertArrayEquals(src, exact);
            byte[] roomy = new byte[n + 5];
            assertEquals(n, LZ4.decompress(comp, 0, comp.length, roomy, 5, n));
            if (n > 0) {
                assertThrows(LZ4Exception.class, () -> LZ4.decompress(comp, 0, comp.length, new byte[n - 1], 0, n - 1));
            }
            assertThrows(IndexOutOfBoundsException.class, () -> LZ4.decompress(comp, 0, comp.length, exact, 1, n));
            assertThrows(IndexOutOfBoundsException.class, () -> LZ4.decompress(comp, 0, comp.length + 1, exact, 0, n));
            assertThrows(IndexOutOfBoundsException.class, () -> LZ4.decompress(comp, comp.length + 1, 0, exact, 0, n));
            assertThrows(LZ4Exception.class, () -> LZ4.decompress(comp, comp.length, 0, exact, 0, n));
            // fast handle: exact size, source offset at the very start of the block, trailing bytes
            for (LZ4.Decompressor d : new LZ4.Decompressor[] {LZ4.decompress(), LZ4.decompressJava()}) {
                byte[] withTail = Arrays.copyOf(comp, comp.length + 3);
                byte[] out = new byte[n];
                assertEquals(comp.length, d.decompress(withTail, 0, out, 0, n));
                assertArrayEquals(src, out);
                assertThrows(IndexOutOfBoundsException.class, () -> d.decompress(comp, comp.length + 1, new byte[n], 0, n));
                assertThrows(IndexOutOfBoundsException.class, () -> d.decompress(comp, 0, new byte[n], 1, n));
                assertThrows(LZ4Exception.class, () -> d.decompress(comp, 0, new byte[n + 1], 0, n + 1));
            }
        }
    }

    @Test
    void oneSharedHandleSurvivesManyThreadsAcrossAllPaths() throws Exception {
        LZ4.Compressor shared = LZ4.compressorJava(5);
        LZ4.Compressor sharedNative = LZ4.compressor(5);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < 8; t++) {
            final int seed = t;
            fs.add(pool.submit(() -> {
                for (int i = 0; i < 300; i++) {
                    byte[] src = data(50 + (seed * 997 + i * 31) % 20_000);
                    for (LZ4.Compressor c : new LZ4.Compressor[] {shared, sharedNative}) {
                        byte[] dst = new byte[LZ4.maxCompressedLength(src.length)];
                        int n = c.compress(src, 0, src.length, dst, 0, dst.length);
                        byte[] back = new byte[src.length];
                        LZ4.decompress(dst, 0, n, back, 0, src.length);
                        assertArrayEquals(src, back);
                    }
                    byte[] viaStatic = LZ4.compress(src, 2 + (i % 40));
                    assertArrayEquals(src, LZ4.decompress(viaStatic, src.length));
                }
                return null;
            }));
        }
        for (Future<?> f : fs) f.get(120, TimeUnit.SECONDS);
        pool.shutdownNow();
    }
}
