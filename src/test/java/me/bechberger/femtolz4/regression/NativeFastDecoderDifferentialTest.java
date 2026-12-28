package me.bechberger.femtolz4.regression;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.reflect.Method;
import java.util.*;
import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4Exception;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The fast decompressor handles go through a native entry that stops at originalLen, ignores
 * trailing source bytes and returns the compressed bytes consumed. Differential: native entry vs the
 * Java decoder (LZ4.decompressJava()) vs the public handle vs the reference lz4-java fast decoder.
 */
class NativeFastDecoderDifferentialTest {
    private static final LZ4Factory REF = LZ4Factory.safeInstance();
    private static Method nativeFast;
    private static boolean available;

    @BeforeAll
    static void load() throws Exception {
        Class<?> c = Class.forName("me.bechberger.femtolz4.NativeLZ4");
        var f = c.getDeclaredField("AVAILABLE");
        f.setAccessible(true);
        available = f.getBoolean(null);
        if (available) {
            nativeFast = c.getDeclaredMethod("decompressFast",
                    byte[].class, int.class, int.class, byte[].class, int.class, int.class);
            nativeFast.setAccessible(true);
        }
    }

    private static int nat(byte[] src, int so, int sl, byte[] dst, int dof, int dl) throws Exception {
        return (int) nativeFast.invoke(null, src, so, sl, dst, dof, dl);
    }

    private static List<byte[]> corpora() {
        Random r = new Random(42);
        List<byte[]> l = new ArrayList<>();
        for (int n : new int[] {0, 1, 5, 12, 13, 17, 100, 1000, 70_000, 1 << 20}) {
            byte[] rnd = new byte[n]; r.nextBytes(rnd); l.add(rnd);
            byte[] rep = new byte[n]; for (int i = 0; i < n; i++) rep[i] = (byte) (i % 7); l.add(rep);
            byte[] txt = new byte[n]; for (int i = 0; i < n; i++) txt[i] = (byte) ('a' + (i * 31 + i / 13) % 5); l.add(txt);
        }
        return l;
    }

    @Test
    void nativeEntryMatchesJavaAndReferenceOnValidBlocksWithTrailingBytesAndOffsets() throws Exception {
        assumeTrue(available, "needs the native library");
        LZ4.Decompressor java = LZ4.decompressJava();
        LZ4.Decompressor handle = LZ4.decompress();
        for (byte[] orig : corpora()) {
            for (boolean high : new boolean[] {false, true}) {
                byte[] block = high ? REF.highCompressor().compress(orig) : REF.fastCompressor().compress(orig);
                byte[] ref = new byte[orig.length];
                int consumed = REF.fastDecompressor().decompress(block, 0, ref, 0, orig.length);
                assertArrayEquals(orig, ref);
                for (int trailing : new int[] {0, 1, 7}) {
                    for (int pad : new int[] {0, 3}) {
                        byte[] src = new byte[pad + block.length + trailing];
                        Arrays.fill(src, (byte) 0x5A);
                        System.arraycopy(block, 0, src, pad, block.length);
                        for (int dpad : new int[] {0, 5}) {
                            String ctx = "len=" + orig.length + " high=" + high + " trail=" + trailing
                                    + " pad=" + pad + " dpad=" + dpad;
                            byte[] d1 = new byte[dpad + orig.length + 4];
                            int n = nat(src, pad, src.length - pad, d1, dpad, orig.length);
                            assertEquals(consumed, n, "native consumed " + ctx);
                            assertArrayEquals(orig, Arrays.copyOfRange(d1, dpad, dpad + orig.length), ctx);
                            byte[] d2 = new byte[dpad + orig.length + 4];
                            assertEquals(consumed, java.decompress(src, pad, d2, dpad, orig.length), "java " + ctx);
                            assertArrayEquals(d1, d2, ctx);
                            byte[] d3 = new byte[dpad + orig.length + 4];
                            assertEquals(consumed, handle.decompress(src, pad, d3, dpad, orig.length), "handle " + ctx);
                            assertArrayEquals(d1, d3, ctx);
                            // dst bytes beyond originalLen untouched
                            for (int i = dpad + orig.length; i < d1.length; i++) assertEquals(0, d1[i], ctx);
                        }
                    }
                }
            }
        }
    }

