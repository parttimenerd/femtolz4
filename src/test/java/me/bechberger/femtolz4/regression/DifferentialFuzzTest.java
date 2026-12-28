package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4FrameInputStream;
import me.bechberger.femtolz4.LZ4FrameOutputStream;
import me.bechberger.femtolz4.LZ4Java;
import me.bechberger.femtolz4.XXHash32;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4FrameOutputStream.BLOCKSIZE;
import net.jpountz.lz4.LZ4FrameOutputStream.FLG.Bits;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Tag;
import net.jqwik.api.constraints.LongRange;
import net.jpountz.xxhash.XXHashFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * long-running differential fuzzing. Run with
 * {@code -Dtest.full=true -Dfuzz.tries.default=200000}.
 *
 * <p>All ranges and content sizes are valid, blocks have no trailing source bytes
 * and empty inputs are included; fast-decompressor return values are checked
 * for the compressed length.</p>
 */
@Tag("deep-fuzz")
class DifferentialFuzzTest {
    private static final LZ4Factory REFERENCE = LZ4Factory.safeInstance();
    private static final net.jpountz.xxhash.XXHash32 REFERENCE_HASH =
            XXHashFactory.safeInstance().hash32();
    private static final int[] CHAINS = {0, 1, 2, 3, 4, 8, 16, 32, 64, 128, 256};
    private static final int[] BLOCK_SIZES = {64 * 1024, 256 * 1024, 1024 * 1024, 4 * 1024 * 1024};
    private static final BLOCKSIZE[] REFERENCE_BLOCK_SIZES = {
            BLOCKSIZE.SIZE_64KB, BLOCKSIZE.SIZE_256KB, BLOCKSIZE.SIZE_1MB, BLOCKSIZE.SIZE_4MB
    };
    private static final LZ4.Compressor[] REUSED = {
            LZ4.compressorJava(1), LZ4.compressorJava(2), LZ4.compressorJava(3),
            LZ4.compressorJava(4), LZ4.compressorJava(5), LZ4.compressorJava(6),
            LZ4.compressorJava(7), LZ4.compressorJava(8), LZ4.compressorJava(9)
    };

    @Property(seed = "900901")
    void everyNormalBlockEntryPointCrossDecodesAndHashesLikeReference(
            @ForAll @LongRange(min = 0, max = Long.MAX_VALUE) long seed) {
        Random random = new Random(seed);
        int length = dataLength(random, 70_000);
        byte[] data = data(length, random);
        int srcOff = random.nextInt(9);
        int dstOff = random.nextInt(9);
        byte[] paddedSource = new byte[srcOff + length + random.nextInt(5)];
        Arrays.fill(paddedSource, (byte) 0x69);
        System.arraycopy(data, 0, paddedSource, srcOff, length);

        assertEquals(REFERENCE_HASH.hash(paddedSource, srcOff, length, 0),
                XXHash32.hash(paddedSource, srcOff, length), () -> "xxhash seed=" + seed);

        byte[] compressed = compressUsingSelectedApi(data, paddedSource, srcOff, dstOff,
                random.nextInt(24), random);
        assertTrue(compressed.length <= LZ4.maxCompressedLength(length),
                () -> "compressed bound seed=" + seed);
        assertReferenceDecode(data, compressed, "femto compression seed=" + seed);
        assertSelectedFemtoDecoders(data, compressed, srcOff, dstOff, random.nextInt(9), seed);

        LZ4Compressor referenceCompressor = random.nextBoolean()
                ? REFERENCE.fastCompressor() : REFERENCE.highCompressor(1 + random.nextInt(17));
        byte[] referenceBuffer = new byte[referenceCompressor.maxCompressedLength(length) + dstOff];
        int referenceLength = referenceCompressor.compress(paddedSource, srcOff, length,
                referenceBuffer, dstOff, referenceBuffer.length - dstOff);
        byte[] referenceCompressed = Arrays.copyOfRange(referenceBuffer, dstOff, dstOff + referenceLength);
        assertSelectedFemtoDecoders(data, referenceCompressed, srcOff, dstOff, random.nextInt(9), seed);
    }

