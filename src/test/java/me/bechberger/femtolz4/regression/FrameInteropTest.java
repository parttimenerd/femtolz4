package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4Exception;
import me.bechberger.femtolz4.LZ4FrameInputStream;
import me.bechberger.femtolz4.LZ4FrameOutputStream;
import me.bechberger.femtolz4.XXHash32;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4FrameOutputStream.BLOCKSIZE;
import net.jpountz.lz4.LZ4FrameOutputStream.FLG.Bits;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** differential coverage using real CLI-produced dependent blocks. */
class FrameInteropTest {
    private static final int K64 = 64 * 1024;
    private static final int[] BLOCK_SIZES = {K64, 256 * 1024, 1024 * 1024, 4 * 1024 * 1024};
    private static final BLOCKSIZE[] REF_BLOCK_SIZES = {
            BLOCKSIZE.SIZE_64KB, BLOCKSIZE.SIZE_256KB, BLOCKSIZE.SIZE_1MB, BLOCKSIZE.SIZE_4MB
    };

    @Test
    void cliFrameOptionMatrixDecodesWithGenuineCrossBlockHistory() throws Exception {
        assumeTrue(cliAvailable(), "lz4 CLI not installed");
        Path dir = Files.createTempDirectory(Path.of("target"), "cli-matrix-");
        try {
            for (int blockIndex = 0; blockIndex < BLOCK_SIZES.length; blockIndex++) {
                int blockSize = BLOCK_SIZES[blockIndex];
                byte[] original = repeatedJfrLikeData(blockSize + 4097);
                Path input = dir.resolve("input.bin");
                Files.write(input, original);
                for (boolean linked : new boolean[]{false, true}) {
                    for (boolean blockChecksum : new boolean[]{false, true}) {
                        for (boolean contentChecksum : new boolean[]{false, true}) {
                            for (boolean contentSize : new boolean[]{false, true}) {
                                List<String> command = new ArrayList<>(List.of("lz4", "-q", "-f", "-1"));
                                command.addAll(singleThreadArgs());
                                command.add("-B" + (blockIndex + 4));
                                command.add(linked ? "-BD" : "-BI");
                                if (blockChecksum) command.add("-BX");
                                if (!contentChecksum) command.add("--no-frame-crc");
                                if (contentSize) command.add("--content-size");
                                command.add(input.toString());
                                Path encoded = dir.resolve("frame.lz4");
                                command.add(encoded.toString());
                                run(command, 30);
                                String label = "block=" + blockSize + ", linked=" + linked
                                        + ", blockChecksum=" + blockChecksum + ", contentChecksum=" + contentChecksum
                                        + ", contentSize=" + contentSize;
                                byte[] frame = Files.readAllBytes(encoded);
                                assertArrayEquals(original, readFemto(frame), label + " (femto)");
                                if (!linked) {
                                    assertArrayEquals(original, readReference(frame), label + " (reference oracle)");
                                }
                                Files.delete(encoded);
                            }
                        }
                    }
                }
                Files.delete(input);
            }
        } finally {
            deleteTree(dir);
        }
    }

