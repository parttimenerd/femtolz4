package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4Exception;
import me.bechberger.femtolz4.LZ4FrameInputStream;
import me.bechberger.femtolz4.LZ4Java;
import me.bechberger.femtolz4.XXHash32;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Deterministic attacks on the five highest-risk implementation areas. */
class HighRiskAreasTest {
    private static final LZ4Factory REFERENCE = LZ4Factory.safeInstance();
    private static final int[] CHAINS = {0, 1, 2, 3, 4, 8, 16, 64, 256};

    /** Every 3-symbol input through length six, all encoder families and both frame readers. */
    @Test
    void exhaustiveShortInputsCrossDecodeThroughBlocksAndFrames() throws Exception {
        LZ4.Compressor[] compressors = new LZ4.Compressor[CHAINS.length];
        for (int i = 0; i < CHAINS.length; i++) compressors[i] = new LZ4Java(CHAINS[i]);
        for (int length = 0; length <= 6; length++) {
            int combinations = (int) Math.pow(3, length);
            for (int encoded = 0; encoded < combinations; encoded++) {
                byte[] source = new byte[length];
                int value = encoded;
                for (int i = 0; i < length; i++) {
                    source[i] = (byte) (value % 3);
                    value /= 3;
                }
                for (int c = 0; c < CHAINS.length; c++) {
                    byte[] destination = new byte[LZ4.maxCompressedLength(length) + 8];
                    int n = compressors[c].compress(source, 0, length, destination, 3, destination.length - 3);
                    byte[] block = Arrays.copyOfRange(destination, 3, 3 + n);
                    String label = "length=" + length + ", value=" + encoded + ", chain=" + CHAINS[c];
                    {
                        assertArrayEquals(source, referenceBlockDecode(block, length), label + ", reference block");
                        assertArrayEquals(source, femtoFrameDecode(frame(0x60, 0x40, block, false),
                                false), label + ", femto frame");
                        assertArrayEquals(source, referenceFrameDecode(frame(0x60, 0x40, block, false),
                                false), label + ", reference frame");
                    }
                    assertArrayEquals(source, LZ4Java.decompressJava(block, length), label + ", Java block");
                }
            }
        }
    }

    /** Hand-built adversarial token, overlap, extension, offset and terminal-literal blocks. */
    @Test
    void adversarialDecoderBlocksPreserveBytesAndCanaries() {
        int[] literalLengths = {1, 2, 3, 4, 5, 7, 8, 9, 15, 16, 17, 31, 32, 33, 63, 64, 65,
                254, 255, 256, 269, 270, 271, 272, 273, 274, 275};
        for (int literalLength : literalLengths) {
            for (int matchLength : new int[]{4, 5, 18, 19, 20, 254, 269, 270, 273, 274, 275, 1024}) {
                for (int offset : new int[]{1, 2, 3, 4, 5, 7, 8, 9, 15, 16, 31, 255}) {
                    if (offset > literalLength) continue;
                    RawBlock raw = blockWithMatch(literalLength, offset, matchLength, 5);
                    byte[] actual = new byte[raw.expected().length + 11];
                    Arrays.fill(actual, (byte) 0x6D);
                    int n = LZ4Java.decompressJavaWithMatchLowerBound(raw.block(), 0, raw.block().length,
                            actual, 5, raw.expected().length, 5);
                    String label = "literals=" + literalLength + ", offset=" + offset + ", match=" + matchLength;
                    assertEquals(raw.expected().length, n, label);
                    assertArrayEquals(raw.expected(), Arrays.copyOfRange(actual, 5, 5 + n), label);
                    for (int i = 0; i < 5; i++) assertEquals((byte) 0x6D, actual[i], label + ", prefix");
                    for (int i = 5 + n; i < actual.length; i++) {
                        assertEquals((byte) 0x6D, actual[i], label + ", suffix");
                    }
                    assertArrayEquals(raw.expected(), referenceBlockDecode(raw.block(), raw.expected().length),
                            label + ", reference");
                }
            }
        }
    }

