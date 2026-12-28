package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4Java;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Additional deterministic differential coverage, independent of the existing fuzz corpus. */
class BlockDifferentialTest {
    private static final LZ4Factory REFERENCE = LZ4Factory.safeInstance();
    private static final int[] CHAINS = {0, 1, 2, 16, 256};
    private static final int[] SIZES = {
            0, 1, 2, 3, 4, 5, 10, 11, 12, 13, 14, 15, 16, 17,
            63, 64, 65, 255, 256, 257, 65535, 65536, 65537,
            (1 << 20) - 1, 1 << 20, (1 << 20) + 1
    };

    @Test
    void femtoToReferenceAcrossSizesEntropiesAndEndRules() {
        for (int size : SIZES) {
            for (int kind = 0; kind < 6; kind++) {
                byte[] src = data(size, kind, 0x1234 + size * 31L + kind);
                for (int chain : CHAINS) {
                    byte[] compressed = LZ4Java.compressJava(src, chain);
                    String label = "java size=" + size + " kind=" + kind + " chain=" + chain;
                    assertBlockEquals(src, referenceDecode(compressed, size), label + " -> reference");
                    assertEndRules(compressed, size, label);

                    byte[] dispatched = LZ4.compress(src, chain);
                    assertBlockEquals(src, referenceDecode(dispatched, size), "dispatch " + label);
                    assertEndRules(dispatched, size, "dispatch " + label);
                }
            }
        }
    }

    @Test
    void referenceFastToBothFemtoEntryPointsWithOffsetsAndLengthVariants() {
        LZ4Compressor compressor = REFERENCE.fastCompressor();
        for (int size : SIZES) {
            for (int kind = 0; kind < 6; kind++) {
                byte[] src = data(size, kind, 0xBEEF + size * 17L + kind);
                byte[] compressed = compressor.compress(src);
                String label = "reference-fast size=" + size + " kind=" + kind;

                assertBlockEquals(src, LZ4Java.decompressJava(compressed, size), label + " -> java");
                assertBlockEquals(src, LZ4.decompress(compressed, size), label + " -> dispatch");

                int srcOff = 3 + kind;
                int dstOff = 5;
                int extra = 7;
                byte[] paddedComp = new byte[srcOff + compressed.length + 11];
                Arrays.fill(paddedComp, (byte) 0x6D);
                System.arraycopy(compressed, 0, paddedComp, srcOff, compressed.length);
                byte[] dst = new byte[dstOff + size + extra + 9];
                Arrays.fill(dst, (byte) 0x4C);
                int n = LZ4Java.decompressJavaWithMatchLowerBound(paddedComp, srcOff,
                        compressed.length, dst, dstOff, size + extra, dstOff);
                assertEquals(size, n, label + " larger-dst return");
                assertRegionEquals(src, dst, dstOff, size, label + " larger-dst data");
                for (int i = dstOff + size; i < dst.length; i++) {
                    assertEquals((byte) 0x4C, dst[i], label + " post-output canary at " + i);
                }
            }
        }
    }

    @Test
    void everyReferenceHighCompressionLevelDecodesAcrossEntropies() {
        for (int level = 1; level <= 17; level++) {
            LZ4Compressor compressor = REFERENCE.highCompressor(level);
            for (int kind = 0; kind < 6; kind++) {
                byte[] src = data(8192 + kind, kind, 0xCAFE + level * 101L + kind);
                byte[] compressed = compressor.compress(src);
                String label = "reference-HC level=" + level + " kind=" + kind;
                assertBlockEquals(src, LZ4Java.decompressJava(compressed, src.length), label);
                assertBlockEquals(src, LZ4.decompress(compressed, src.length), label + " dispatch");
            }
        }
    }

    @Test
    void referenceHighLevelsAtWindowAndSmallSizeBoundaries() {
        int[] sizes = {0, 1, 5, 12, 13, 17, 255, 256, 257, 65535, 65536, 65537};
        for (int level : new int[]{1, 2, 9, 16, 17}) {
            LZ4Compressor compressor = REFERENCE.highCompressor(level);
            for (int size : sizes) {
                for (int kind : new int[]{0, 2}) {
                    byte[] src = data(size, kind, level * 1000003L + size);
                    byte[] compressed = compressor.compress(src);
                    String label = "reference-HC level=" + level + " size=" + size + " kind=" + kind;
                    assertBlockEquals(src, LZ4Java.decompressJava(compressed, size), label);
                }
            }
        }
    }

    @Test
    void handcraftedOverlapAndMatchLengthThresholdsDifferentiallyDecode() {
        int[] lengths = {4, 15, 18, 19, 20, 254, 255, 269, 270, 271, 273, 274, 275, 1024, 65535};
        for (int offset = 1; offset <= 8; offset++) {
            for (int matchLen : lengths) {
                RawBlock raw = blockWithMatch(offset, matchLen);
                String label = "crafted offset=" + offset + " matchLen=" + matchLen;
                assertBlockEquals(raw.expected, referenceDecode(raw.compressed, raw.expected.length), label + " reference");
                assertBlockEquals(raw.expected, LZ4Java.decompressJava(raw.compressed, raw.expected.length), label + " java");
                assertBlockEquals(raw.expected, LZ4.decompress(raw.compressed, raw.expected.length), label + " dispatch");
            }
        }
    }

