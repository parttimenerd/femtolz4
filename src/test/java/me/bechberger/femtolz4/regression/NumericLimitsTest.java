package me.bechberger.femtolz4.regression;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Random;
import me.bechberger.femtolz4.*;
import org.junit.jupiter.api.Test;

/** Integer overflow in the size bound; the public Java-only static helpers validate their arguments. */
class NumericLimitsTest {

    @Test
    void maxCompressedLengthNeverReturnsANegativeBound() {
        for (int n : new int[] {Integer.MAX_VALUE, Integer.MAX_VALUE - 1, Integer.MAX_VALUE - 17, 2_140_000_000}) {
            try {
                int bound = LZ4.maxCompressedLength(n);
                assertTrue(bound >= n, "bound for " + n + " overflowed to " + bound);
            } catch (IllegalArgumentException expected) {
                // rejecting an input that is too large is fine (lz4-java does)
            }
        }
        assertEquals(1 + 16, LZ4.maxCompressedLength(0));
    }

    @Test
    void javaCompressHelperRejectsBadRanges() {
        byte[] src = new byte[100];
        new Random(1).nextBytes(src);
        byte[] dst = new byte[LZ4.maxCompressedLength(100)];
        assertThrows(IndexOutOfBoundsException.class, () -> LZ4Java.compressJava(src, 90, 20, dst, 0, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> LZ4Java.compressJava(src, -1, 20, dst, 0, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> LZ4Java.compressJava(src, 0, -1, dst, 0, 1));
        assertThrows(IndexOutOfBoundsException.class,
                () -> LZ4Java.compressJava(src, Integer.MAX_VALUE - 5, 20, dst, 0, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> LZ4Java.compressJava(src, 0, 100, dst, dst.length + 1, 1));
        assertThrows(NullPointerException.class, () -> LZ4Java.compressJava(null, 0, 0, dst, 0, 1));
        assertThrows(NullPointerException.class, () -> LZ4Java.compressJava(src, 0, 10, null, 0, 1));
        // exact limits still work, including an empty range at the end of the array
        assertEquals(1, LZ4Java.compressJava(src, 100, 0, dst, 0, 1));
        assertTrue(LZ4Java.compressJava(src, 0, 100, dst, 0, 1) > 0);
        assertTrue(LZ4Java.compressJava(src, 50, 50, dst, 0, 9) > 0);
    }

    @Test
    void javaDecompressHelperRejectsBadRanges() {
        byte[] src = new byte[1000];
        for (int i = 0; i < src.length; i++) src[i] = (byte) (i % 5);
        byte[] comp = LZ4.compress(src);
        byte[] dst = new byte[1000];
        assertThrows(IndexOutOfBoundsException.class,
                () -> LZ4Java.decompressJavaWithMatchLowerBound(comp, 0, comp.length + 1, dst, 0, 1000, 0));
        assertThrows(IndexOutOfBoundsException.class,
                () -> LZ4Java.decompressJavaWithMatchLowerBound(comp, 0, comp.length, dst, 500, 1000, 500));
        assertThrows(IndexOutOfBoundsException.class,
                () -> LZ4Java.decompressJavaWithMatchLowerBound(comp, 0, comp.length, dst, 0, -1, 0));
        assertThrows(NullPointerException.class,
                () -> LZ4Java.decompressJavaWithMatchLowerBound(comp, 0, comp.length, null, 0, 1000, 0));
        assertEquals(1000,
                LZ4Java.decompressJavaWithMatchLowerBound(comp, 0, comp.length, dst, 0, 1000, 0));
    }
}