    /** Every FLG/BD byte with a correct checksum; illegal ones must be rejected. */
    @Test
    void exhaustiveHeaderDescriptorBitsHaveExpectedAcceptance() {
        int accepted = 0;
        for (int flg = 0; flg < 256; flg++) {
            for (int bd = 0; bd < 256; bd++) {
                boolean structurallyLegal = (flg & 0xC2) == 0x40 && (bd & 0x8F) == 0 && (bd >>> 4) >= 4;
                byte[] frame = rawLiteralFrame(flg, bd, new byte[]{0x11});
                if (!structurallyLegal) {
                    // wrong version, reserved bit set or unknown block size: must be rejected
                    final int f = flg, b = bd;
                    assertThrows(Exception.class, () -> femtoFrameDecode(frame, false),
                            "illegal descriptor FLG=" + f + ", BD=" + b + " must be rejected");
                    continue;
                }
                try {
                    assertArrayEquals(new byte[]{0x11}, femtoFrameDecode(frame, false));
                    accepted++;
                } catch (IOException | RuntimeException failure) {
                    throw new AssertionError("legal descriptor FLG=" + flg + ", BD=" + bd, failure);
                }
            }
        }
        assertEquals(4 * 32, accepted);
    }

    /** Exhaust all compressed byte strings through length four over parser-significant symbols. */
    @Test
    void exhaustiveMalformedSmallBlocksNeverThrowUnexpectedJavaExceptions() {
        int[] alphabet = {0x00, 0x01, 0x0F, 0x10, 0x40, 0xF0, 0xFF};
        for (int length = 1; length <= 4; length++) {
            int combinations = (int) Math.pow(alphabet.length, length);
            for (int value = 0; value < combinations; value++) {
                byte[] block = new byte[length];
                int v = value;
                for (int i = 0; i < length; i++) {
                    block[i] = (byte) alphabet[v % alphabet.length];
                    v /= alphabet.length;
                }
                try {
                    byte[] destination = new byte[1024];
                    LZ4Java.decompressJavaWithMatchLowerBound(block, 0, length, destination, 0,
                            destination.length, 0);
                } catch (LZ4Exception expected) {
                    // Normal malformed-input result.
                } catch (RuntimeException unexpected) {
                    throw new AssertionError("unexpected exception for length=" + length + ", value=" + value,
                            unexpected);
                }
            }
        }
    }

    /** Window, 255-extension and all four frame block-size transitions with dependent history. */
    @Test
    void dependentWindowAndBlockSizeBoundariesCrossDecode() throws Exception {
        int[] lengths = {254, 255, 256, 269, 270, 271, 65_535, 65_536, 65_537,
                256 * 1024, 1024 * 1024, 4 * 1024 * 1024};
        for (int historyLength : lengths) {
            byte[] history = new byte[historyLength];
            Random random = new Random(0x1700L + historyLength);
            for (int i = 0; i < history.length; i++) history[i] = (byte) (i * 31 + i / 251);
            int offset = Math.min(65_535, historyLength);
            byte[] tail = {(byte) 0xE0, (byte) 0xDD, (byte) 0xDA, (byte) 0xD7, (byte) 0xD4};
            RawBlock second = blockWithMatch(0, offset, 19, tail.length);
            byte[] expectedSecond = new byte[19 + tail.length];
            for (int i = 0; i < 19; i++) expectedSecond[i] = history[historyLength - offset + (i % offset)];
            System.arraycopy(tail, 0, expectedSecond, 19, tail.length);
            byte[] dependent = twoRawThenCompressedDependentFrame(history, second.block());
            byte[] expected = new byte[history.length + expectedSecond.length];
            System.arraycopy(history, 0, expected, 0, history.length);
            System.arraycopy(expectedSecond, 0, expected, history.length, expectedSecond.length);
            assertArrayEquals(expected, femtoFrameDecode(dependent, false), "history=" + historyLength);
            // lz4-java's frame reader explicitly rejects linked-block frames; expectedSecond is the independent oracle.
        }
    }