    @Test
    void nativeEntryRejectsUnderfilledAndTruncatedExactlyLikeJava() throws Exception {
        assumeTrue(available, "needs the native library");
        LZ4.Decompressor java = LZ4.decompressJava();
        for (byte[] orig : corpora()) {
            if (orig.length == 0 || orig.length > 70_000) continue;
            byte[] block = REF.highCompressor().compress(orig);
            // asking for more than the block holds: underfilled -> negative / exception
            byte[] big = new byte[orig.length + 1];
            assertTrue(nat(block, 0, block.length, big, 0, orig.length + 1) < 0, "underfilled len=" + orig.length);
            assertThrows(LZ4Exception.class, () -> java.decompress(block, 0, new byte[orig.length + 1], 0, orig.length + 1));
            // every truncation point of a short block: native >= 0 iff Java succeeds, same value
            int step = Math.max(1, block.length / 300);
            for (int cut = 0; cut < block.length; cut += step) {
                byte[] t = Arrays.copyOf(block, cut);
                byte[] d = new byte[orig.length];
                int nn = cut == 0 ? -1 : nat(t, 0, cut, d, 0, orig.length);
                int jj;
                try { jj = java.decompress(t, 0, new byte[orig.length], 0, orig.length); } catch (LZ4Exception e) { jj = -1; }
                assertEquals(jj >= 0, nn >= 0, "cut=" + cut + " len=" + orig.length);
                if (nn >= 0) assertEquals(jj, nn, "cut=" + cut);
            }
            // smaller originalLen than the block holds: both stop early, same consumed count
            for (int shorter : new int[] {1, orig.length / 2, orig.length - 1}) {
                if (shorter <= 0 || shorter >= orig.length) continue;
                byte[] d = new byte[shorter];
                int nn = nat(block, 0, block.length, d, 0, shorter);
                int jj;
                try { jj = java.decompress(block, 0, new byte[shorter], 0, shorter); } catch (LZ4Exception e) { jj = -1; }
                assertEquals(jj >= 0, nn >= 0, "shorter=" + shorter);
                if (nn >= 0) {
                    assertEquals(jj, nn);
                    assertArrayEquals(Arrays.copyOf(orig, shorter), d);
                }
            }
        }
    }

    @Test
    void nativeEntryRandomMutationsAgreeWithJava() throws Exception {
        assumeTrue(available, "needs the native library");
        LZ4.Decompressor java = LZ4.decompressJava();
        Random r = new Random(7);
        byte[] orig = new byte[3000];
        for (int i = 0; i < orig.length; i++) orig[i] = (byte) ((i * 7) % 13 + (r.nextInt(8) == 0 ? r.nextInt(256) : 0));
        byte[] block = REF.highCompressor().compress(orig);
        for (int it = 0; it < 20_000; it++) {
            byte[] m = block.clone();
            for (int k = 1 + r.nextInt(3); k > 0; k--) m[r.nextInt(m.length)] = (byte) r.nextInt(256);
            int len = r.nextBoolean() ? orig.length : 1 + r.nextInt(orig.length);
            byte[] d1 = new byte[len], d2 = new byte[len];
            int nn = nat(m, 0, m.length, d1, 0, len);
            int jj;
            try { jj = java.decompress(m, 0, d2, 0, len); } catch (LZ4Exception e) { jj = -1; }
            assertEquals(jj >= 0, nn >= 0, "iteration " + it);
            if (nn >= 0) { assertEquals(jj, nn); assertArrayEquals(d2, d1); }
        }
    }
}