    @Property(seed = "900902")
    void frameOptionAndChunkOperationSequencesPreserveExactlyTheSameBytes(
            @ForAll @LongRange(min = 0, max = Long.MAX_VALUE) long seed) throws IOException {
        Random random = new Random(seed);
        boolean femtoWriter = random.nextBoolean();
        int blockIndex = random.nextInt(4);
        // Keep executions small most of the time, but regularly cross a full block.
        int maximum = random.nextInt(10) == 0 ? BLOCK_SIZES[blockIndex] + 4097 : 8192;
        int frameCount = 1 + random.nextInt(3);
        byte[][] parts = new byte[frameCount][];
        ByteArrayOutputStream expectedBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        for (int frame = 0; frame < frameCount; frame++) {
            byte[] part = frameData(dataLength(random, maximum), random);
            parts[frame] = part;
            expectedBytes.writeBytes(part);
            long operationSeed = random.nextLong();
            encoded.writeBytes(femtoWriter
                    ? femtoFrame(part, blockIndex, random.nextInt(1, 10),
                            random.nextInt(6), operationSeed)
                    : referenceFrame(part, blockIndex, random.nextInt(16), operationSeed));
        }
        byte[] frameBytes = encoded.toByteArray();
        byte[] allExpected = expectedBytes.toByteArray();
        boolean single = random.nextBoolean();
        int expectedLength = single ? parts[0].length : allExpected.length;
        byte[] expected = Arrays.copyOf(allExpected, expectedLength);
        long readSeed = random.nextLong();
        ReadResult reference = readInRandomOperations(frameBytes, expected, single, false, readSeed);
        ReadResult femto;
        try {
            femto = readInRandomOperations(frameBytes, expected, single, true, readSeed);
        } catch (IOException | RuntimeException e) {
            throw new AssertionError("femto writer=" + femtoWriter + ", blockIndex=" + blockIndex
                    + ", single=" + single + ", partLengths=" + partLengths(parts)
                    + ", layout=" + frameLayout(frameBytes), e);
        }
        assertArrayEquals(expected, femto.output(), () -> "femto expected output seed=" + seed);
        assertArrayEquals(expected, reference.output(), () -> "reference expected output seed=" + seed);
        assertEquals(expectedLength, femto.output().length, () -> "femto output length seed=" + seed);
        assertEquals(expectedLength, reference.output().length, () -> "reference output length seed=" + seed);
        assertArrayEquals(reference.output(), femto.output(), () -> "frame output seed=" + seed);
        assertArrayEquals(reference.trailing(), femto.trailing(), () -> "single-frame trailing seed=" + seed);
        if (single) {
            int firstFrameLength = frameBytes.length - femto.trailing().length;
            assertTrue(firstFrameLength > 0 && firstFrameLength <= frameBytes.length);
        }
    }

    @Property(seed = "900903")
    void syntacticallyValidSingleMatchLengthMutationsHaveDecoderAgreement(
            @ForAll @LongRange(min = 0, max = Long.MAX_VALUE) long seed) {
        Random random = new Random(seed);
        int length = 17 + random.nextInt(4096);
        byte[] original = mutationCorpus(length, random);
        byte[] compressed = REFERENCE.fastCompressor().compress(original);
        List<Field> fields = mutableMatchLengthFields(compressed);
        if (fields.isEmpty()) {
            original = new byte[64];
            compressed = REFERENCE.fastCompressor().compress(original);
            fields = mutableMatchLengthFields(compressed);
        }
        assertFalse(fields.isEmpty(), "compressible control must have a mutable match field");
        Field field = fields.get(random.nextInt(fields.size()));
        byte[] mutated = compressed.clone();
        if (field.token()) {
            int oldNibble = mutated[field.position()] & 15;
            int newNibble = random.nextInt(15);
            if (newNibble == oldNibble) newNibble = (newNibble + 1) % 15;
            mutated[field.position()] = (byte) ((mutated[field.position()] & 0xF0) | newNibble);
        } else {
            int old = mutated[field.position()] & 255;
            int replacement = random.nextInt(255);
            if (replacement == old) replacement = (replacement + 1) % 255;
            mutated[field.position()] = (byte) replacement;
        }

        Outcome referenceBlock = decodeReferenceBlock(mutated, 70_000);
        Outcome femtoBlock = decodeFemtoBlock(mutated, 70_000);
        assertOutcomesAgree(referenceBlock, femtoBlock,
                "block seed=" + seed + ", field=" + field + ", compressedLength=" + compressed.length);
        if (referenceBlock.accepted() && femtoBlock.accepted()) {
            assertArrayEquals(referenceBlock.bytes(), femtoBlock.bytes(),
                    () -> "mutated block bytes seed=" + seed + ", field=" + field);
        }

        byte[] frame = singleCompressedBlockFrame(mutated);
        Outcome referenceFrame = decodeFrame(frame, false);
        Outcome femtoFrame = decodeFrame(frame, true);
        assertOutcomesAgree(referenceFrame, femtoFrame,
                "frame seed=" + seed + ", field=" + field + ", compressedLength=" + compressed.length);
        if (referenceFrame.accepted() && femtoFrame.accepted()) {
            assertArrayEquals(referenceFrame.bytes(), femtoFrame.bytes(),
                    () -> "mutated frame bytes seed=" + seed + ", field=" + field);
        }
    }