    /** Full 64 KiB ring eviction and maximum legal back-reference, byte-exact at every phase. */
    @Test
    void dependentHistoryEvictionAroundEveryWindowEdge() throws Exception {
        int[] historyLengths = {65_535, 65_536, 65_537, 131_072};
        for (int historyLength : historyLengths) {
            byte[] prefix = new byte[historyLength];
            for (int i = 0; i < prefix.length; i++) prefix[i] = (byte) (i * 73 + i / 17);
            int offset = 65_535;
            RawBlock second = blockWithMatch(0, offset, 32, 8);
            byte[] expectedMatch = new byte[32];
            for (int i = 0; i < expectedMatch.length; i++) {
                expectedMatch[i] = prefix[prefix.length - offset + (i % offset)];
            }
            byte[] frame = twoRawThenCompressedDependentFrame(prefix, second.block());
            byte[] decoded = femtoFrameDecode(frame, false);
            assertEquals(historyLength + 40, decoded.length, "history=" + historyLength);
            assertArrayEquals(prefix, Arrays.copyOf(decoded, historyLength), "history=" + historyLength);
            assertArrayEquals(expectedMatch, Arrays.copyOfRange(decoded, historyLength, historyLength + 32),
                    "match history=" + historyLength);
        }
    }

    /** Encoder boundary sweep around extension, window, and 4 MiB literals. */
    @Test
    void encoderBoundariesRemainReferenceReadable() {
        int[] lengths = {12, 13, 18, 19, 20, 254, 255, 256, 269, 270, 271, 272, 273, 274, 275,
                65_534, 65_535, 65_536, 65_537, 4 * 1024 * 1024 - 1, 4 * 1024 * 1024, 4 * 1024 * 1024 + 1};
        for (int length : lengths) {
            for (int kind = 0; kind < 3; kind++) {
                byte[] source = boundaryData(length, kind);
                for (int chain : new int[]{0, 1, 2, 4, 256}) {
                    byte[] block = LZ4Java.compressJava(source, chain);
                    assertArrayEquals(source, referenceBlockDecode(block, length),
                            "length=" + length + ", kind=" + kind + ", chain=" + chain);
                }
            }
        }
    }

    /** Reference acceptance is the oracle; known extra-lenient femto-only acceptances are not findings here. */
    @Test
    void everyReferenceAcceptedTinyBlockAgreesInJavaAndNative() {
        int[] alphabet = {0x00, 0x01, 0x0F, 0x10, 0x40, 0xF0, 0xFF};
        int compared = 0;
        for (int length = 1; length <= 4; length++) {
            int combinations = (int) Math.pow(alphabet.length, length);
            for (int value = 0; value < combinations; value++) {
                byte[] block = new byte[length];
                int v = value;
                for (int i = 0; i < length; i++) {
                    block[i] = (byte) alphabet[v % alphabet.length];
                    v /= alphabet.length;
                }
                byte[] reference = new byte[1024];
                int expectedLength;
                try {
                    expectedLength = REFERENCE.safeDecompressor().decompress(block, 0, length,
                            reference, 0, reference.length);
                } catch (RuntimeException rejected) {
                    continue;
                }
                byte[] java = new byte[reference.length];
                int javaLength = LZ4Java.decompressJavaWithMatchLowerBound(block, 0, length,
                        java, 0, java.length, 0);
                String label = "length=" + length + ", value=" + value;
                assertEquals(expectedLength, javaLength, label + ", Java length");
                assertArrayEquals(Arrays.copyOf(reference, expectedLength), Arrays.copyOf(java, javaLength),
                        label + ", Java bytes");
                if (LZ4.isNativeAvailable()) {
                    byte[] nativeOutput = new byte[reference.length];
                    int nativeLength = LZ4.decompress(block, 0, length, nativeOutput, 0, nativeOutput.length);
                    assertEquals(expectedLength, nativeLength, label + ", native length");
                    assertArrayEquals(Arrays.copyOf(reference, expectedLength),
                            Arrays.copyOf(nativeOutput, nativeLength), label + ", native bytes");
                }
                compared++;
            }
        }
        assertTrue(compared > 0, "the parser-significant corpus must contain accepted blocks, got=" + compared);
    }

