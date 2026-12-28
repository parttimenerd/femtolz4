package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4Exception;
import me.bechberger.femtolz4.LZ4FrameInputStream;
import me.bechberger.femtolz4.LZ4FrameOutputStream;
import me.bechberger.femtolz4.LZ4Java;
import me.bechberger.femtolz4.Main;
import me.bechberger.femtolz4.XXHash32;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Deterministic tests aimed at branches left uncovered by the baseline suite. */
class BranchCoverageTest {
    private static final LZ4Factory REFERENCE = LZ4Factory.safeInstance();

    @Test
    void literalOnlyBlocksWithLong255RunsDecodeExactlyAtOffsets() {
        int[] lengths = {0, 1, 2, 3, 4, 7, 8, 14, 15, 16, 17, 31, 32, 33,
                63, 64, 65, 254, 255, 256, 269, 270, 271, 272, 524, 525, 526, 779};
        for (int length : lengths) {
            byte[] block = literalBlock(length, 0x51);
            byte[] padded = new byte[block.length + 9];
            int srcOff = 5;
            System.arraycopy(block, 0, padded, srcOff, block.length);
            int dstOff = 3;
            byte[] output = new byte[dstOff + length];
            int actual = LZ4Java.decompressJavaWithMatchLowerBound(
                    padded, srcOff, block.length, output, dstOff, length, dstOff);
            assertEquals(length, actual, "literal length=" + length);
            assertArrayEquals(referenceDecode(block, length),
                    Arrays.copyOfRange(output, dstOff, output.length), "literal length=" + length);
        }
    }

    @Test
    void longMatchRunsAndOffsetBoundariesDecodeIntoExactSmallBuffers() {
        int[] offsets = {1, 2, 3, 4, 5, 7, 8, 9, 16, 255, 256, 65535};
        int[] matchLengths = {4, 18, 19, 20, 273, 274, 275, 528, 529, 530, 783};
        for (int offset : offsets) {
            for (int matchLength : matchLengths) {
                RawMatch raw = matchBlock(offset, matchLength);
                int srcOff = 2;
                byte[] padded = new byte[srcOff + raw.block.length];
                System.arraycopy(raw.block, 0, padded, srcOff, raw.block.length);
                int dstOff = 1;
                byte[] exact = new byte[dstOff + raw.expected.length];
                int n = LZ4Java.decompressJavaWithMatchLowerBound(padded, srcOff, raw.block.length,
                        exact, dstOff, raw.expected.length, dstOff);
                String label = "offset=" + offset + ", matchLength=" + matchLength;
                assertEquals(raw.expected.length, n, label);
                assertArrayEquals(raw.expected, Arrays.copyOfRange(exact, dstOff, exact.length), label);
                assertArrayEquals(raw.expected, referenceDecode(raw.block, raw.expected.length),
                        label + " (reference control)");
            }
        }
    }

    @Test
    void compressedBlockEndingImmediatelyAfterMatchIsRejectedLikeReference() {
        // Complete form: one literal, a four-byte match, then eight final literals.
        // It obeys both end rules (last match starts at originalLength - 12).
        byte[] truncated = {0x10, 0x41, 0x01, 0x00};
        byte[] complete = Arrays.copyOf(truncated, 13);
        complete[4] = (byte) 0x80;
        Arrays.fill(complete, 5, complete.length, (byte) 0x42);
        byte[] expected = new byte[13];
        Arrays.fill(expected, 0, 5, (byte) 0x41);
        Arrays.fill(expected, 5, expected.length, (byte) 0x42);
        assertArrayEquals(expected, referenceDecode(complete, expected.length));
        assertArrayEquals(expected, LZ4Java.decompressJava(complete, expected.length));

        // Dropping the final literal sequence truncates the advertised 13-byte output.
        byte[] referenceOutput = new byte[expected.length];
        assertThrows(net.jpountz.lz4.LZ4Exception.class, () -> REFERENCE.safeDecompressor().decompress(
                truncated, 0, truncated.length, referenceOutput, 0, referenceOutput.length));
        assertThrows(me.bechberger.femtolz4.LZ4Exception.class,
                () -> LZ4Java.decompressJava(truncated, expected.length));
    }