    @Test
    void maximumOffsetAndAdjacentWindowBoundaryDifferentiallyDecode() {
        RawBlock raw = blockWithMatch(65535, 270);
        assertBlockEquals(raw.expected, referenceDecode(raw.compressed, raw.expected.length), "offset=65535 reference");
        assertBlockEquals(raw.expected, LZ4Java.decompressJava(raw.compressed, raw.expected.length), "offset=65535 java");

        for (int distance : new int[]{65535, 65536}) {
            int length = distance + 64;
            byte[] src = data(length, 4, 0x777 + distance);
            byte[] marker = {(byte) 0xA1, 0x23, 0x45, 0x67, (byte) 0x89, (byte) 0xAB,
                    (byte) 0xCD, (byte) 0xEF, 0x11, 0x22, 0x33, 0x44};
            System.arraycopy(marker, 0, src, 0, marker.length);
            System.arraycopy(marker, 0, src, distance, marker.length);
            for (int chain : CHAINS) {
                byte[] compressed = LZ4Java.compressJava(src, chain);
                String label = "window candidate distance=" + distance + " chain=" + chain;
                assertEndRules(compressed, length, label);
                assertBlockEquals(src, referenceDecode(compressed, length), label);
            }
        }
    }

    @Test
    void largeRandomSizesAndPeriodsUpToThreeHundred() {
        Random rng = new Random(0x4C5A34);
        for (int trial = 0; trial < 16; trial++) {
            int size = rng.nextInt((4 << 20) + 1);
            byte[] src = data(size, 3 + (trial & 1), rng.nextLong());
            byte[] refCompressed = REFERENCE.fastCompressor().compress(src);
            assertBlockEquals(src, LZ4Java.decompressJava(refCompressed, size), "large reference trial=" + trial + " size=" + size);
            for (int chain : new int[]{0, 1, 256}) {
                byte[] compressed = LZ4Java.compressJava(src, chain);
                String label = "large femto trial=" + trial + " size=" + size + " chain=" + chain;
                assertBlockEquals(src, referenceDecode(compressed, size), label);
                assertEndRules(compressed, size, label);
            }
        }
        for (int period = 1; period <= 300; period += 7) {
            byte[] src = periodicData(70000 + period, period, period * 97L);
            for (int chain : new int[]{1, 256}) {
                byte[] compressed = LZ4Java.compressJava(src, chain);
                String label = "period=" + period + " chain=" + chain;
                assertBlockEquals(src, referenceDecode(compressed, src.length), label);
                assertEndRules(compressed, src.length, label);
            }
        }
    }

    @Test
    void reusedCompressorsResetStateAcrossOffsetsAndSizes() {
        for (int chain : CHAINS) {
            LZ4.Compressor compressor = new LZ4Java(chain);
            for (int trial = 0; trial < 40; trial++) {
                int size = 13 + (trial * 2053) % 70000;
                int srcOff = (trial * 11) % 97;
                byte[] original = data(size, trial % 6, trial * 31337L + chain);
                byte[] padded = new byte[srcOff + size + 7];
                System.arraycopy(original, 0, padded, srcOff, size);
                byte[] dst = new byte[LZ4.maxCompressedLength(size) + 13];
                int dstOff = 9;
                int n = compressor.compress(padded, srcOff, size, dst, dstOff, dst.length - dstOff);
                byte[] compressed = Arrays.copyOfRange(dst, dstOff, dstOff + n);
                if (size == 0) continue;
                assertBlockEquals(original, referenceDecode(compressed, size),
                        "reuse chain=" + chain + " trial=" + trial + " srcOff=" + srcOff);
            }
        }
    }

    private static byte[] referenceDecode(byte[] compressed, int originalLength) {
        byte[] out = new byte[originalLength];
        int n = REFERENCE.safeDecompressor().decompress(
                compressed, 0, compressed.length, out, 0, originalLength);
        assertEquals(originalLength, n, "reference decompressed length");
        return out;
    }

    private record RawBlock(byte[] compressed, byte[] expected) {}

