package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4Exception;
import me.bechberger.femtolz4.LZ4FrameInputStream;
import me.bechberger.femtolz4.LZ4FrameOutputStream;
import me.bechberger.femtolz4.XXHash32;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.xxhash.XXHashFactory;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** adversarial stream, command-line, and large-stream probes. */
class StreamAndCliRobustnessTest {
    private static final int K64 = 64 * 1024;

    /** Run with mode zero-progress-read in a time-bounded child JVM. */
    @Test
    void zeroProgressUnderlyingReadMustNotHangFrameDecoder() throws Exception {
        ChildResult result = runChild("zero-progress-read", "64m", 3);
        assertEquals(0, result.exitCode(),
                "decoder did not reject a zero-progress stream within the deadline: " + result.output());
    }

    /** Run with mode close-failure. */
    @Test
    void closeFailureStillClosesUnderlyingOutput() {
        ChildResult result;
        try {
            result = runChild("close-failure", "64m", 10);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        assertEquals(0, result.exitCode(), result.output());
    }

    /** Run with mode main-same-file in a child because Main may call System.exit. */
    @Test
    void mainRefusesToCompressAFileOntoItself() throws Exception {
        Path tempDir = Files.createTempDirectory(Path.of("target"), "main-");
        Path input = tempDir.resolve("input.jfr");
        try {
            byte[] original = "irreplaceable JFR segment".getBytes(StandardCharsets.UTF_8);
            Files.write(input, original);
            ChildResult result = runChild("main-same-file", "64m", 10, input.toString());
            assertArrayEquals(original, Files.readAllBytes(input), "the source must not be destroyed");
            assertTrue(result.exitCode() != 0, "same input/output path must be rejected: " + result.output());
        } finally {
            Files.deleteIfExists(input);
            Files.deleteIfExists(tempDir);
        }
    }

    @Test
    void xxHashRejectsNegativeLengthInsteadOfInventingAHash() {
        byte[] input = {1, 2, 3, 4};
        assertThrows(RuntimeException.class,
                () -> XXHashFactory.safeInstance().hash32().hash(input, 0, -1, 0));
        assertThrows(RuntimeException.class, () -> XXHash32.hash(input, 0, -1));
    }

    @Test
    void xxHashMatchesReferenceForAllShortLengthsAndRandomOffsets() {
        Random random = new Random(0xC0FFEE);
        for (int length = 0; length <= 100; length++) {
            for (int offset = 0; offset < 7; offset++) {
                byte[] input = new byte[length + offset + 9];
                random.nextBytes(input);
                // Public femtolz4 hashing is seed-zero only.
                int expected = XXHashFactory.safeInstance().hash32().hash(input, offset, length, 0);
                assertEquals(expected, XXHash32.hash(input, offset, length),
                        "length=" + length + " offset=" + offset);
            }
        }
        for (int trial = 0; trial < 100; trial++) {
            int length = 1 + random.nextInt(4096);
            byte[] input = new byte[length + 19];
            random.nextBytes(input);
            int offset = random.nextInt(20);
            assertEquals(XXHashFactory.safeInstance().hash32().hash(input, offset, length, 0),
                    XXHash32.hash(input, offset, length));
        }
    }

    @Test
    void blockAndFrameCorruptionStaysBoundedAndRejectsChecksumFailures() throws Exception {
        byte[] original = new byte[2048];
        new Random(0xBAD5EED).nextBytes(original);
        for (int i = 0; i < original.length; i += 16) original[i] = 0;
        byte[] compressed = LZ4JavaAccessor.compress(original);
        for (int length = 0; length < compressed.length; length++) {
            assertBlockTerminates(Arrays.copyOf(compressed, length), original.length);
        }
        for (int i = 0; i < compressed.length; i++) {
            byte[] changed = compressed.clone();
            changed[i] ^= 1;
            assertBlockTerminates(changed, original.length);
        }

        byte[] frame = referenceChecksummedFrame(original);
        for (int length = 0; length <= frame.length; length++) {
            assertFrameTerminates(Arrays.copyOf(frame, length));
        }
        for (int i = 7; i < frame.length; i++) {
            byte[] changed = frame.clone();
            changed[i] ^= 1;
            byte[] mutated = changed;
            try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(mutated))) {
                byte[] decoded = in.readAllBytes();
                assertArrayEquals(original, decoded,
                        "checksummed frame returned wrong data after a bit flip at " + i);
            } catch (LZ4Exception expected) {
                // Any detected corruption is fine.
            }
        }
    }

    @Test
    void declaredHugeSizesAndLengthRunsFailWithoutLargeAllocation() throws Exception {
        ChildResult result = runChild("size-bombs", "64m", 10);
        assertEquals(0, result.exitCode(), result.output());
    }

    @Test
    void callerDestinationCanariesSurviveMalformedAndBoundaryMatches() {
        byte[][] invalid = {
                {0x11, 'A', 0, 0},
                {0x11, 'A', 2, 0},
                {0x1F, 'A', 1, 0, (byte) 255, 0},
                {(byte) 0xF0, (byte) 255, 0},
                {0x10, 'A'}
        };
        for (byte[] block : invalid) {
            byte[] destination = new byte[80];
            Arrays.fill(destination, (byte) 0x6D);
            try {
                LZ4.decompress(block, 0, block.length, destination, 16, 32);
            } catch (LZ4Exception | IndexOutOfBoundsException expected) {
                // Malformed input may fail; the caller-visible canaries still must not move.
            }
            for (int i = 0; i < 16; i++) assertEquals((byte) 0x6D, destination[i]);
            for (int i = 48; i < destination.length; i++) assertEquals((byte) 0x6D, destination[i]);
        }
    }

    @Test
    void sixteenIndependentWorkersProduceReferenceCompatibleOutput() throws Exception {
        int threads = 16;
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            var jobs = new java.util.ArrayList<java.util.concurrent.Callable<Void>>();
            for (int id = 0; id < threads; id++) {
                int worker = id;
                jobs.add(() -> {
                    byte[] input = new byte[12000 + worker];
                    new Random(worker).nextBytes(input);
                    for (int i = worker; i < input.length; i += 97) Arrays.fill(input, i, Math.min(i + 31, input.length), (byte) worker);
                    byte[] compressed = LZ4.compress(input, 1 + worker % 9);
                    byte[] restored = LZ4Factory.safeInstance().safeDecompressor().decompress(compressed, input.length);
                    assertArrayEquals(input, restored);
                    return null;
                });
            }
            for (var future : pool.invokeAll(jobs)) future.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void oneByteWritesFlushesAndReadsMatchCondensedDataUsage() throws Exception {
        byte[] original = new byte[4096];
        new Random(41).nextBytes(original);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(encoded, K64, 1)) {
            for (byte b : original) {
                out.write(b);
                out.flush();
            }
        }
        ByteArrayOutputStream decoded = new ByteArrayOutputStream();
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(encoded.toByteArray()), true)) {
            int b;
            while ((b = in.read()) >= 0) decoded.write(b);
        }
        assertArrayEquals(original, decoded.toByteArray());
    }

    @Test
    void dependentBlocksDecodeAcrossHistoryRotationWithChecksums() throws Exception {
        byte[] phrase = "JFR-history-rotation-".getBytes(StandardCharsets.US_ASCII);
        for (int trial = 0; trial < 8; trial++) {
            byte[] input = new byte[5 * K64 + 317 * trial];
            for (int i = 0; i < input.length; i++) input[i] = phrase[i % phrase.length];
            ByteArrayOutputStream frame = new ByteArrayOutputStream();
            frame.write(new byte[]{4, 0x22, 0x4D, 0x18, 0x54, 0x40});
            frame.write((XXHash32.hash(new byte[]{0x54, 0x40}, 0, 2) >>> 8) & 0xFF);
            for (int blockStart = 0, blockNumber = 0; blockStart < input.length; blockNumber++) {
                int blockLength = Math.min(K64, input.length - blockStart);
                byte[] payload;
                boolean raw = blockNumber == 0;
                if (raw) {
                    payload = Arrays.copyOfRange(input, blockStart, blockStart + blockLength);
                } else {
                    // A single match with offset 21 must start in the preceding block's history.
                    // The final 21 literals obey the LZ4 end-of-block restrictions.
                    ByteArrayOutputStream block = new ByteArrayOutputStream();
                    int matchLength = blockLength - phrase.length;
                    int matchExtra = matchLength - 4;
                    block.write(Math.min(matchExtra, 15));
                    block.write(phrase.length);
                    block.write(0);
                    if (matchExtra >= 15) writeLength(block, matchExtra - 15);
                    block.write(0xF0);
                    block.write(phrase.length - 15);
                    block.write(input, blockStart + blockLength - phrase.length, phrase.length);
                    payload = block.toByteArray();
                }
                writeLE32(frame, (raw ? 0x80000000 : 0) | payload.length);
                frame.write(payload);
                writeLE32(frame, XXHash32.hash(payload, 0, payload.length));
                blockStart += blockLength;
            }
            writeLE32(frame, 0);
            writeLE32(frame, XXHash32.hash(input, 0, input.length));
            byte[] encoded = frame.toByteArray();
            try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(encoded))) {
                assertArrayEquals(input, in.readAllBytes(), "dependent history trial " + trial);
            }
        }
    }

    @Test
    void frameStreamingAcrossTwoGiBUsesNo32BitPositionCounter() throws Exception {
        ChildResult result = runChild("over-2gib", "256m", 180);
        assertEquals(0, result.exitCode(), result.output());
    }

    /** Child entry point; public only so ProcessBuilder can invoke it without Maven. */
    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "zero-progress-read" -> zeroProgressReadChild();
            case "size-bombs" -> sizeBombChild();
            case "over-2gib" -> overTwoGiBChild();
            case "close-failure" -> closeFailureChild();
            case "main-same-file" -> me.bechberger.femtolz4.Main.main(
                    new String[]{"compress", args[1], args[1]});
            default -> throw new IllegalArgumentException(args[0]);
        }
    }

    private static void zeroProgressReadChild() throws Exception {
        byte[] frame;
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(encoded, K64, 1)) {
            out.write(new byte[]{1, 2, 3, 4});
        }
        frame = encoded.toByteArray();
        byte[] headerAndSize = Arrays.copyOf(frame, 11);
        InputStream zeroProgress = new InputStream() {
            int position;
            @Override public int read() {
                return position < headerAndSize.length ? headerAndSize[position++] & 0xFF : -1;
            }
            @Override public int read(byte[] b, int off, int len) {
                return 0; // no bytes, no EOF, forever
            }
        };
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(zeroProgress)) {
            in.read();
        } catch (LZ4Exception | IOException expected) {
            return; // Bounded rejection is the required behavior.
        }
        throw new AssertionError("zero progress was not rejected");
    }

    private static void sizeBombChild() throws Exception {
        int[] fields = {Integer.MAX_VALUE, -1, Integer.MIN_VALUE, 0x7FFF_FFFF, 0xFFFF_FFFF};
        for (int field : fields) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            bytes.write(new byte[]{4, 0x22, 0x4D, 0x18, 0x60, 0x40});
            bytes.write((XXHash32.hash(new byte[]{0x60, 0x40}, 0, 2) >>> 8) & 0xFF);
            writeLE32(bytes, field);
            try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                in.readAllBytes();
            } catch (LZ4Exception expected) {
                // expected
            }
        }
        byte[] lengths = new byte[8192];
        lengths[0] = (byte) 0xFF;
        Arrays.fill(lengths, 1, lengths.length, (byte) 0xFF);
        try {
            LZ4.decompress(lengths, 1024);
            throw new AssertionError("unterminated length run accepted");
        } catch (LZ4Exception expected) {
            // expected
        }
    }

    private static void overTwoGiBChild() throws Exception {
        final long amount = (2L * 1024 * 1024 * 1024) + 12345;
        if (amount <= Integer.MAX_VALUE) throw new AssertionError("test amount overflowed");
        class Generated extends InputStream {
            long remaining = amount;
            @Override public int read() {
                if (remaining == 0) return -1;
                remaining--;
                return 0x5A;
            }
            @Override public int read(byte[] b, int off, int len) {
                if (len == 0) return 0;
                if (remaining == 0) return -1;
                int n = (int) Math.min(len, remaining);
                Arrays.fill(b, off, off + n, (byte) 0x5A);
                remaining -= n;
                return n;
            }
        }
        class CountingOutput extends OutputStream {
            long count;
            @Override public void write(int b) { count++; }
            @Override public void write(byte[] b, int off, int len) { count += len; }
        }
        CountingOutput compressedSink = new CountingOutput();
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(compressedSink, 1024 * 1024, 1)) {
            new Generated().transferTo(out);
        }
        if (compressedSink.count <= 0 || compressedSink.count > amount / 50) {
            throw new AssertionError("unexpected compressed count " + compressedSink.count);
        }

        // Generate one valid raw-block frame containing the same >2 GiB payload, without a file.
        InputStream generatedFrame = new InputStream() {
            final byte[] header = {4, 0x22, 0x4D, 0x18, 0x60, 0x40,
                    (byte) ((XXHash32.hash(new byte[]{0x60, 0x40}, 0, 2) >>> 8) & 0xFF)};
            final byte[] blockSize = new byte[4];
            final byte[] endMark = new byte[4];
            final byte[] one = new byte[1];
            long dataRemaining = amount;
            int blockRemaining;
            int stage; // 0=header, 1=block size, 2=block data, 3=end mark, 4=EOF
            int index;
            @Override public int read() {
                int n = read(one, 0, 1);
                return n < 0 ? -1 : one[0] & 0xFF;
            }
            @Override public int read(byte[] b, int off, int len) {
                if (len == 0) return 0;
                int written = 0;
                while (written < len && stage != 4) {
                    if (stage == 0) {
                        int n = Math.min(len - written, header.length - index);
                        System.arraycopy(header, index, b, off + written, n);
                        index += n;
                        written += n;
                        if (index == header.length) { stage = 1; index = 0; }
                    } else if (stage == 1) {
                        if (index == 0) {
                            blockRemaining = (int) Math.min(K64, dataRemaining);
                            int field = blockRemaining | 0x80000000;
                            blockSize[0] = (byte) field;
                            blockSize[1] = (byte) (field >>> 8);
                            blockSize[2] = (byte) (field >>> 16);
                            blockSize[3] = (byte) (field >>> 24);
                        }
                        int n = Math.min(len - written, blockSize.length - index);
                        System.arraycopy(blockSize, index, b, off + written, n);
                        index += n;
                        written += n;
                        if (index == blockSize.length) { stage = 2; index = 0; }
                    } else if (stage == 2) {
                        int n = Math.min(len - written, blockRemaining);
                        Arrays.fill(b, off + written, off + written + n, (byte) 0x5A);
                        blockRemaining -= n;
                        dataRemaining -= n;
                        written += n;
                        if (blockRemaining == 0) { stage = dataRemaining == 0 ? 3 : 1; index = 0; }
                    } else {
                        int n = Math.min(len - written, endMark.length - index);
                        System.arraycopy(endMark, index, b, off + written, n);
                        index += n;
                        written += n;
                        if (index == endMark.length) stage = 4;
                    }
                }
                return written == 0 ? -1 : written;
            }
        };
        CountingOutput restoredSink = new CountingOutput();
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(generatedFrame, true)) {
            in.transferTo(restoredSink);
        }
        if (restoredSink.count != amount) {
            throw new AssertionError("restored count=" + restoredSink.count + ", expected=" + amount);
        }
    }

    private static void closeFailureChild() throws Exception {
        class FailingOutput extends OutputStream {
            int closes;
            @Override public void write(int b) throws IOException { throw new IOException("injected write failure"); }
            @Override public void close() { closes++; }
        }
        FailingOutput sink = new FailingOutput();
        LZ4FrameOutputStream out = new LZ4FrameOutputStream(sink, K64, 1);
        try {
            out.close();
            throw new AssertionError("injected write failure was lost");
        } catch (IOException expected) {
            // close must still close the delegate
        }
        try { out.close(); } catch (IOException ignored) { }
        if (sink.closes != 1) throw new AssertionError("underlying close count=" + sink.closes);
    }

    private static ChildResult runChild(String mode, String heap, int timeoutSeconds, String... args) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classPath = System.getProperty("java.class.path");
        String[] command = new String[6 + args.length];
        command[0] = java;
        command[1] = "-Xmx" + heap;
        command[2] = "-cp";
        command[3] = classPath;
        command[4] = StreamAndCliRobustnessTest.class.getName();
        command[5] = mode;
        System.arraycopy(args, 0, command, 6, args.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        byte[] output;
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor();
            return new ChildResult(-1, "timed out");
        }
        try (InputStream childOutput = process.getInputStream()) {
            output = childOutput.readNBytes(2048);
        }
        return new ChildResult(process.exitValue(), new String(output, StandardCharsets.UTF_8));
    }

    private record ChildResult(int exitCode, String output) { }

    private static void assertBlockTerminates(byte[] block, int outputLength) {
        byte[] destination = new byte[outputLength];
        try {
            LZ4.decompress(block, 0, block.length, destination, 0, destination.length);
        } catch (LZ4Exception | IndexOutOfBoundsException expected) {
            // allowed malformed-input result
        }
    }

    private static void assertFrameTerminates(byte[] frame) throws Exception {
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
            in.readAllBytes();
        } catch (LZ4Exception | IndexOutOfBoundsException expected) {
            // allowed malformed-input result
        }
    }

    private static byte[] referenceChecksummedFrame(byte[] input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (net.jpountz.lz4.LZ4FrameOutputStream frame = new net.jpountz.lz4.LZ4FrameOutputStream(
                out, net.jpountz.lz4.LZ4FrameOutputStream.BLOCKSIZE.SIZE_64KB, -1,
                net.jpountz.lz4.LZ4FrameOutputStream.FLG.Bits.BLOCK_INDEPENDENCE,
                net.jpountz.lz4.LZ4FrameOutputStream.FLG.Bits.BLOCK_CHECKSUM,
                net.jpountz.lz4.LZ4FrameOutputStream.FLG.Bits.CONTENT_CHECKSUM)) {
            frame.write(input);
        }
        return out.toByteArray();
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

    /** Avoid direct dependency on package-private one-shot Java compression helpers. */
    private static final class LZ4JavaAccessor {
        static byte[] compress(byte[] input) {
            byte[] output = new byte[LZ4.maxCompressedLength(input.length)];
            int length = LZ4.compressorJava(1).compress(input, 0, input.length, output, 0, output.length);
            return Arrays.copyOf(output, length);
        }
    }
}
