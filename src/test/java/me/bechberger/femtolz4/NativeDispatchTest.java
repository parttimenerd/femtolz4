package me.bechberger.femtolz4;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.Arrays;
import java.util.Random;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Correctness must not depend on whether the native library or the Java code runs: every operation is
 * executed with the native path forced and with the Java path forced, on the same inputs.
 */
class NativeDispatchTest {
    private static final LZ4Factory REF = LZ4Factory.safeInstance();

    @AfterEach
    void restoreDefaults() { NativePolicy.force(null); }

    private static byte[] data(int kind, int n, long seed) {
        byte[] b = new byte[n];
        Random r = new Random(seed);
        switch (kind) {
            case 0 -> r.nextBytes(b);
            case 1 -> { }
            case 2 -> { for (int i = 0; i < n; i++) b[i] = (byte) ("abcde fgh".charAt((i * 7 + i / 5) % 9)); }
            default -> { for (int i = 0; i < n; i++) b[i] = (byte) (r.nextInt(6) == 0 ? r.nextInt(256) : (i / 3) % 17); }
        }
        return b;
    }

    private static final int[] SIZES = {0, 1, 5, 12, 13, 16, 100, 511, 512, 513, 1023, 1024, 1025, 4095, 4096, 16 * 1024, 16 * 1024 + 1, 70_000, 1 << 20};

    @Test
    void compressorsDecodeCorrectlyWithNativeAndWithJavaForced() {
        assumeTrue(LZ4.isNativeAvailable(), "needs the native library");
        for (boolean nat : new boolean[] {true, false}) {
            NativePolicy.force(nat);
            for (int kind = 0; kind < 4; kind++) for (int size : SIZES) {
                byte[] src = data(kind, size, size * 31L + kind);
                for (int level : new int[] {1, 3, 5, 8, 9}) {
                    byte[] dst = new byte[LZ4.maxCompressedLength(size)];
                    int n = LZ4.compressor(level).compress(src, 0, size, dst, 0, dst.length);
                    String ctx = "native=" + nat + " kind=" + kind + " size=" + size + " level=" + level;
                    byte[] viaRef = new byte[size];
                    REF.fastDecompressor().decompress(dst, 0, viaRef, 0, size);
                    assertArrayEquals(src, viaRef, ctx);
                    byte[] ours = new byte[size];
                    assertEquals(size, LZ4.decompress(dst, 0, n, ours, 0, size), ctx);
                    assertArrayEquals(src, ours, ctx);
                    // static entry point
                    byte[] s = LZ4.compress(src, level == 1 ? 1 : 16);
                    assertArrayEquals(src, LZ4.decompress(s, size), ctx);
                }
            }
        }
    }

    @Test
    void decodersAgreeBetweenNativeAndJavaForcedIncludingConsumedBytes() {
        assumeTrue(LZ4.isNativeAvailable(), "needs the native library");
        for (int kind = 0; kind < 4; kind++) for (int size : SIZES) {
            byte[] src = data(kind, size, size * 17L + kind);
            byte[] block = REF.highCompressor().compress(src);
            byte[] padded = Arrays.copyOf(block, block.length + 3);
            int[] fast = new int[2];
            byte[][] fastOut = new byte[2][], safeOut = new byte[2][];
            int[] safe = new int[2];
            for (int m = 0; m < 2; m++) {
                NativePolicy.force(m == 0);
                fastOut[m] = new byte[size + 4];
                fast[m] = LZ4.decompress().decompress(padded, 0, fastOut[m], 2, size);
                safeOut[m] = new byte[size + 4];
                safe[m] = LZ4.decompress(block, 0, block.length, safeOut[m], 2, size);
            }
            String ctx = "kind=" + kind + " size=" + size;
            assertEquals(block.length, fast[0], ctx);
            assertEquals(fast[0], fast[1], ctx);
            assertArrayEquals(fastOut[0], fastOut[1], ctx);
            assertEquals(size, safe[0], ctx);
            assertEquals(safe[0], safe[1], ctx);
            assertArrayEquals(safeOut[0], safeOut[1], ctx);
            assertArrayEquals(src, Arrays.copyOfRange(safeOut[0], 2, 2 + size), ctx);
        }
    }

    @Test
    void malformedInputIsRejectedTheSameWayOnBothPaths() {
        assumeTrue(LZ4.isNativeAvailable(), "needs the native library");
        byte[] src = data(3, 5000, 1);
        byte[] block = REF.highCompressor().compress(src);
        Random r = new Random(5);
        for (int it = 0; it < 3000; it++) {
            byte[] m = block.clone();
            m[r.nextInt(m.length)] = (byte) r.nextInt(256);
            boolean[] ok = new boolean[2];
            byte[][] out = new byte[2][];
            for (int mode = 0; mode < 2; mode++) {
                NativePolicy.force(mode == 0);
                out[mode] = new byte[src.length];
                try { LZ4.decompress(m, 0, m.length, out[mode], 0, src.length); ok[mode] = true; }
                catch (LZ4Exception e) { ok[mode] = false; }
            }
            assertEquals(ok[0], ok[1], "iteration " + it);
            if (ok[0]) assertArrayEquals(out[0], out[1]);
        }
    }

    @Test
    void thresholdsSelectThePathBySize() {
        assumeTrue(LZ4.isNativeAvailable(), "needs the native library");
        NativePolicy.force(true);
        assertTrue(NativePolicy.nativeFastDecode(0) && NativePolicy.nativeSafeDecode(0) && NativePolicy.nativeCompress(5, 1));
        NativePolicy.force(false);
        assertFalse(NativePolicy.nativeFastDecode(1 << 20) || NativePolicy.nativeSafeDecode(1 << 20) || NativePolicy.nativeCompress(1, 1 << 20));
        NativePolicy.force(null);
        assertFalse(NativePolicy.nativeCompress(0, 1 << 20), "chain 0 has no native implementation");
    }
}