    private static byte[] compressUsingSelectedApi(byte[] data, byte[] padded, int srcOff, int dstOff,
                                                    int api, Random random) {
        int length = data.length;
        int chain = CHAINS[random.nextInt(CHAINS.length)];
        int level = 1 + random.nextInt(9);
        if (api == 0) return LZ4.compress(data);
        if (api == 1) return LZ4.compressHigh(data);
        if (api == 2) return LZ4.compress(data, chain);
        if (api == 3) return LZ4Java.compressJava(data);
        if (api == 4) return LZ4Java.compressJava(data, chain);
        if (api == 5) return lowLevelCompress(padded, srcOff, length, dstOff, chain, 0);
        if (api == 6) return lowLevelCompress(padded, srcOff, length, dstOff, chain, 1);
        LZ4.Compressor compressor = switch (api) {
            case 7 -> LZ4.compress();
            case 8 -> LZ4.compressHigh();
            case 9 -> LZ4.compressor(level);
            case 10 -> LZ4.compressorJava(level);
            case 11 -> LZ4.compressJava();
            case 12 -> LZ4.compressHighJava();
            case 13 -> LZ4.compressHigh(chain);
            case 14 -> LZ4.compressHighJava(chain);
            case 15 -> LZ4Java.fastCompressor();
            case 16 -> LZ4Java.highCompressor();
            case 17 -> LZ4Java.highCompressor(chain);
            case 18 -> new LZ4Java(chain);
            default -> REUSED[(api - 19 + random.nextInt(REUSED.length)) % REUSED.length];
        };
        byte[] destination = new byte[dstOff + compressor.maxCompressedLength(length) + random.nextInt(5)];
        Arrays.fill(destination, (byte) 0x73);
        int n = compressor.compress(padded, srcOff, length, destination, dstOff,
                destination.length - dstOff);
        return Arrays.copyOfRange(destination, dstOff, dstOff + n);
    }

    private static byte[] lowLevelCompress(byte[] source, int srcOff, int length, int dstOff,
                                           int chain, int api) {
        byte[] destination = new byte[dstOff + LZ4.maxCompressedLength(length) + 3];
        Arrays.fill(destination, (byte) 0x35);
        int n = switch (api) {
            case 0 -> LZ4.compress(source, srcOff, length, destination, dstOff, chain);
            case 1 -> LZ4Java.compressJava(source, srcOff, length, destination, dstOff, chain);
            default -> throw new AssertionError(api);
        };
        return Arrays.copyOfRange(destination, dstOff, dstOff + n);
    }