    private static RawBlock blockWithMatch(int offset, int matchLen) {
        byte[] prefix = new byte[offset];
        for (int i = 0; i < prefix.length; i++) prefix[i] = (byte) (0x31 + i * 37);
        byte[] tail = new byte[12];
        for (int i = 0; i < tail.length; i++) tail[i] = (byte) (0xE0 - i * 3);
        byte[] expected = new byte[offset + matchLen + tail.length];
        System.arraycopy(prefix, 0, expected, 0, offset);
        for (int i = 0; i < matchLen; i++) expected[offset + i] = expected[offset + i - offset];
        System.arraycopy(tail, 0, expected, offset + matchLen, tail.length);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int matchExtra = matchLen - 4;
        out.write((Math.min(offset, 15) << 4) | Math.min(matchExtra, 15));
        if (offset >= 15) writeLength(out, offset - 15);
        out.write(prefix, 0, prefix.length);
        out.write(offset & 0xFF);
        out.write((offset >>> 8) & 0xFF);
        if (matchExtra >= 15) writeLength(out, matchExtra - 15);
        out.write(tail.length << 4);
        out.write(tail, 0, tail.length);
        return new RawBlock(out.toByteArray(), expected);
    }

    private static void writeLength(ByteArrayOutputStream out, int value) {
        while (value >= 255) {
            out.write(255);
            value -= 255;
        }
        out.write(value);
    }

    /** Checks the two end-of-block restrictions and every encoded match offset. */
    private static void assertEndRules(byte[] block, int originalLength, String label) {
        int ip = 0;
        int op = 0;
        int lastMatchStart = -1;
        int finalLiteralLength = -1;
        while (ip < block.length) {
            int token = block[ip++] & 0xFF;
            int litLen = token >>> 4;
            if (litLen == 15) {
                int b;
                do {
                    assertTrue(ip < block.length, label + " truncated literal length");
                    b = block[ip++] & 0xFF;
                    litLen += b;
                } while (b == 255);
            }
            assertTrue(ip + litLen <= block.length && op + litLen <= originalLength, label + " literal bounds");
            ip += litLen;
            op += litLen;
            if (ip == block.length) {
                finalLiteralLength = litLen;
                break;
            }
            assertTrue(ip + 2 <= block.length, label + " missing offset");
            int distance = (block[ip] & 0xFF) | ((block[ip + 1] & 0xFF) << 8);
            ip += 2;
            assertTrue(distance > 0 && distance <= 65535 && distance <= op,
                    label + " illegal distance=" + distance + " at output=" + op);
            lastMatchStart = op;
            int matchExtra = token & 15;
            int matchLen = 4 + matchExtra;
            if (matchExtra == 15) {
                int b;
                do {
                    assertTrue(ip < block.length, label + " truncated match length");
                    b = block[ip++] & 0xFF;
                    matchLen += b;
                } while (b == 255);
            }
            op += matchLen;
            assertTrue(op <= originalLength, label + " match output overflow");
        }
        assertEquals(originalLength, op, label + " decoded size");
        assertTrue(finalLiteralLength >= 0, label + " no final literal sequence");
        if (lastMatchStart >= 0) {
            assertTrue(finalLiteralLength >= 5, label + " fewer than five final literals");
            assertTrue(lastMatchStart <= originalLength - 12,
                    label + " last match starts at " + lastMatchStart);
        }
    }

    private static byte[] data(int size, int kind, long seed) {
        return switch (kind) {
            case 0 -> new byte[size];
            case 1 -> periodicData(size, 1, seed);
            case 2 -> periodicData(size, 300, seed);
            case 3 -> {
                byte[] out = new byte[size];
                new Random(seed).nextBytes(out);
                yield out;
            }
            case 4 -> {
                byte[] out = new byte[size];
                Random random = new Random(seed);
                for (int i = 0; i < size; i++) {
                    out[i] = switch ((i / 509) % 3) {
                        case 0 -> 0;
                        case 1 -> (byte) random.nextInt(256);
                        default -> (byte) ("JFR chunk event thread=".charAt(i % 23));
                    };
                }
                yield out;
            }
            default -> {
                byte[] pattern = "FLJ\0\1\0\0\0 Event: jdk.ExecutionSample thread=main ".getBytes(StandardCharsets.ISO_8859_1);
                byte[] out = new byte[size];
                for (int i = 0; i < size; i++) out[i] = pattern[i % pattern.length];
                yield out;
            }
        };
    }

    private static byte[] periodicData(int size, int period, long seed) {
        byte[] pattern = new byte[period];
        new Random(seed).nextBytes(pattern);
        byte[] out = new byte[size];
        for (int i = 0; i < size; i++) out[i] = pattern[i % period];
        return out;
    }

    private static void assertBlockEquals(byte[] expected, byte[] actual, String label) {
        if (!Arrays.equals(expected, actual)) {
            fail(label + " mismatch: expected length=" + expected.length + ", actual length=" + actual.length
                    + ", first difference=" + firstDifference(expected, actual));
        }
    }

    private static void assertRegionEquals(byte[] expected, byte[] actual, int offset, int length, String label) {
        for (int i = 0; i < length; i++) {
            if (expected[i] != actual[offset + i]) fail(label + " mismatch at source byte " + i);
        }
    }

    private static int firstDifference(byte[] a, byte[] b) {
        int common = Math.min(a.length, b.length);
        for (int i = 0; i < common; i++) if (a[i] != b[i]) return i;
        return common;
    }
}
