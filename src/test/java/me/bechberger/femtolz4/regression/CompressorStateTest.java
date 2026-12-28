package me.bechberger.femtolz4.regression;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.management.ManagementFactory;
import java.util.Random;
import me.bechberger.femtolz4.*;
import org.junit.jupiter.api.Test;

/** A destination sized like lz4-java's needs no hidden copy and never overflows. */
class CompressorStateTest {

    private static long allocatedBy(Runnable r) {
        var mx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long id = Thread.currentThread().getId();
        r.run(); r.run(); // warm up
        long before = mx.getThreadAllocatedBytes(id);
        r.run();
        return mx.getThreadAllocatedBytes(id) - before;
    }

    @Test
    void referenceSizedOutputBufferDoesNotCopyThroughATemporary() {
        // lz4-java sizes its output as n + n/255 + 16: one byte less than femtolz4's own bound
        int n = 1 << 20;
        byte[] src = new byte[n];
        for (int i = 0; i < n; i++) src[i] = (byte) ((i * 31) % 17);
        byte[] dst = new byte[n + n / 255 + 16];
        for (int level : new int[] {1, 5}) {
            LZ4.Compressor c = LZ4.compressor(level);
            long bytes = allocatedBy(() -> c.compress(src, 0, n, dst, 0, dst.length));
            assertTrue(bytes < n / 2, "level " + level + " allocated " + bytes + " bytes for a 1 MiB block");
        }
    }

    @Test
    void outputNeverExceedsTheLz4BoundOnTheExactReferenceSizedBuffer() {
        Random r = new Random(11);
        int[] sizes = new int[400];
        for (int i = 0; i < 300; i++) sizes[i] = i;
        sizes[300] = 509; sizes[301] = 510; sizes[302] = 4096; sizes[303] = 65_535; sizes[304] = 70_001;
        for (int n : sizes) {
            if (n == 0 && sizes[0] != 0) continue;
            byte[] src = new byte[n];
            r.nextBytes(src);
            if (n % 3 == 0) for (int i = 0; i < n; i += 2) src[i] = 0; // some matches
            for (int level : new int[] {1, 3, 9}) {
                for (LZ4.Compressor c : new LZ4.Compressor[] {LZ4.compressor(level), LZ4.compressorJava(level)}) {
                    byte[] dst = new byte[n + n / 255 + 16];
                    int len = c.compress(src, 0, n, dst, 0, dst.length);
                    assertTrue(len >= 1 && len <= dst.length, "n=" + n + " level=" + level + " len=" + len);
                    byte[] back = new byte[n];
                    assertEquals(n, LZ4.decompress(dst, 0, len, back, 0, n));
                    assertArrayEquals(src, back, "n=" + n + " level=" + level);
                }
            }
        }
    }
}
