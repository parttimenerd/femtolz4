package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4Java;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Deterministic block-API differential probes. */
class BlockApiContractTest {
    private static final LZ4Factory REFERENCE = LZ4Factory.safeInstance();

    @Test
    void compressorRejectsTooSmallMaxDestLenEvenWhenBackingArrayIsLarge() {
        byte[] src = new byte[4096];
        Arrays.fill(src, (byte) 0x5A);
        byte[] dst = new byte[LZ4.maxCompressedLength(src.length) + 32];
        Arrays.fill(dst, (byte) 0x77);

        // Establish the reference contract independently of femtolz4.
        assertThrows(net.jpountz.lz4.LZ4Exception.class,
                () -> REFERENCE.fastCompressor().compress(src, 0, src.length, dst, 0, 1));

        assertThrows(me.bechberger.femtolz4.LZ4Exception.class,
                () -> LZ4.compressorJava(1).compress(src, 0, src.length, dst, 0, 1));
    }

    @Test
    void fastDecompressorHandleReturnsCompressedBytesConsumed() {
        byte[] src = "abc123".repeat(200).getBytes();
        byte[] compressed = LZ4Java.compressJava(src, 1);
        byte[] referenceOut = new byte[src.length];
        byte[] femtoOut = new byte[src.length];

        int expected = REFERENCE.fastDecompressor()
                .decompress(compressed, 0, referenceOut, 0, src.length);
        int actual = LZ4.decompressJava().decompress(compressed, 0, femtoOut, 0, src.length);

        assertEquals(compressed.length, expected, "reference consumed its complete compressed block");
        assertArrayEquals(referenceOut, femtoOut);
        assertEquals(expected, actual, "LZ4FastDecompressor-compatible return value");
    }

    @Test
    void fastDecompressorHandleStopsAtRequestedOriginalLength() {
        byte[] src = "abc123".repeat(200).getBytes();
        byte[] compressed = LZ4Java.compressJava(src, 1);
        byte[] withTrailingData = Arrays.copyOf(compressed, compressed.length + 8);
        Arrays.fill(withTrailingData, compressed.length, withTrailingData.length, (byte) 0x70);
        byte[] referenceOut = new byte[src.length];
        byte[] femtoOut = new byte[src.length];

        int expected = REFERENCE.fastDecompressor()
                .decompress(withTrailingData, 0, referenceOut, 0, src.length);
        int actual = LZ4.decompressJava().decompress(withTrailingData, 0, femtoOut, 0, src.length);

        assertEquals(compressed.length, expected);
        assertEquals(expected, actual);
        assertArrayEquals(referenceOut, femtoOut);
    }

    @Test
    void emptyInputUsesStandardSingleZeroTokenForReferenceInterop() {
        byte[] referenceCompressed = REFERENCE.fastCompressor().compress(new byte[0]);
        assertArrayEquals(new byte[]{0}, referenceCompressed);

        byte[] femtoCompressed = LZ4Java.compressJava(new byte[0], 1);
        assertArrayEquals(referenceCompressed, femtoCompressed);

        byte[] out = REFERENCE.safeDecompressor().decompress(femtoCompressed, 0);
        assertEquals(0, out.length);
    }
}