    @Test
    void chainTwoAndFastCandidateBranchesEmitReferenceReadableBlocks() {
        for (int family = 0; family < 6; family++) {
            for (int trial = 0; trial < 12; trial++) {
                byte[] source = candidateCorpus(family, trial);
                for (int chain : new int[]{0, 1, 2, 3, 4}) {
                    byte[] compressed = LZ4Java.compressJava(source, chain);
                    assertArrayEquals(source, referenceDecode(compressed, source.length),
                            "family=" + family + ", trial=" + trial + ", chain=" + chain);
                }
            }
        }
    }

    @Test
    void secondCandidateCanWinInBothUnrolledFastAndChainTwoPaths() {
        for (int shift = 0; shift <= 1; shift++) {
            byte[] source = secondCandidateCorpus(shift);
            for (int chain : new int[]{0, 2, 4}) {
                byte[] compressed = LZ4Java.compressJava(source, chain);
                String label = "shift=" + shift + ", chain=" + chain;
                assertArrayEquals(source, referenceDecode(compressed, source.length), label);
                assertTrue(hasMatchDistance(compressed, 32),
                        label + " must select the longer older 32-byte-distance candidate");
            }
        }
    }

    @Test
    void secondCandidateWithAnEarlierMismatchDoesNotReplaceLongerMatch() {
        for (int shift = 0; shift <= 1; shift++) {
            byte[] source = new byte[96 + shift];
            new Random(0x7711 + shift).nextBytes(source);
            byte[] older = "ABCDXFGHIQKL".getBytes(StandardCharsets.ISO_8859_1);
            byte[] longer = "ABCDEFGHIJKL".getBytes(StandardCharsets.ISO_8859_1);
            System.arraycopy(older, 0, source, 8 + shift, older.length);
            System.arraycopy(longer, 0, source, 24 + shift, longer.length);
            System.arraycopy(longer, 0, source, 40 + shift, longer.length);
            source[20 + shift] = source[52 + shift];
            for (int chain : new int[]{2, 4}) {
                byte[] compressed = LZ4Java.compressJava(source, chain);
                assertArrayEquals(source, referenceDecode(compressed, source.length),
                        "non-winning second candidate, shift=" + shift + ", chain=" + chain);
            }
        }
    }

    @Test
    void lazySecondCandidateWithAnEarlierMismatchDoesNotReplaceLongerMatch() {
        for (int chain : new int[]{2, 4}) {
            byte[] source = new byte[100];
            new Random(0x8811).nextBytes(source);
            byte[] olderLazy = "BCDEXGHIQKL".getBytes(StandardCharsets.ISO_8859_1);
            byte[] longerLazy = "BCDEFGHIJKL".getBytes(StandardCharsets.ISO_8859_1);
            byte[] current = "ABCDXqrstuvw".getBytes(StandardCharsets.ISO_8859_1);
            System.arraycopy(olderLazy, 0, source, 8, olderLazy.length);
            System.arraycopy(longerLazy, 0, source, 16, longerLazy.length);
            System.arraycopy(current, 0, source, 28, current.length);
            System.arraycopy(current, 0, source, 40, current.length);
            source[19] = source[52];
            assertArrayEquals(source, referenceDecode(LZ4Java.compressJava(source, chain), source.length),
                    "lazy non-winning second candidate, chain=" + chain);
        }
    }

    @Test
    void naturalMatchLengthOverflowsSurviveExactBoundariesAndReferenceDecode() {
        for (int matchLength : new int[]{18, 19, 20, 273, 274, 275, 528, 529, 530}) {
            byte[] source = new byte[matchLength + 6];
            Arrays.fill(source, 0, matchLength + 1, (byte) 'A');
            Arrays.fill(source, matchLength + 1, source.length, (byte) 'Z');
            for (int chain : new int[]{0, 1, 2, 4, 256}) {
                byte[] compressed = LZ4Java.compressJava(source, chain);
                assertArrayEquals(source, referenceDecode(compressed, source.length),
                        "matchLength=" + matchLength + ", chain=" + chain);
            }
        }
    }

    @Test
    void reusedChainTwoCompressorHandlesMixedBoundariesAcrossCalls() {
        LZ4.Compressor compressor = new LZ4Java(2);
        for (int trial = 0; trial < 24; trial++) {
            byte[] source = candidateCorpus(trial % 6, trial);
            byte[] destination = new byte[LZ4.maxCompressedLength(source.length) + 7];
            int n = compressor.compress(source, 0, source.length, destination, 3,
                    destination.length - 3);
            assertArrayEquals(source, referenceDecode(Arrays.copyOfRange(destination, 3, 3 + n),
                    source.length), "trial=" + trial);
        }
    }