    /** Every partial-overlap length around the 8/16-byte unrolled copy steps. */
    @Test
    void exhaustiveOverlapOffsetsAndLengthsThroughOneHundredTwentyEight() {
        for (int offset = 1; offset <= 17; offset++) {
            for (int matchLength = Math.max(offset + 1, 4); matchLength <= 128; matchLength++) {
                RawBlock raw = blockWithMatch(offset, offset, matchLength, 8);
                String label = "offset=" + offset + ", match=" + matchLength;
                assertArrayEquals(raw.expected(), LZ4Java.decompressJava(raw.block(), raw.expected().length),
                        label + ", Java");
                assertArrayEquals(raw.expected(), referenceBlockDecode(raw.block(), raw.expected().length),
                        label + ", reference");
                if (LZ4.isNativeAvailable()) {
                    assertArrayEquals(raw.expected(), LZ4.decompress(raw.block(), raw.expected().length),
                            label + ", native");
                }
            }
        }
    }

    /** Direct full-block writes and buffered tail writes must preserve the exact same input. */
    @Test
    void writerDirectAndBufferedBoundariesCrossDecode() throws Exception {
        int[] blockSizes = {64 * 1024, 256 * 1024, 1024 * 1024, 4 * 1024 * 1024};
        for (int blockSize : blockSizes) {
            for (int delta : new int[]{-1, 0, 1}) {
                byte[] source = boundaryData(blockSize + delta, 2);
                ByteArrayOutputStream encoded = new ByteArrayOutputStream();
                try (var out = new me.bechberger.femtolz4.LZ4FrameOutputStream(encoded, blockSize, 9)) {
                    int split = Math.max(0, source.length - 17);
                    out.write(source, 0, split);
                    out.write(source, split, source.length - split);
                }
                byte[] frame = encoded.toByteArray();
                String label = "blockSize=" + blockSize + ", delta=" + delta;
                assertArrayEquals(source, femtoFrameDecode(frame, false), label + ", femto");
                assertArrayEquals(source, referenceFrameDecode(frame, false), label + ", reference");
            }
        }
    }

    /** Literal extension chains at every byte, including 255 continuations and exact array ends. */
    @Test
    void allLiteralLengthsThroughSixHundredRespectBothExtents() {
        for (int length = 1; length <= 600; length++) {
            byte[] expected = boundaryData(length, 1);
            ByteArrayOutputStream block = new ByteArrayOutputStream();
            block.write(Math.min(length, 15) << 4);
            if (length >= 15) writeLength(block, length - 15);
            block.writeBytes(expected);
            byte[] destination = new byte[length + 9];
            Arrays.fill(destination, (byte) 0x3B);
            int n = LZ4Java.decompressJavaWithMatchLowerBound(block.toByteArray(), 0, block.size(),
                    destination, 4, length, 4);
            assertEquals(length, n, "literal length=" + length);
            assertArrayEquals(expected, Arrays.copyOfRange(destination, 4, 4 + n), "literal length=" + length);
            for (int i = 0; i < 4; i++) assertEquals((byte) 0x3B, destination[i]);
            for (int i = 4 + n; i < destination.length; i++) assertEquals((byte) 0x3B, destination[i]);
        }
    }

    /** Shifted source windows exercise sentinel reset at every small and window-sized offset. */
    @Test
    void reusableMatchFinderSurvivesShiftedSourceWindows() {
        for (int chain : CHAINS) {
            LZ4.Compressor compressor = new LZ4Java(chain);
            for (int offset : new int[]{0, 1, 3, 7, 16, 255, 65_535, 65_536}) {
                byte[] original = boundaryData(70_000, 2);
                byte[] padded = new byte[offset + original.length + 8];
                Arrays.fill(padded, (byte) 0x71);
                System.arraycopy(original, 0, padded, offset, original.length);
                byte[] destination = new byte[LZ4.maxCompressedLength(original.length)];
                int n = compressor.compress(padded, offset, original.length, destination, 0, destination.length);
                byte[] block = Arrays.copyOf(destination, n);
                assertArrayEquals(original, referenceBlockDecode(block, original.length),
                        "chain=" + chain + ", source offset=" + offset);
            }
        }
    }