    @Test
    void femtoFramesAtLowestAndHighestLevelsDecodeWithCliAndReference() throws Exception {
        assumeTrue(cliAvailable(), "lz4 CLI not installed");
        Path dir = Files.createTempDirectory(Path.of("target"), "femto-cli-");
        try {
            for (int blockSize : BLOCK_SIZES) {
                byte[] original = repeatedJfrLikeData(blockSize + 117);
                for (int level : new int[]{1, 9}) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(bytes, blockSize, level)) {
                        out.write(original, 0, 119);
                        out.flush();
                        out.write(original, 119, original.length - 119);
                    }
                    byte[] frame = bytes.toByteArray();
                    String label = "block=" + blockSize + ", level=" + level;
                    assertArrayEquals(original, readReference(frame), label + " (reference)");
                    Path encoded = dir.resolve("frame.lz4");
                    Path decoded = dir.resolve("decoded.bin");
                    Files.write(encoded, frame);
                    run(List.of("lz4", "-q", "-f", "-d", encoded.toString(), decoded.toString()), 30);
                    assertArrayEquals(original, Files.readAllBytes(decoded), label + " (CLI)");
                    Files.delete(encoded);
                    Files.delete(decoded);
                }
            }
        } finally {
            deleteTree(dir);
        }
    }

    @Test
    void linkedMaximumDistanceMatchesSurviveFullHistoryRotationAtEveryBlockSize() throws Exception {
        for (int blockSize : BLOCK_SIZES) {
            byte[] history = new byte[K64];
            new Random(0x65535L + blockSize).nextBytes(history);
            // One 64K raw prefix and two full matches, with history rotation between them.
            byte[] original = new byte[K64 + 2 * blockSize];
            System.arraycopy(history, 0, original, 0, K64);
            ByteArrayOutputStream frame = new ByteArrayOutputStream();
            int flg = 0x5C; // linked blocks, block + content checksums, content size
            int bd = blockSizeToBd(blockSize);
            frame.write(new byte[]{4, 0x22, 0x4D, 0x18, (byte) flg, (byte) bd});
            writeLE64(frame, original.length);
            byte[] descriptor = Arrays.copyOfRange(frame.toByteArray(), 4, 14);
            frame.write((XXHash32.hash(descriptor, 0, descriptor.length) >>> 8) & 0xFF);
            writeFrameBlock(frame, history, true);
            byte[] previous = history;
            for (int blockNumber = 0; blockNumber < 2; blockNumber++) {
                byte[] decoded = new byte[blockSize];
                byte[] retainedHistory = Arrays.copyOfRange(previous, previous.length - K64, previous.length);
                for (int i = 0; i < decoded.length - 5; i++) {
                    decoded[i] = i < 65535 ? retainedHistory[1 + i] : decoded[i - 65535];
                }
                Arrays.fill(decoded, decoded.length - 5, decoded.length, (byte) (0xA0 + blockNumber));
                System.arraycopy(decoded, 0, original, K64 + blockNumber * blockSize, blockSize);
                writeFrameBlock(frame, historyMatchBlock(decoded.length - 5, 65535, 0xA0 + blockNumber), false);
                previous = decoded;
            }
            writeLE32(frame, 0);
            writeLE32(frame, XXHash32.hash(original, 0, original.length));
            byte[] encoded = frame.toByteArray();
            assertArrayEquals(original, readFemto(encoded), "max-distance linked blockSize=" + blockSize);
            assertArrayEquals(original, decodeWithCli(encoded), "CLI validity oracle blockSize=" + blockSize);
        }
    }

    @Test
    void shortRawBlocksRotateAFullLinkedHistoryBeforeMaximumDistanceMatch() throws Exception {
        for (int shortLength : new int[]{1, 2, 15, 16, 17, 255, 256, 4097, K64 - 1}) {
            byte[] initial = new byte[K64];
            new Random(0x123400 + shortLength).nextBytes(initial);
            byte[] shortRaw = new byte[shortLength];
            new Random(0x567800 + shortLength).nextBytes(shortRaw);
            byte[] history = new byte[K64];
            System.arraycopy(initial, shortLength, history, 0, K64 - shortLength);
            System.arraycopy(shortRaw, 0, history, K64 - shortLength, shortLength);
            byte[] decoded = new byte[K64];
            System.arraycopy(history, 1, decoded, 0, K64 - 5);
            Arrays.fill(decoded, K64 - 5, K64, (byte) 0x7E);
            ByteArrayOutputStream expected = new ByteArrayOutputStream();
            expected.write(initial, 0, initial.length);
            expected.write(shortRaw, 0, shortRaw.length);
            expected.write(decoded, 0, decoded.length);
            byte[] original = expected.toByteArray();

            ByteArrayOutputStream frame = new ByteArrayOutputStream();
            frame.write(new byte[]{4, 0x22, 0x4D, 0x18, 0x54, 0x40}); // linked + both checksums
            byte[] descriptor = {0x54, 0x40};
            frame.write((XXHash32.hash(descriptor, 0, descriptor.length) >>> 8) & 0xFF);
            writeFrameBlock(frame, initial, true);
            writeFrameBlock(frame, shortRaw, true);
            writeFrameBlock(frame, historyMatchBlock(K64 - 5, 65535, 0x7E), false);
            writeLE32(frame, 0);
            writeLE32(frame, XXHash32.hash(original, 0, original.length));
            byte[] encoded = frame.toByteArray();
            assertArrayEquals(original, readFemto(encoded), "sliding history shortLength=" + shortLength);
            assertArrayEquals(original, decodeWithCli(encoded), "CLI validity for shortLength=" + shortLength);
        }
    }

    @Test
    void multithreadedCliAndMixedConcatenatedFramesKeepFrameStateSeparate() throws Exception {
        assumeTrue(cliAvailable(), "lz4 CLI not installed");
        Path dir = Files.createTempDirectory(Path.of("target"), "multithread-");
        try {
            byte[] original = repeatedJfrLikeData(16 * 1024 * 1024 + 123);
            Path input = dir.resolve("input.bin");
            Files.write(input, original);
            for (boolean linked : new boolean[]{false, true}) {
                Path encoded = dir.resolve("multi.lz4");
                run(List.of("lz4", "-q", "-f", "-1", "-T4", "-B4", linked ? "-BD" : "-BI",
                        "-BX", "--content-size", input.toString(), encoded.toString()), 60);
                assertArrayEquals(original, readFemto(Files.readAllBytes(encoded)),
                        "multithreaded CLI, linked=" + linked);
                Files.delete(encoded);
            }

            ByteArrayOutputStream concatenated = new ByteArrayOutputStream();
            ByteArrayOutputStream expected = new ByteArrayOutputStream();
            for (int blockIndex = 0; blockIndex < BLOCK_SIZES.length; blockIndex++) {
                byte[] part = Arrays.copyOf(original, BLOCK_SIZES[blockIndex] + 31);
                expected.write(part, 0, part.length);
                Files.write(input, part);
                Path encoded = dir.resolve("part.lz4");
                List<String> encode = new ArrayList<>(List.of("lz4", "-q", "-f", "-1"));
                encode.addAll(singleThreadArgs());
                encode.addAll(List.of("-B" + (blockIndex + 4), blockIndex % 2 == 0 ? "-BD" : "-BI", "-BX",
                        "--content-size", input.toString(), encoded.toString()));
                run(encode, 60);
                concatenated.write(Files.readAllBytes(encoded));
                Files.delete(encoded);
            }
            assertArrayEquals(expected.toByteArray(), readFemto(concatenated.toByteArray()));
        } finally {
            deleteTree(dir);
        }
    }

    @Test
    void legalDescriptorCombinationsWithDictionaryIdContinueToDecode() throws Exception {
        byte[] original = repeatedJfrLikeData(2 * K64 + 33);
        for (int blockIndex = 0; blockIndex < BLOCK_SIZES.length; blockIndex++) {
            for (boolean linked : new boolean[]{false, true}) {
                for (boolean blockChecksum : new boolean[]{false, true}) {
                    for (boolean contentChecksum : new boolean[]{false, true}) {
                    for (boolean contentSize : new boolean[]{false, true}) {
                        int flg = 0x41 | (linked ? 0 : 0x20) | (blockChecksum ? 0x10 : 0)
                                | (contentChecksum ? 0x04 : 0) | (contentSize ? 0x08 : 0);
                        ByteArrayOutputStream frame = new ByteArrayOutputStream();
                        frame.write(new byte[]{4, 0x22, 0x4D, 0x18, (byte) flg, (byte) (0x40 + 0x10 * blockIndex)});
                        if (contentSize) writeLE64(frame, original.length);
                        writeLE32(frame, blockIndex == 0 ? 0 : blockIndex == 1 ? 0xFFFFFFFF : 0x89ABCDEF);
                        byte[] descriptor = Arrays.copyOfRange(frame.toByteArray(), 4, contentSize ? 18 : 10);
                        frame.write((XXHash32.hash(descriptor, 0, descriptor.length) >>> 8) & 0xFF);
                        // Raw blocks carry no external dictionary references, so DictID is only an identifier.
                        for (int off = 0; off < original.length; ) {
                            int n = Math.min(BLOCK_SIZES[blockIndex], original.length - off);
                            writeLE32(frame, n | 0x80000000);
                            frame.write(original, off, n);
                            if (blockChecksum) writeLE32(frame, XXHash32.hash(original, off, n));
                            off += n;
                        }
                        writeLE32(frame, 0);
                        if (contentChecksum) writeLE32(frame, XXHash32.hash(original, 0, original.length));
                        assertArrayEquals(original, readFemto(frame.toByteArray()),
                                "descriptor block=" + blockIndex + " linked=" + linked
                                        + " blockChecksum=" + blockChecksum + " contentChecksum=" + contentChecksum
                                        + " contentSize=" + contentSize);
                    }
                    }
                }
            }
        }
    }

    @Test
    void skippableMagicVariantsAndEmptyFramesComposeWithoutLosingPayload() throws Exception {
        byte[] one = repeatedJfrLikeData(1000);
        byte[] two = repeatedJfrLikeData(2000);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        for (int variant = 0; variant < 16; variant++) {
            writeLE32(encoded, 0x184D2A50 | variant);
            writeLE32(encoded, variant % 3);
            encoded.write(new byte[variant % 3]);
            encoded.write(femtoFrame(variant % 2 == 0 ? new byte[0] : one));
        }
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(encoded.toByteArray()))) {
            assertArrayEquals(one, in.readNBytes(one.length), "first payload after skippable/empty sequence");
        }
        // Read the complete stream independently; odd variants carry the payload.
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(encoded.toByteArray()))) {
            byte[] expected = new byte[8 * one.length];
            for (int i = 0; i < 8; i++) System.arraycopy(one, 0, expected, i * one.length, one.length);
            assertArrayEquals(expected, in.readAllBytes());
        }
        encoded.write(femtoFrame(two));
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(encoded.toByteArray()))) {
            byte[] expected = new byte[8 * one.length + two.length];
            for (int i = 0; i < 8; i++) System.arraycopy(one, 0, expected, i * one.length, one.length);
            System.arraycopy(two, 0, expected, 8 * one.length, two.length);
            assertArrayEquals(expected, in.readAllBytes());
        }
    }

    @Test
    void finalAndTruncatedSkippableFramesAndSkipFallbackHaveDefinedBoundaries() throws Exception {
        byte[] data = {9, 8, 7, 6, 5};
        byte[] frame = femtoFrame(data);
        ByteArrayOutputStream valid = new ByteArrayOutputStream();
        valid.write(frame, 0, frame.length);
        writeLE32(valid, 0x184D2A5F);
        writeLE32(valid, 3);
        valid.write(new byte[]{1, 2, 3}, 0, 3);
        assertArrayEquals(data, readFemto(valid.toByteArray()), "final skippable frame then EOF");

        class NoSkipInput extends ByteArrayInputStream {
            NoSkipInput(byte[] bytes) { super(bytes); }
            @Override public long skip(long n) { return 0; }
            @Override public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, 1));
            }
        }
        ByteArrayOutputStream prefixed = new ByteArrayOutputStream();
        writeLE32(prefixed, 0x184D2A51);
        writeLE32(prefixed, 17);
        prefixed.write(new byte[17], 0, 17);
        prefixed.write(frame, 0, frame.length);
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(new NoSkipInput(prefixed.toByteArray()))) {
            assertArrayEquals(data, in.readAllBytes(), "skip() zero fallback and one-byte bulk reads");
        }

        for (int length = 0; length < 4; length++) {
            ByteArrayOutputStream truncated = new ByteArrayOutputStream();
            writeLE32(truncated, 0x184D2A50);
            truncated.write(new byte[]{3, 0, 0, 0}, 0, length);
            ByteArrayOutputStream afterFrame = new ByteArrayOutputStream();
            afterFrame.write(frame, 0, frame.length);
            afterFrame.write(truncated.toByteArray(), 0, truncated.size());
            assertThrows(LZ4Exception.class,
                    () -> readFemto(afterFrame.toByteArray()), "truncated skippable size length=" + length);
        }
        for (int payloadLength : new int[]{0, 2}) {
            ByteArrayOutputStream truncated = new ByteArrayOutputStream();
            truncated.write(frame, 0, frame.length);
            writeLE32(truncated, 0x184D2A50);
            writeLE32(truncated, 3);
            truncated.write(new byte[]{1, 2, 3}, 0, payloadLength);
            assertThrows(LZ4Exception.class,
                    () -> readFemto(truncated.toByteArray()), "truncated skippable payload=" + payloadLength);
        }
    }

    @Test
    void singleFrameStopsAfterChecksumWithContentSizeAndDictionaryId() throws Exception {
        byte[] data = {4, 5, 6};
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(new byte[]{4, 0x22, 0x4D, 0x18, 0x7D, 0x40});
        writeLE64(frame, data.length);
        writeLE32(frame, 0xFFFFFFFF);
        byte[] descriptor = Arrays.copyOfRange(frame.toByteArray(), 4, 18);
        frame.write((XXHash32.hash(descriptor, 0, descriptor.length) >>> 8) & 0xFF);
        writeLE32(frame, data.length | 0x80000000);
        frame.write(data, 0, data.length);
        writeLE32(frame, XXHash32.hash(data, 0, data.length));
        writeLE32(frame, 0);
        writeLE32(frame, XXHash32.hash(data, 0, data.length));
        byte[] footer = {11, 22, 33, 44, 55};
        ByteArrayOutputStream complete = new ByteArrayOutputStream();
        complete.write(frame.toByteArray(), 0, frame.size());
        complete.write(footer, 0, footer.length);
        ByteArrayInputStream underlying = new ByteArrayInputStream(complete.toByteArray());
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(underlying, true)) {
            assertArrayEquals(data, in.readAllBytes());
        }
        assertArrayEquals(footer, underlying.readAllBytes());
    }

    @Test
    void compressionRatioHasNoTenfoldCliffAgainstReferenceOnStructuredData() throws Exception {
        int length = 512 * 1024;
        List<byte[]> patterns = new ArrayList<>();
        patterns.add(new byte[length]);
        patterns.add(repeatedJfrLikeData(length));
        for (int period : new int[]{1, 2, 4, 7, 16, 31, 257, 4096}) {
            byte[] data = new byte[length];
            Random random = new Random(period);
            byte[] prefix = new byte[period];
            random.nextBytes(prefix);
            for (int i = 0; i < length; i++) data[i] = prefix[i % period];
            patterns.add(data);
        }
        for (int spacing : new int[]{13, 127, 1021, 8191, 65537}) {
            byte[] data = new byte[length];
            for (int i = 0; i < length; i++) {
                data[i] = i % spacing < 64 ? (byte) (i / spacing) : (byte) (i * 31 + i / 7);
            }
            patterns.add(data);
        }
        int index = 0;
        for (byte[] data : patterns) {
            for (int level : new int[]{1, 9}) {
                byte[] femto = femtoFrame(data, level);
                byte[] reference = referenceFrame(data, level, BLOCKSIZE.SIZE_64KB);
                assertArrayEquals(data, readReference(femto),
                        "femto output must decode, pattern=" + index + ", level=" + level);
                double ratio = (double) femto.length / reference.length;
                assertTrue(ratio < 10.0,
                        "10x compression ratio cliff, pattern=" + index + ", level=" + level
                                + ", femto=" + femto.length + ", reference=" + reference.length + ", ratio=" + ratio);
            }
            index++;
        }
    }

    @Test
    void compressionRatioHasNoTenfoldCliffAtAnyBlockSize() throws Exception {
        for (int blockIndex = 0; blockIndex < BLOCK_SIZES.length; blockIndex++) {
            int blockSize = BLOCK_SIZES[blockIndex];
            int length = 2 * blockSize + 123;
            byte[][] patterns = {
                    new byte[length],
                    repeatedJfrLikeData(length),
                    alternatingEntropyAndRuns(length)
            };
            for (int pattern = 0; pattern < patterns.length; pattern++) {
                byte[] data = patterns[pattern];
                for (int level : new int[]{1, 9}) {
                    byte[] femto = femtoFrame(data, level, blockSize);
                    byte[] reference = referenceFrame(data, level, REF_BLOCK_SIZES[blockIndex]);
                    assertArrayEquals(data, readReference(femto),
                            "ratio input decode block=" + blockSize + " pattern=" + pattern + " level=" + level);
                    double ratio = (double) femto.length / reference.length;
                    assertTrue(ratio < 10.0,
                            "10x ratio cliff block=" + blockSize + " pattern=" + pattern + " level=" + level
                                    + ", femto=" + femto.length + ", reference=" + reference.length + ", ratio=" + ratio);
                }
            }
        }
    }

    @Test
    void deterministicStructuredRatioSweepHasNoTenfoldCliff() throws Exception {
        int length = 128 * 1024;
        for (int family = 0; family < 4; family++) {
            for (int trial = 0; trial < 20; trial++) {
                byte[] data = structuredRatioPattern(family, trial, length);
                for (int level : new int[]{1, 9}) {
                    byte[] femto = femtoFrame(data, level);
                    byte[] reference = referenceFrame(data, level, BLOCKSIZE.SIZE_64KB);
                    assertArrayEquals(data, readReference(femto),
                            "sweep decode family=" + family + " trial=" + trial + " level=" + level);
                    double ratio = (double) femto.length / reference.length;
                    assertTrue(ratio < 10.0,
                            "ratio cliff family=" + family + " trial=" + trial + " level=" + level
                                    + ", femto=" + femto.length + ", reference=" + reference.length + ", ratio=" + ratio);
                }
            }
        }
    }

    private static byte[] historyMatchBlock(int matchLength, int offset, int tailByte) {
        if (matchLength < 4) throw new IllegalArgumentException();
        ByteArrayOutputStream block = new ByteArrayOutputStream();
        int extra = matchLength - 4;
        block.write(Math.min(extra, 15));
        block.write(offset & 0xFF);
        block.write(offset >>> 8);
        if (extra >= 15) writeLength(block, extra - 15);
        block.write(0x50); // mandatory final five-literal sequence
        byte[] tail = {(byte) tailByte, (byte) tailByte, (byte) tailByte, (byte) tailByte, (byte) tailByte};
        block.write(tail, 0, tail.length);
        return block.toByteArray();
    }

    private static void writeFrameBlock(ByteArrayOutputStream frame, byte[] payload, boolean raw) {
        writeLE32(frame, payload.length | (raw ? 0x80000000 : 0));
        frame.write(payload, 0, payload.length);
        writeLE32(frame, XXHash32.hash(payload, 0, payload.length));
    }

    private static int blockSizeToBd(int blockSize) {
        for (int i = 0; i < BLOCK_SIZES.length; i++) if (BLOCK_SIZES[i] == blockSize) return 0x40 + i * 0x10;
        throw new IllegalArgumentException();
    }

    private static byte[] femtoFrame(byte[] data) throws IOException {
        return femtoFrame(data, 1);
    }

    private static byte[] femtoFrame(byte[] data, int level) throws IOException {
        return femtoFrame(data, level, K64);
    }

    private static byte[] femtoFrame(byte[] data, int level, int blockSize) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(bytes, blockSize, level)) {
            out.write(data);
        }
        return bytes.toByteArray();
    }

    private static byte[] referenceFrame(byte[] data, int level, BLOCKSIZE blockSize) throws IOException {
        List<Bits> bits = new ArrayList<>();
        bits.add(Bits.BLOCK_INDEPENDENCE);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        var compressor = level == 1 ? LZ4Factory.safeInstance().fastCompressor()
                : LZ4Factory.safeInstance().highCompressor();
        try (net.jpountz.lz4.LZ4FrameOutputStream out = new net.jpountz.lz4.LZ4FrameOutputStream(
                bytes, blockSize, -1, compressor,
                net.jpountz.xxhash.XXHashFactory.safeInstance().hash32(), bits.toArray(Bits[]::new))) {
            out.write(data);
        }
        return bytes.toByteArray();
    }

    private static byte[] decodeWithCli(byte[] frame) throws Exception {
        assumeTrue(cliAvailable(), "lz4 CLI not installed");
        Path dir = Files.createTempDirectory(Path.of("target"), "single-");
        try {
            Path encoded = dir.resolve("frame.lz4");
            Path decoded = dir.resolve("out.bin");
            Files.write(encoded, frame);
            run(List.of("lz4", "-q", "-f", "-d", encoded.toString(), decoded.toString()), 30);
            return Files.readAllBytes(decoded);
        } finally {
            deleteTree(dir);
        }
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

    private static void writeLE64(ByteArrayOutputStream out, long value) {
        writeLE32(out, (int) value);
        writeLE32(out, (int) (value >>> 32));
    }

    private static byte[] structuredRatioPattern(int family, int trial, int length) {
        byte[] data = new byte[length];
        Random random = new Random(0x51A7E000L + family * 1000 + trial);
        switch (family) {
            case 0 -> {
                int period = 7 + trial * 13;
                byte[] prefix = new byte[period];
                random.nextBytes(prefix);
                int noiseDistance = 31 + trial * 101;
                for (int i = 0; i < length; i++) {
                    data[i] = i % noiseDistance == 0 ? (byte) random.nextInt() : prefix[i % period];
                }
            }
            case 1 -> {
                int stride = 17 + trial * 37;
                int markerLength = 4 + trial * 3;
                byte[] marker = new byte[markerLength];
                random.nextBytes(marker);
                for (int i = 0; i < length; i++) data[i] = (byte) random.nextInt();
                for (int start = trial; start + markerLength <= length; start += stride) {
                    System.arraycopy(marker, 0, data, start, markerLength);
                }
            }
            case 2 -> {
                for (int i = 0; i < length; ) {
                    int mixed = Math.min(1 + trial * 19, length - i);
                    for (int j = 0; j < mixed; j++) data[i + j] = (byte) random.nextInt(4 + trial);
                    i += mixed;
                    int run = Math.min(3 + trial * 29, length - i);
                    Arrays.fill(data, i, i + run, (byte) trial);
                    i += run;
                }
            }
            case 3 -> {
                byte[] record = "{\"event\":\"AllocationSample\",\"class\":\"java.lang.Object\",\"thread\":0}"
                        .getBytes(StandardCharsets.UTF_8);
                for (int i = 0; i < length; i++) {
                    if (i % record.length == record.length - 2) {
                        data[i] = (byte) ('a' + (i / record.length + trial) % 26);
                    } else {
                        data[i] = record[i % record.length];
                    }
                }
            }
            default -> throw new AssertionError(family);
        }
        return data;
    }

    private static byte[] alternatingEntropyAndRuns(int length) {
        byte[] data = new byte[length];
        Random random = new Random(length * 31L);
        for (int start = 0; start < length; ) {
            int entropyLength = Math.min(1000 + start % 3000, length - start);
            for (int i = 0; i < entropyLength; i++) data[start + i] = (byte) random.nextInt();
            start += entropyLength;
            int runLength = Math.min(64 + start % 4096, length - start);
            Arrays.fill(data, start, start + runLength, (byte) (start / 4096));
            start += runLength;
        }
        return data;
    }

    private static byte[] repeatedJfrLikeData(int length) {
        byte[] phrase = ("{\"type\":\"jdk.ExecutionSample\",\"stackTrace\":[\"a\",\"b\",\"c\"],"
                + "\"thread\":\"jfr-worker\",\"weight\":731}\n").getBytes(StandardCharsets.UTF_8);
        byte[] result = new byte[length];
        for (int i = 0; i < length; i++) result[i] = phrase[i % phrase.length];
        return result;
    }

    private static boolean cliAvailable() throws Exception {
        try {
            Process process = new ProcessBuilder("lz4", "--version").redirectErrorStream(true).start();
            process.getInputStream().readNBytes(256);
            return process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static List<String> singleThreadArgs;

    /**
     * {@code -T1} (one thread: blocks may reference earlier blocks) exists since lz4 1.10, where compression is
     * multithreaded by default; older versions are single-threaded and reject the option.
     */
    private static synchronized List<String> singleThreadArgs() throws Exception {
        if (singleThreadArgs == null) {
            Path dir = Files.createTempDirectory("lz4-probe");
            try {
                Path in = dir.resolve("in.bin");
                Files.write(in, new byte[]{1, 2, 3});
                Process p = new ProcessBuilder("lz4", "-q", "-f", "-1", "-T1", in.toString(),
                        dir.resolve("out.lz4").toString()).redirectErrorStream(true).start();
                p.getInputStream().readAllBytes();
                singleThreadArgs = p.waitFor() == 0 ? List.of("-T1") : List.of();
            } finally {
                try (var files = Files.list(dir)) {
                    for (Path f : files.toList()) Files.deleteIfExists(f);
                }
                Files.deleteIfExists(dir);
            }
        }
        return singleThreadArgs;
    }

    private static void run(List<String> command, int timeoutSeconds) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor();
            throw new AssertionError("command timed out: " + command);
        }
        byte[] output = process.getInputStream().readNBytes(2048);
        assertEquals(0, process.exitValue(), () -> command + ": " + new String(output, StandardCharsets.UTF_8));
    }

    private static byte[] readFemto(byte[] frame) throws IOException {
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
            return in.readAllBytes();
        }
    }

    private static byte[] readReference(byte[] frame) throws IOException {
        try (net.jpountz.lz4.LZ4FrameInputStream in =
                     new net.jpountz.lz4.LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
            return in.readAllBytes();
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var paths = Files.list(dir)) {
            for (Path path : paths.toList()) Files.deleteIfExists(path);
        }
        Files.deleteIfExists(dir);
    }
}
