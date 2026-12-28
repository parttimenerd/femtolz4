package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** valid-input native compression probes. */
class NativeCompressionTest {
    @Test
    void nativeChainCompressionEmitsOnlyLiteralsWhenMatchCannotStartLegally() {
        assumeTrue(LZ4.isNativeAvailable());
        for (int length = 10; length <= 12; length++) {
            byte[] source = new byte[length];
            byte[] destination = new byte[LZ4.maxCompressedLength(length)];
            int n = LZ4.compress(source, 0, length, destination, 0, 2);
            assertEquals(length + 1, n,
                    "length=" + length + " must be one final literal sequence, block="
                            + Arrays.toString(Arrays.copyOf(destination, Math.min(n, 32))));
        }
    }

    @Test
    void nativeChainCompressedOrdinaryBlockDecodesWithStrictReference() {
        assumeTrue(LZ4.isNativeAvailable());
        assertChainCompressedBlockDecodesWithStrictReference(LZ4.compressor(9));
    }

    @Test
    void javaChainCompressedOrdinaryBlockDecodesWithStrictReference() {
        assertChainCompressedBlockDecodesWithStrictReference(LZ4.compressorJava(9));
    }

    private static void assertChainCompressedBlockDecodesWithStrictReference(LZ4.Compressor compressor) {
        byte[] source = mixedRunsAndRandomBytes(64 * 1024);
        byte[] compressed = new byte[LZ4.maxCompressedLength(source.length)];
        int n = compressor.compress(source, 0, source.length, compressed, 0, compressed.length);
        byte[] restored = new byte[source.length];
        var reference = net.jpountz.lz4.LZ4Factory.fastestInstance().safeDecompressor();
        int decoded = reference.decompress(compressed, 0, n, restored, 0, source.length);
        assertEquals(source.length, decoded);
        assertArrayEquals(source, restored);
    }

    /** Deterministic 77 bytes of low-entropy noise followed by a 119-byte run. */
    private static byte[] mixedRunsAndRandomBytes(int length) {
        byte[] data = new byte[length];
        Random random = new Random(0x51A7E000L + 2004);
        for (int i = 0; i < length; ) {
            int mixed = Math.min(77, length - i);
            for (int j = 0; j < mixed; j++) data[i + j] = (byte) random.nextInt(8);
            i += mixed;
            int run = Math.min(119, length - i);
            Arrays.fill(data, i, i + run, (byte) 4);
            i += run;
        }
        return data;
    }
}
