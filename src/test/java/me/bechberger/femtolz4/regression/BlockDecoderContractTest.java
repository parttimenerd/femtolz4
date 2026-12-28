package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4Java;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Decoder-specific differential and retained-history boundary probes. */
class BlockDecoderContractTest {
    private static final LZ4Factory REFERENCE = LZ4Factory.safeInstance();

    @Test
    void emptyCompressedInputIsRejectedRatherThanDecodedAsEmptyOutput() {
        byte[] empty = new byte[0];
        assertThrows(RuntimeException.class,
                () -> REFERENCE.safeDecompressor().decompress(empty, 0, 0, new byte[16], 0, 16));

        assertThrows(me.bechberger.femtolz4.LZ4Exception.class,
                () -> LZ4Java.decompressJavaWithMatchLowerBound(
                        empty, 0, 0, new byte[16], 0, 16, 0));
    }

    @Test
    void negativeSourceLengthIsRejectedRatherThanTreatedAsEmpty() {
        byte[] input = {0};
        byte[] output = new byte[16];
        assertThrows(RuntimeException.class,
                () -> REFERENCE.safeDecompressor().decompress(input, 0, -1, output, 0, output.length));

        assertThrows(RuntimeException.class,
                () -> LZ4.decompress(input, 0, -1, output, 0, output.length));
    }

    @Test
    void retainedHistoryMatchesAtBothWindowEdgesDecodeExactly() {
        for (int historyLength : new int[]{1, 2, 3, 4, 7, 8, 15, 16, 31, 65535, 65536}) {
            int offset = Math.min(historyLength, 65535);
            for (int matchLen : new int[]{4, 15, 19, 270, 1024}) {
                int historyBase = 3;
                int dstOff = historyBase + historyLength;
                int matchLowerBound = historyBase;
                byte[] dst = new byte[dstOff + matchLen + 12 + 5];
                Arrays.fill(dst, (byte) 0x6C);
                for (int i = 0; i < historyLength; i++) {
                    dst[historyBase + i] = (byte) (i * 73 + (i >>> 8));
                }
                byte[] expectedHistory = Arrays.copyOf(dst, dst.length);
                ByteArrayOutputStream block = new ByteArrayOutputStream();
                int matchExtra = matchLen - 4;
                block.write(Math.min(matchExtra, 15));
                block.write(offset & 0xFF);
                block.write((offset >>> 8) & 0xFF);
                if (matchExtra >= 15) writeLength(block, matchExtra - 15);
                block.write(12 << 4);
                for (int i = 0; i < 12; i++) block.write(0xA0 + i);

                byte[] compressed = block.toByteArray();
                int n = LZ4Java.decompressJavaWithMatchLowerBound(compressed, 0, compressed.length,
                        dst, dstOff, matchLen + 12, matchLowerBound);
                String label = "history=" + historyLength + " offset=" + offset + " matchLen=" + matchLen;
                assertEquals(matchLen + 12, n, label);
                for (int i = 0; i < matchLen; i++) {
                    byte expected = dst[dstOff + i - offset];
                    assertEquals(expected, dst[dstOff + i], label + " match byte=" + i);
                }
                for (int i = 0; i < 12; i++) {
                    assertEquals((byte) (0xA0 + i), dst[dstOff + matchLen + i], label + " tail=" + i);
                }
                for (int i = 0; i < historyBase; i++) {
                    assertEquals(expectedHistory[i], dst[i], label + " prefix canary=" + i);
                }
            }
        }
    }

    @Test
    void nonOverlappingMatchCopyBoundariesDecodeDifferentially() {
        for (int matchLen : new int[]{4, 8, 15, 16, 17, 31, 32, 33, 63, 64, 65,
                127, 128, 129, 255, 256, 257, 8192, 65535}) {
            int offset = matchLen;
            if (offset > 65535) continue;
            byte[] expected = new byte[offset + matchLen + 12];
            for (int i = 0; i < offset; i++) expected[i] = (byte) (i * 41 + 9);
            for (int i = 0; i < matchLen; i++) expected[offset + i] = expected[offset + i - offset];
            for (int i = 0; i < 12; i++) expected[offset + matchLen + i] = (byte) (0xE0 + i);

            ByteArrayOutputStream block = new ByteArrayOutputStream();
            int matchExtra = matchLen - 4;
            block.write((Math.min(offset, 15) << 4) | Math.min(matchExtra, 15));
            if (offset >= 15) writeLength(block, offset - 15);
            block.write(expected, 0, offset);
            block.write(offset & 0xFF);
            block.write((offset >>> 8) & 0xFF);
            if (matchExtra >= 15) writeLength(block, matchExtra - 15);
            block.write(12 << 4);
            block.write(expected, offset + matchLen, 12);
            byte[] compressed = block.toByteArray();

            byte[] referenceOut = new byte[expected.length];
            int refN = REFERENCE.safeDecompressor().decompress(
                    compressed, 0, compressed.length, referenceOut, 0, expected.length);
            assertEquals(expected.length, refN);
            assertBytes(expected, referenceOut, "reference non-overlap len=" + matchLen);
            assertBytes(expected, LZ4Java.decompressJava(compressed, expected.length),
                    "femto non-overlap len=" + matchLen);
            assertBytes(expected, LZ4.decompress(compressed, expected.length),
                    "dispatch non-overlap len=" + matchLen);
        }
    }

    @Test
    void publicInstanceDecoderHandlesCombinedSourceAndDestinationOffsets() {
        byte[] original = new byte[70001];
        for (int i = 0; i < original.length; i++) original[i] = (byte) (i % 299);
        byte[] compressed = REFERENCE.highCompressor(17).compress(original);
        for (int srcOff : new int[]{1, 3, 7, 8, 15, 16, 31, 65}) {
            byte[] paddedSource = new byte[srcOff + compressed.length];
            System.arraycopy(compressed, 0, paddedSource, srcOff, compressed.length);
            for (int dstOff : new int[]{1, 3, 7, 8, 15, 16, 31, 65}) {
                byte[] dst = new byte[dstOff + original.length + 13];
                int n = new LZ4Java(1).decompress(paddedSource, srcOff, dst, dstOff, original.length);
                assertEquals(compressed.length, n, "fast decompressors return the compressed bytes consumed");
                for (int i = 0; i < original.length; i++) {
                    if (original[i] != dst[dstOff + i]) {
                        fail("instance offsets srcOff=" + srcOff + " dstOff=" + dstOff + " byte=" + i);
                    }
                }
            }
        }
    }

    private static void writeLength(ByteArrayOutputStream out, int value) {
        while (value >= 255) {
            out.write(255);
            value -= 255;
        }
        out.write(value);
    }

    private static void assertBytes(byte[] expected, byte[] actual, String label) {
        assertTrue(Arrays.equals(expected, actual), () -> label + " arrays differ");
    }
}