    private static void assertSelectedFemtoDecoders(byte[] expected, byte[] compressed,
                                                    int srcOff, int dstOff, int api, long seed) {
        byte[] padded = new byte[srcOff + compressed.length];
        System.arraycopy(compressed, 0, padded, srcOff, compressed.length);
        byte[] output = new byte[dstOff + expected.length + 3];
        Arrays.fill(output, (byte) 0x5C);
        switch (api) {
            case 0 -> assertArrayEquals(expected, LZ4.decompress(compressed, expected.length),
                    () -> "decompress(byte[],int) seed=" + seed);
            case 1 -> assertArrayEquals(expected, LZ4Java.decompressJava(compressed, expected.length),
                    () -> "decompressJava seed=" + seed);
            case 2 -> {
                int n = LZ4.decompress(padded, srcOff, compressed.length, output, dstOff, expected.length);
                assertDecodeResult(expected, output, dstOff, n, seed, "LZ4.decompress range");
            }
            case 3 -> {
                int n = LZ4Java.decompressJavaWithMatchLowerBound(padded, srcOff, compressed.length,
                        output, dstOff, expected.length, dstOff);
                assertDecodeResult(expected, output, dstOff, n, seed, "lower-bound decoder");
            }
            default -> {
                LZ4.Decompressor decompressor = switch (api) {
                    case 4 -> LZ4.decompress();
                    case 5 -> LZ4.decompressor();
                    case 6 -> LZ4.decompressJava();
                    case 7 -> LZ4Java.fastDecompressor();
                    default -> new LZ4Java(CHAINS[(int) (seed % CHAINS.length)]);
                };
                int consumed = decompressor.decompress(padded, srcOff, output, dstOff, expected.length);
                assertEquals(compressed.length, consumed, () -> "consumed bytes seed=" + seed);
                assertDecodeResult(expected, output, dstOff, expected.length, seed, "decompressor handle");
            }
        }
    }

    private static void assertDecodeResult(byte[] expected, byte[] output, int dstOff, int n,
                                           long seed, String api) {
        assertEquals(expected.length, n, () -> api + " length seed=" + seed);
        assertArrayEquals(expected, Arrays.copyOfRange(output, dstOff, dstOff + n),
                () -> api + " bytes seed=" + seed);
        for (int i = 0; i < dstOff; i++) assertEquals((byte) 0x5C, output[i], "destination prefix canary");
        for (int i = dstOff + expected.length; i < output.length; i++) {
            assertEquals((byte) 0x5C, output[i], "destination suffix canary");
        }
    }

    private static void assertReferenceDecode(byte[] expected, byte[] compressed, String label) {
        byte[] output = new byte[expected.length];
        int n = REFERENCE.safeDecompressor().decompress(compressed, 0, compressed.length,
                output, 0, expected.length);
        assertEquals(expected.length, n, label);
        assertArrayEquals(expected, output, label);
    }