    /** A dependent match may use the previous block, never the previous frame's stale history. */
    @Test
    void concatenatedDependentFramesResetHistoryAndRetainChecksums() throws Exception {
        byte[] first = boundaryData(1024, 2);
        RawBlock illegalSecond = blockWithMatch(0, 512, 16, 8);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        encoded.writeBytes(twoRawThenCompressedDependentFrame(first, blockWithMatch(0, 512, 16, 8).block()));
        // The first frame is complete. Start a fresh dependent frame with no raw history and a reference into it.
        ByteArrayOutputStream second = new ByteArrayOutputStream();
        second.writeBytes(new byte[]{4, 0x22, 0x4D, 0x18, 0x44, 0x40});
        second.write(headerChecksum(new byte[]{0x44, 0x40}));
        writeLE32(second, illegalSecond.block().length);
        second.writeBytes(illegalSecond.block());
        writeLE32(second, 0);
        writeLE32(second, XXHash32.hash(new byte[0], 0, 0));
        encoded.writeBytes(second.toByteArray());
        try (InputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(encoded.toByteArray()))) {
            in.readNBytes(first.length + 24);
            try {
                in.readAllBytes();
                fail("a new dependent frame must not borrow the previous frame's history");
            } catch (LZ4Exception expected) {
                // Required rejection proves the per-frame history reset.
            }
        }
    }

    /** Many uneven dependent blocks rotate the history ring repeatedly without losing checksum state. */
    @Test
    void repeatedDependentRingRolloversWithBothChecksums() throws Exception {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.writeBytes(new byte[]{4, 0x22, 0x4D, 0x18, 0x54, 0x40});
        frame.write(headerChecksum(new byte[]{0x54, 0x40}));
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        for (int block = 0; block < 150; block++) {
            int length = 997 + (block * 7919) % 3000;
            byte[] raw = new byte[length];
            for (int i = 0; i < raw.length; i++) raw[i] = (byte) (block * 29 + i * 17 + i / 7);
            writeLE32(frame, length | 0x80000000);
            frame.writeBytes(raw);
            writeLE32(frame, XXHash32.hash(raw, 0, length));
            expected.writeBytes(raw);
        }
        writeLE32(frame, 0);
        writeLE32(frame, XXHash32.hash(expected.toByteArray(), 0, expected.size()));
        assertArrayEquals(expected.toByteArray(), femtoFrameDecode(frame.toByteArray(), false));
    }

    private static byte[] boundaryData(int length, int kind) {
        byte[] result = new byte[length];
        Random random = new Random(length * 17L + kind);
        if (kind == 0) {
            Arrays.fill(result, (byte) 0x5A);
        } else if (kind == 1) {
            random.nextBytes(result);
        } else {
            for (int i = 0; i < length; i++) result[i] = (byte) ("JFR-segment-".charAt(i % 12) + (i / 4096));
        }
        return result;
    }

    private static byte[] referenceBlockDecode(byte[] block, int expectedLength) {
        byte[] output = new byte[expectedLength];
        int n = REFERENCE.safeDecompressor().decompress(block, 0, block.length, output, 0, expectedLength);
        return Arrays.copyOf(output, n);
    }

    private record RawBlock(byte[] block, byte[] expected) {}

    private static RawBlock blockWithMatch(int literalLength, int offset, int matchLength, int finalLiterals) {
        byte[] prefix = new byte[literalLength];
        for (int i = 0; i < prefix.length; i++) prefix[i] = (byte) (0x31 + i * 37);
        byte[] tail = new byte[finalLiterals];
        for (int i = 0; i < tail.length; i++) tail[i] = (byte) (0xE0 - i * 3);
        byte[] expected = new byte[literalLength + matchLength + tail.length];
        System.arraycopy(prefix, 0, expected, 0, literalLength);
        if (offset <= literalLength) {
            for (int i = 0; i < matchLength; i++) expected[literalLength + i] = expected[literalLength + i - offset];
        }
        System.arraycopy(tail, 0, expected, literalLength + matchLength, tail.length);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int extra = matchLength - 4;
        out.write((Math.min(literalLength, 15) << 4) | Math.min(extra, 15));
        if (literalLength >= 15) writeLength(out, literalLength - 15);
        out.writeBytes(prefix);
        out.write(offset & 255);
        out.write(offset >>> 8);
        if (extra >= 15) writeLength(out, extra - 15);
        out.write(finalLiterals << 4);
        out.writeBytes(tail);
        return new RawBlock(out.toByteArray(), expected);
    }

    private static byte[] rawLiteralFrame(int flg, int bd, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{4, 0x22, 0x4D, 0x18, (byte) flg, (byte) bd});
        if ((flg & 8) != 0) out.writeBytes(new byte[8]); // Zero content size would be wrong: use one below.
        if ((flg & 8) != 0) {
            int p = out.size() - 8;
            byte[] bytes = out.toByteArray();
            bytes[p] = 1;
            out.reset();
            out.writeBytes(bytes);
        }
        if ((flg & 1) != 0) out.writeBytes(new byte[]{1, 2, 3, 4});
        out.write(headerChecksum(Arrays.copyOfRange(out.toByteArray(), 4, out.size())));
        writeLE32(out, 0x80000001);
        out.writeBytes(payload);
        if ((flg & 16) != 0) writeLE32(out, XXHash32.hash(payload, 0, payload.length));
        writeLE32(out, 0);
        if ((flg & 4) != 0) writeLE32(out, XXHash32.hash(payload, 0, payload.length));
        return out.toByteArray();
    }

    private static byte[] frame(int flg, int bd, byte[] compressedBlock, boolean blockChecksum) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(new byte[]{4, 0x22, 0x4D, 0x18, (byte) flg, (byte) bd});
        out.write(headerChecksum(new byte[]{(byte) flg, (byte) bd}));
        writeLE32(out, compressedBlock.length);
        out.writeBytes(compressedBlock);
        if (blockChecksum) writeLE32(out, XXHash32.hash(compressedBlock, 0, compressedBlock.length));
        writeLE32(out, 0);
        return out.toByteArray();
    }

    private static byte[] twoRawThenCompressedDependentFrame(byte[] history, byte[] secondBlock) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int bd = history.length <= 64 * 1024 ? 0x40 : history.length <= 256 * 1024 ? 0x50
                : history.length <= 1024 * 1024 ? 0x60 : 0x70;
        out.writeBytes(new byte[]{4, 0x22, 0x4D, 0x18, 0x40, (byte) bd});
        out.write(headerChecksum(new byte[]{0x40, (byte) bd}));
        int position = 0;
        int maximum = history.length <= 64 * 1024 ? 64 * 1024 : history.length <= 256 * 1024 ? 256 * 1024
                : history.length <= 1024 * 1024 ? 1024 * 1024 : 4 * 1024 * 1024;
        while (position < history.length) {
            int n = Math.min(maximum, history.length - position);
            writeLE32(out, n | 0x80000000);
            out.write(history, position, n);
            position += n;
        }
        writeLE32(out, secondBlock.length);
        out.writeBytes(secondBlock);
        writeLE32(out, 0);
        return out.toByteArray();
    }

    private static int headerChecksum(byte[] descriptor) {
        return (XXHash32.hash(descriptor, 0, descriptor.length) >>> 8) & 255;
    }

    private static void writeLength(ByteArrayOutputStream out, int value) {
        while (value >= 255) {
            out.write(255);
            value -= 255;
        }
        out.write(value);
    }

    private static void writeLE32(ByteArrayOutputStream out, int value) {
        out.write(value);
        out.write(value >>> 8);
        out.write(value >>> 16);
        out.write(value >>> 24);
    }

    private static byte[] femtoFrameDecode(byte[] bytes, boolean single) throws IOException {
        try (InputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(bytes), single)) {
            return in.readAllBytes();
        }
    }

    private static byte[] referenceFrameDecode(byte[] bytes, boolean single) throws IOException {
        try (InputStream in = new net.jpountz.lz4.LZ4FrameInputStream(new ByteArrayInputStream(bytes), single)) {
            return in.readAllBytes();
        }
    }
}