    @Test
    void zeroOutputCompressedAndRawBlocksBetweenPayloadsAreSkipped() throws IOException {
        byte[] payload = {11, 22, 33, 44, 55};
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        writeHeader(frame, 0x60, 0x40);
        writeLE32(frame, 0x80000000); // legal empty raw block
        writeLE32(frame, 1);          // legal empty compressed block: one zero token
        frame.write(0);
        writeLE32(frame, payload.length | 0x80000000);
        frame.write(payload);
        writeLE32(frame, 1);
        frame.write(0);
        writeLE32(frame, 0);
        byte[] encoded = frame.toByteArray();
        assertArrayEquals(payload, femtoFrameDecode(encoded));

        // The reference frame reader rejects empty data blocks as unsupported.
        // Verify the equivalent canonical frame (without redundant empty blocks).
        ByteArrayOutputStream canonical = new ByteArrayOutputStream();
        writeHeader(canonical, 0x60, 0x40);
        writeLE32(canonical, payload.length | 0x80000000);
        canonical.write(payload);
        writeLE32(canonical, 0);
        assertArrayEquals(payload, referenceFrameDecode(canonical.toByteArray()));
    }

    @Test
    void unsupportedFrameVersionIsRejectedLikeReference() throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        writeHeader(frame, 0x20, 0x40); // version zero, independent blocks
        writeLE32(frame, 0);
        byte[] encoded = frame.toByteArray();
        assertThrows(Exception.class, () -> referenceFrameDecode(encoded));
        assertThrows(LZ4Exception.class, () -> femtoFrameDecode(encoded));
    }

    @Test
    void emptyFlushesDoNotCreateBlocksOrChangeContent() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(bytes, 64 * 1024, 1)) {
            out.flush();
            out.write(12);
            out.flush();
            out.flush();
            out.write(34);
        }
        assertArrayEquals(new byte[]{12, 34}, referenceFrameDecode(bytes.toByteArray()));
    }

    @Test
    void referenceCompressorWorksForDirectAndBufferedFrameWrites() throws IOException {
        int blockSize = 64 * 1024;
        byte[] source = new byte[blockSize * 2 + 19];
        new Random(0xC0FFEE).nextBytes(source);
        Arrays.fill(source, blockSize / 2, blockSize + blockSize / 2, (byte) 0x6A);
        var referenceCompressor = REFERENCE.fastCompressor();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(bytes, blockSize,
                referenceCompressor::compress)) {
            out.write(source);
        }
        assertArrayEquals(source, femtoFrameDecode(bytes.toByteArray()));
    }

    @Test
    void oneBulkWriteCrossesBufferedAndDirectFullBlockPaths() throws IOException {
        int blockSize = 64 * 1024;
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] expected;
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(bytes, blockSize, 1)) {
            byte[] prefix = new byte[blockSize - 1];
            new Random(0x1111).nextBytes(prefix);
            out.write(prefix);
            byte[] next = new byte[2 * blockSize + 7];
            new Random(0x2222).nextBytes(next);
            Arrays.fill(next, 3, blockSize + 100, (byte) 0x7C);
            out.write(next, 2, next.length - 2);
            expected = new byte[prefix.length + next.length - 2];
            System.arraycopy(prefix, 0, expected, 0, prefix.length);
            System.arraycopy(next, 2, expected, prefix.length, next.length - 2);
        }
        assertArrayEquals(expected, referenceFrameDecode(bytes.toByteArray()));
    }

    @Test
    void exactSourceSizedCompressionResultUsesRawBlockBoundary() throws IOException {
        byte[] source = "exact compressed-size boundary".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(bytes, 64 * 1024,
                (src, srcOff, srcLen, dst, dstOff, maxDestLen) -> {
                    System.arraycopy(src, srcOff, dst, dstOff, srcLen);
                    return srcLen;
                })) {
            out.write(source);
        }
        byte[] frame = bytes.toByteArray();
        assertTrue((frame[10] & 0x80) != 0, "raw-block high bit must be set");
        assertArrayEquals(source, referenceFrameDecode(frame));
    }

    @Test
    void cliDefaultLevelAndArgumentErrorBranchesWork() throws Exception {
        Path directory = Files.createTempDirectory(Path.of("target"), "main-");
        Path input = directory.resolve("input.bin");
        Path compressed = directory.resolve("output.lz4");
        Path restored = directory.resolve("restored.bin");
        byte[] source = "default-level JFR segment ".repeat(100).getBytes(StandardCharsets.UTF_8);
        try {
            Files.write(input, source);
            Main.main(new String[]{"compress", input.toString(), compressed.toString()});
            Main.main(new String[]{"decompress", compressed.toString(), restored.toString()});
            assertArrayEquals(source, Files.readAllBytes(restored));

            assertEquals(1, invokeMainRun(new String[]{"compress", "missing-input"}));
            assertEquals(1, invokeMainRun(new String[]{"compress", input.toString(), compressed.toString(), "10"}));
        } finally {
            Files.deleteIfExists(restored);
            Files.deleteIfExists(compressed);
            Files.deleteIfExists(input);
            Files.deleteIfExists(directory);
        }
    }

    @Test
    void decompressorFactoryDecodesReferenceCompressedInput() {
        byte[] source = candidateCorpus(3, 17);
        byte[] compressed = REFERENCE.fastCompressor().compress(source);
        byte[] output = new byte[source.length];
        LZ4.decompressor().decompress(compressed, 0, output, 0, output.length);
        assertArrayEquals(source, output);
    }

    @Test
    void utilityClassDefaultConstructorHasNoSideEffects() {
        new Main();
    }

    @Test
    void deprecatedReferenceStyleHighCompressorFactoryProducesValidBlocks() {
        byte[] source = candidateCorpus(5, 99);
        var compressor = LZ4Java.highCompressor(3);
        byte[] destination = new byte[compressor.maxCompressedLength(source.length)];
        int n = compressor.compress(source, 0, source.length, destination, 0, destination.length);
        assertArrayEquals(source, referenceDecode(Arrays.copyOf(destination, n), source.length));
    }

    private static int invokeMainRun(String[] arguments) throws Exception {
        var run = Main.class.getDeclaredMethod("run", String[].class, PrintStream.class);
        run.setAccessible(true);
        try {
            return (int) run.invoke(null, arguments,
                    new PrintStream(OutputStreamSink.INSTANCE, true, StandardCharsets.UTF_8));
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof Exception exception) throw exception;
            throw e;
        }
    }

    /** Avoid storing CLI diagnostics in the test JVM's global error stream. */
    private static final class OutputStreamSink extends java.io.OutputStream {
        static final OutputStreamSink INSTANCE = new OutputStreamSink();
        @Override public void write(int b) {}
    }

    private record RawMatch(byte[] block, byte[] expected) {}

    private static RawMatch matchBlock(int offset, int matchLength) {
        byte[] tail = {91, 92, 93, 94, 95};
        byte[] expected = new byte[offset + matchLength + tail.length];
        for (int i = 0; i < offset; i++) expected[i] = (byte) (17 + i * 29);
        for (int i = 0; i < matchLength; i++) expected[offset + i] = expected[offset + i - offset];
        System.arraycopy(tail, 0, expected, offset + matchLength, tail.length);

        ByteArrayOutputStream block = new ByteArrayOutputStream();
        int extra = matchLength - 4;
        block.write((Math.min(offset, 15) << 4) | Math.min(extra, 15));
        if (offset >= 15) writeLength(block, offset - 15);
        block.write(expected, 0, offset);
        block.write(offset);
        block.write(offset >>> 8);
        if (extra >= 15) writeLength(block, extra - 15);
        block.write(tail.length << 4);
        block.writeBytes(tail);
        return new RawMatch(block.toByteArray(), expected);
    }

    private static byte[] literalBlock(int length, int seed) {
        byte[] literals = new byte[length];
        for (int i = 0; i < length; i++) literals[i] = (byte) (seed + i * 37);
        ByteArrayOutputStream block = new ByteArrayOutputStream();
        block.write(Math.min(length, 15) << 4);
        if (length >= 15) writeLength(block, length - 15);
        block.writeBytes(literals);
        return block.toByteArray();
    }

    private static void writeLength(ByteArrayOutputStream out, int value) {
        while (value >= 255) {
            out.write(255);
            value -= 255;
        }
        out.write(value);
    }

    private static byte[] referenceDecode(byte[] block, int originalLength) {
        byte[] output = new byte[originalLength];
        int n = REFERENCE.safeDecompressor().decompress(block, 0, block.length, output, 0, originalLength);
        assertEquals(originalLength, n);
        return output;
    }

    private static byte[] secondCandidateCorpus(int shift) {
        byte[] source = new byte[96 + shift];
        new Random(0x51C0 + shift).nextBytes(source);
        byte[] longer = "ABCDEFGHIJKL".getBytes(StandardCharsets.ISO_8859_1);
        byte[] shorter = "ABCDXqrstuvw".getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(longer, 0, source, 8 + shift, longer.length);
        System.arraycopy(shorter, 0, source, 24 + shift, shorter.length);
        System.arraycopy(longer, 0, source, 40 + shift, longer.length);
        return source;
    }

    private static boolean hasMatchDistance(byte[] block, int wanted) {
        int ip = 0;
        while (ip < block.length) {
            int token = block[ip++] & 0xFF;
            int literalLength = token >>> 4;
            if (literalLength == 15) {
                int b;
                do {
                    b = block[ip++] & 0xFF;
                    literalLength += b;
                } while (b == 255);
            }
            ip += literalLength;
            if (ip >= block.length) return false;
            int distance = (block[ip] & 0xFF) | ((block[ip + 1] & 0xFF) << 8);
            ip += 2;
            if (distance == wanted) return true;
            if ((token & 15) == 15) {
                int b;
                do {
                    b = block[ip++] & 0xFF;
                } while (b == 255);
            }
        }
        return false;
    }

    private static byte[] candidateCorpus(int family, int trial) {
        int length = 96 + trial * 37;
        byte[] out = new byte[length];
        Random random = new Random(0x1234000L + family * 1000 + trial);
        random.nextBytes(out);
        switch (family) {
            case 0 -> {
                byte[] shortPattern = {31, 47, 59, 83};
                for (int at : new int[]{12, 16, 23, 25}) {
                    if (at + shortPattern.length + 8 < out.length) {
                        System.arraycopy(shortPattern, 0, out, at, shortPattern.length);
                    }
                }
                Arrays.fill(out, 35, Math.min(out.length - 5, 65), (byte) 0x77);
            }
            case 1 -> {
                byte[] prefix = {1, 2, 3, 4, 5, 6, 7};
                System.arraycopy(prefix, 0, out, 4, prefix.length);
                System.arraycopy(out, 4, out, 20, 4);
                System.arraycopy(out, 3, out, 21, 7);
                Arrays.fill(out, 40, Math.min(out.length - 5, 52), (byte) 9);
            }
            case 2 -> {
                for (int i = 8; i < out.length - 5; i++) out[i] = (byte) (i % (3 + trial % 5));
            }
            case 3 -> {
                int period = 5 + trial % 7;
                byte[] periodBytes = new byte[period];
                random.nextBytes(periodBytes);
                for (int i = 0; i < out.length; i++) out[i] = periodBytes[i % period];
            }
            case 4 -> {
                for (int at = 4; at + 20 < out.length; at += 23) {
                    Arrays.fill(out, at, at + 4 + trial % 9, (byte) (at + trial));
                }
            }
            default -> {
                byte[] record = "JFR event chunk thread=main\0".getBytes();
                for (int i = 0; i < out.length; i++) {
                    out[i] = i % 41 == 0 ? (byte) trial : record[i % record.length];
                }
            }
        }
        return out;
    }

    private static void writeHeader(ByteArrayOutputStream out, int flg, int bd) {
        out.writeBytes(new byte[]{4, 0x22, 0x4D, 0x18, (byte) flg, (byte) bd});
        byte[] descriptor = {(byte) flg, (byte) bd};
        out.write((XXHash32.hash(descriptor, 0, descriptor.length) >>> 8) & 0xFF);
    }

    private static void writeLE32(ByteArrayOutputStream out, int value) {
        out.write(value);
        out.write(value >>> 8);
        out.write(value >>> 16);
        out.write(value >>> 24);
    }

    private static byte[] femtoFrameDecode(byte[] frame) throws IOException {
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
            return in.readAllBytes();
        }
    }

    private static byte[] referenceFrameDecode(byte[] frame) throws IOException {
        try (net.jpountz.lz4.LZ4FrameInputStream in =
                     new net.jpountz.lz4.LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
            return in.readAllBytes();
        }
    }
}