    private static byte[] femtoFrame(byte[] data, int blockIndex, int level, int constructor,
                                     long operationSeed) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Random constructorRandom = new Random(operationSeed ^ 0x734E19);
        LZ4.Compressor compressor = constructorRandom.nextBoolean()
                ? LZ4.compressorJava(level) : LZ4.compressor(level);
        LZ4FrameOutputStream out = switch (constructor) {
            case 0 -> new LZ4FrameOutputStream(bytes);
            case 1 -> new LZ4FrameOutputStream(bytes, level);
            case 2 -> new LZ4FrameOutputStream(bytes, compressor);
            case 3 -> new LZ4FrameOutputStream(bytes, BLOCK_SIZES[blockIndex], level);
            default -> new LZ4FrameOutputStream(bytes, BLOCK_SIZES[blockIndex], compressor);
        };
        try (out) {
            writeInRandomOperations(out, data, operationSeed);
        }
        return bytes.toByteArray();
    }

    private static byte[] referenceFrame(byte[] data, int blockIndex, int optionBits,
                                         long operationSeed) throws IOException {
        List<Bits> bits = new ArrayList<>();
        bits.add(Bits.BLOCK_INDEPENDENCE);
        if ((optionBits & 1) != 0) bits.add(Bits.BLOCK_CHECKSUM);
        if ((optionBits & 2) != 0) bits.add(Bits.CONTENT_CHECKSUM);
        if ((optionBits & 4) != 0) bits.add(Bits.CONTENT_SIZE);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        LZ4Compressor compressor = (optionBits & 8) == 0
                ? REFERENCE.fastCompressor() : REFERENCE.highCompressor(1 + (optionBits & 7));
        try (net.jpountz.lz4.LZ4FrameOutputStream out = new net.jpountz.lz4.LZ4FrameOutputStream(
                bytes, REFERENCE_BLOCK_SIZES[blockIndex], data.length, compressor,
                REFERENCE_HASH, bits.toArray(Bits[]::new))) {
            writeInRandomOperations(out, data, operationSeed);
        }
        return bytes.toByteArray();
    }

    private static void writeInRandomOperations(OutputStream out, byte[] data, long seed) throws IOException {
        Random random = new Random(seed);
        int position = 0;
        while (position < data.length) {
            if (random.nextInt(7) == 0) {
                out.write(data, position, 0);
                if (random.nextBoolean()) out.flush();
                continue;
            }
            if (random.nextInt(8) == 0) {
                out.write(data[position++] & 255);
            } else {
                int requested = switch (random.nextInt(8)) {
                    case 0, 1 -> 1;
                    case 2 -> Math.min(2 + random.nextInt(17), data.length - position);
                    case 3 -> data.length - position;
                    default -> Math.min(1 + random.nextInt(2048), data.length - position);
                };
                out.write(data, position, requested);
                position += requested;
            }
            if (random.nextInt(5) == 0) out.flush();
        }
        if (random.nextBoolean()) out.flush();
    }

    private record ReadResult(byte[] output, byte[] trailing) {}

    private static ReadResult readInRandomOperations(byte[] frame, byte[] expected, boolean single,
                                                     boolean femto, long seed) throws IOException {
        Random random = new Random(seed);
        class ChunkedInput extends ByteArrayInputStream {
            final int chunk = switch (random.nextInt(6)) {
                case 0, 1 -> 1;
                case 2 -> 2 + random.nextInt(7);
                default -> 1024 + random.nextInt(8192);
            };
            final boolean noSkip = random.nextInt(5) == 0;
            ChunkedInput(byte[] bytes) { super(bytes); }
            @Override public synchronized int read(byte[] b, int off, int len) {
                return super.read(b, off, Math.min(len, chunk));
            }
            @Override public synchronized long skip(long n) {
                return noSkip ? 0 : super.skip(Math.min(n, chunk));
            }
        }
        ChunkedInput underlying = new ChunkedInput(frame);
        InputStream raw = femto ? new LZ4FrameInputStream(underlying, single)
                : new net.jpountz.lz4.LZ4FrameInputStream(underlying, single);
        ByteArrayOutputStream decoded = new ByteArrayOutputStream();
        int expectedPosition = 0;
        try (raw) {
            assertFalse(raw.markSupported());
            // mark()/reset() themselves differ in which unsupported-operation exception
            // they throw; neither implementation advertises support, so only the flag is contractual.
            while (true) {
                int available = raw.available();
                assertTrue(available >= 0, "available must not be negative");
                int operation = random.nextInt(10);
                if (operation == 0) {
                    byte[] none = new byte[random.nextInt(8)];
                    int zeroLengthResult = raw.read(none, 0, 0);
                    // The oracle itself returns -1 for a zero-length read at EOF.
                    if (femto) assertEquals(0, zeroLengthResult);
                    else assertTrue(zeroLengthResult == 0 || zeroLengthResult == -1);
                    continue;
                }
                if (operation <= 2) {
                    int b = raw.read();
                    if (b < 0) break;
                    assertTrue(expectedPosition < expected.length, "unexpected decompressed byte");
                    assertEquals(expected[expectedPosition++] & 255, b, "one-byte read");
                    decoded.write(b);
                } else if (operation == 3) {
                    long wanted = random.nextInt(40);
                    long skipped = raw.skip(wanted);
                    assertTrue(skipped >= 0 && skipped <= wanted, "skip return bounds");
                    assertTrue(expectedPosition + skipped <= expected.length, "skip beyond expected output");
                    // Include deliberately skipped source positions in the logical result too;
                    // reads above are checked against these exact expected positions.
                    decoded.write(expected, expectedPosition, (int) skipped);
                    expectedPosition += (int) skipped;
                } else {
                    int requested = switch (operation) {
                        case 4, 5 -> 1;
                        case 6 -> Math.max(1, expected.length + 19);
                        default -> 1 + random.nextInt(1024);
                    };
                    byte[] buffer = new byte[requested + random.nextInt(4)];
                    int offset = buffer.length - requested;
                    int n = raw.read(buffer, offset, requested);
                    if (n < 0) break;
                    assertTrue(n > 0 && n <= requested, "bulk read bounds");
                    assertTrue(expectedPosition + n <= expected.length, "bulk read beyond expected output");
                    for (int i = 0; i < n; i++) {
                        assertEquals(expected[expectedPosition + i], buffer[offset + i], "bulk-read byte");
                    }
                    decoded.write(buffer, offset, n);
                    expectedPosition += n;
                }
            }
            assertEquals(expected.length, expectedPosition, "random operations must reach the selected frame end");
        }
        return new ReadResult(decoded.toByteArray(), underlying.readAllBytes());
    }

    private record Field(int position, boolean token) {}

    private static List<Field> mutableMatchLengthFields(byte[] block) {
        List<Field> fields = new ArrayList<>();
        int ip = 0;
        while (ip < block.length) {
            int tokenPosition = ip;
            int token = block[ip++] & 255;
            int literals = token >>> 4;
            if (literals == 15) {
                int b;
                do {
                    if (ip >= block.length) return fields;
                    b = block[ip++] & 255;
                    literals += b;
                } while (b == 255);
            }
            ip += literals;
            if (ip >= block.length || ip + 2 > block.length) return fields;
            ip += 2; // The unchanged match offset.
            int matchExtra = token & 15;
            if (matchExtra < 15) {
                fields.add(new Field(tokenPosition, true));
            } else {
                int b;
                do {
                    if (ip >= block.length) return fields;
                    int position = ip;
                    b = block[ip++] & 255;
                    if (b < 255) fields.add(new Field(position, false));
                } while (b == 255);
            }
        }
        return fields;
    }

    private static byte[] singleCompressedBlockFrame(byte[] compressed) {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.writeBytes(new byte[]{4, 0x22, 0x4D, 0x18, 0x60, 0x40});
        byte[] descriptor = {0x60, 0x40};
        frame.write((XXHash32.hash(descriptor, 0, 2) >>> 8) & 255);
        writeLE32(frame, compressed.length);
        frame.writeBytes(compressed);
        writeLE32(frame, 0);
        return frame.toByteArray();
    }

    private record Outcome(boolean accepted, byte[] bytes, String error) {}

    private static Outcome decodeReferenceBlock(byte[] block, int maximum) {
        try {
            byte[] destination = new byte[maximum];
            int n = REFERENCE.safeDecompressor().decompress(block, 0, block.length, destination, 0, maximum);
            return new Outcome(true, Arrays.copyOf(destination, n), null);
        } catch (RuntimeException e) {
            return new Outcome(false, null, e.getClass().getName());
        }
    }

    private static Outcome decodeFemtoBlock(byte[] block, int maximum) {
        try {
            byte[] destination = new byte[maximum];
            int n = LZ4.decompress(block, 0, block.length, destination, 0, maximum);
            return new Outcome(true, Arrays.copyOf(destination, n), null);
        } catch (RuntimeException e) {
            return new Outcome(false, null, e.getClass().getName());
        }
    }

    private static Outcome decodeFrame(byte[] frame, boolean femto) {
        try (InputStream in = femto ? new LZ4FrameInputStream(new ByteArrayInputStream(frame))
                : new net.jpountz.lz4.LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
            return new Outcome(true, in.readAllBytes(), null);
        } catch (IOException | RuntimeException e) {
            return new Outcome(false, null, e.getClass().getName());
        }
    }

    private static void assertOutcomesAgree(Outcome reference, Outcome femto, String label) {
        if (reference.accepted() != femto.accepted()) {
            fail(label + ": reference=" + reference.accepted() + " (" + reference.error()
                    + "), femto=" + femto.accepted() + " (" + femto.error() + ")");
        }
    }

    private static int dataLength(Random random, int maximum) {
        int bucket = random.nextInt(100);
        int length;
        if (bucket < 35) length = random.nextInt(33);
        else if (bucket < 65) length = 1 + random.nextInt(Math.min(maximum, 1500));
        else if (bucket < 85) length = random.nextInt(70_000);
        else length = Math.max(0, maximum - random.nextInt(Math.min(maximum + 1, 13_000)));
        return Math.min(length, maximum);
    }

    private static byte[] data(int length, Random random) {
        byte[] result = new byte[length];
        switch (random.nextInt(10)) {
            case 0 -> random.nextBytes(result);
            case 1 -> Arrays.fill(result, (byte) random.nextInt());
            case 2 -> {
                byte[] pattern = new byte[1 + random.nextInt(32)];
                random.nextBytes(pattern);
                for (int i = 0; i < length; i++) result[i] = pattern[i % pattern.length];
            }
            case 3 -> {
                byte[] phrase = "FLJ\0jdk.ExecutionSample\0thread=jfr-worker\0value=731\n"
                        .getBytes(StandardCharsets.ISO_8859_1);
                for (int i = 0; i < length; i++) result[i] = phrase[i % phrase.length];
            }
            case 4 -> {
                for (int i = 0; i < length; ) {
                    int run = Math.min(1 + random.nextInt(80), length - i);
                    Arrays.fill(result, i, i + run, (byte) random.nextInt());
                    i += run;
                    int noise = Math.min(random.nextInt(100), length - i);
                    for (int j = 0; j < noise; j++) result[i + j] = (byte) random.nextInt();
                    i += noise;
                }
            }
            case 5 -> {
                random.nextBytes(result);
                for (int i = 64; i + 32 < length; i += 97) System.arraycopy(result, 0, result, i, 32);
            }
            case 6 -> {
                for (int i = 0; i < length; i++) result[i] = (byte) (i % (1 + random.nextInt(255)));
            }
            case 7 -> {
                random.nextBytes(result);
                if (length > 65_600) {
                    System.arraycopy(result, 0, result, 65_535, 32);
                    if (65_536 + 32 < length) System.arraycopy(result, 1, result, 65_536, 32);
                }
            }
            case 8 -> {
                for (int i = 0; i < length; i++) result[i] = (byte) (random.nextInt(8) == 0 ? random.nextInt() : 0);
            }
            default -> {
                for (int i = 0; i < length; i++) result[i] = (byte) (i & 255);
                if (length > 32) Arrays.fill(result, length / 2, length - 5, (byte) 0x44);
            }
        }
        return result;
    }

    private static byte[] frameData(int length, Random random) {
        byte[] result = data(length, random);
        return result;
    }

    private static byte[] mutationCorpus(int length, Random random) {
        byte[] result = new byte[length];
        byte[] pattern = new byte[1 + random.nextInt(64)];
        random.nextBytes(pattern);
        for (int i = 0; i < length; i++) {
            result[i] = random.nextInt(11) == 0 ? (byte) random.nextInt() : pattern[i % pattern.length];
        }
        return result;
    }

    private static String partLengths(byte[][] parts) {
        StringBuilder result = new StringBuilder("[");
        for (byte[] part : parts) {
            if (result.length() > 1) result.append(',');
            result.append(part.length);
        }
        return result.append(']').toString();
    }

    /** Compact frame-block layout for failure triage; never dumps the payload. */
    private static String frameLayout(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        int p = 0;
        int frame = 0;
        while (p + 7 <= bytes.length && frame++ < 4) {
            int flg = bytes[p + 4] & 255;
            p += 7 + ((flg & 8) != 0 ? 8 : 0) + ((flg & 1) != 0 ? 4 : 0);
            result.append(frame > 1 ? "|" : "").append("F").append(frame).append(':');
            int blocks = 0;
            while (p + 4 <= bytes.length) {
                int size = readLE32(bytes, p);
                p += 4;
                if (size == 0) {
                    if ((flg & 4) != 0) p += 4;
                    break;
                }
                int length = size & 0x7FFFFFFF;
                if (blocks++ < 12) result.append((size < 0 ? "R" : "C")).append(length).append(',');
                p += length + ((flg & 16) != 0 ? 4 : 0);
                if (p > bytes.length) return result.append("TRUNCATED").toString();
            }
            if (blocks >= 12) result.append("...,");
        }
        return result.toString();
    }

    private static int readLE32(byte[] bytes, int offset) {
        return (bytes[offset] & 255) | ((bytes[offset + 1] & 255) << 8)
                | ((bytes[offset + 2] & 255) << 16) | ((bytes[offset + 3] & 255) << 24);
    }

    private static void writeLE32(ByteArrayOutputStream out, int value) {
        out.write(value);
        out.write(value >>> 8);
        out.write(value >>> 16);
        out.write(value >>> 24);
    }
}
