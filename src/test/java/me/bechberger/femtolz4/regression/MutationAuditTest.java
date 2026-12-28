package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4Exception;
import me.bechberger.femtolz4.LZ4FrameInputStream;
import me.bechberger.femtolz4.LZ4Java;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4FrameOutputStream.BLOCKSIZE;
import net.jpountz.lz4.LZ4FrameOutputStream.FLG.Bits;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Regression tests for gaps found by auditing the existing suite with small mutants. */
class MutationAuditTest {

    @Test
    void everyCompressorRejectsMatchExactlyOneWindowBehind() {
        byte[] source = new byte[65536 + 24];
        byte[] marker = {9, 17, 31, 47, 59, 61, 73, 89, 97, 101, 113, 127};
        System.arraycopy(marker, 0, source, 0, marker.length);
        for (int i = marker.length; i < 65536; i++) {
            source[i] = (byte) (i * 29 + (i >>> 3) * 7);
        }
        System.arraycopy(marker, 0, source, 65536, marker.length);
        for (int i = 65536 + marker.length; i < source.length; i++) {
            source[i] = (byte) (0xE0 - i);
        }

        for (int chain : new int[]{0, 1, 2, 4, 256}) {
            byte[] compressed = LZ4Java.compressJava(source, chain);
            byte[] restored = new byte[source.length];
            int decoded = LZ4Factory.safeInstance().safeDecompressor().decompress(
                    compressed, 0, compressed.length, restored, 0, restored.length);

            assertEquals(source.length, decoded, "chain=" + chain);
            assertArrayEquals(source, restored,
                    "chain=" + chain + ": distance 65536 cannot be represented by the 16-bit LZ4 "
                            + "match offset; compressed prefix="
                            + Arrays.toString(Arrays.copyOf(compressed, Math.min(24, compressed.length))));
        }
    }

    @Test
    void frameRejectsRawBlockOneByteAboveEveryNegotiatedMaximum() throws Exception {
        for (int blockSize : new int[]{64 * 1024, 256 * 1024, 1024 * 1024, 4 * 1024 * 1024}) {
            byte[] frame = rawFrame(blockSize, blockSize + 1);
            IOException referenceFailure = assertThrows(IOException.class, () -> {
                try (var in = new net.jpountz.lz4.LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
                    in.readAllBytes();
                }
            }, "reference must reject a raw block larger than maximum=" + blockSize);
            assertTrue(referenceFailure.getMessage().contains("exceeded max"), referenceFailure.getMessage());
            assertThrows(LZ4Exception.class, () -> {
                try (var in = new LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
                    in.readAllBytes();
                }
            }, "negotiated maximum=" + blockSize + " must not accept one extra byte");
        }
    }

    @Test
    void factoryLevelsUseDocumentedChainMapping() {
        byte[] source = new byte[96];
        new Random(0x51C0).nextBytes(source);
        byte[] longer = "ABCDEFGHIJKL".getBytes(StandardCharsets.ISO_8859_1);
        byte[] shorter = "ABCDXqrstuvw".getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(longer, 0, source, 8, longer.length);
        System.arraycopy(shorter, 0, source, 24, shorter.length);
        System.arraycopy(longer, 0, source, 40, longer.length);

        byte[] expected = compressWith(new LZ4Java(256), source);
        byte[] level9 = compressWith(LZ4.compressorJava(9), source);
        byte[] fast = compressWith(LZ4.compressorJava(1), source);
        assertFalse(Arrays.equals(fast, expected),
                "fixture precondition: chain depth must change this block");
        int[] expectedChains = {1, 1, 4, 8, 16, 32, 64, 128, 256};
        for (int level = 1; level <= 9; level++) {
            assertArrayEquals(compressWith(new LZ4Java(expectedChains[level - 1]), source),
                    compressWith(LZ4.compressorJava(level), source), "level=" + level);
        }
        assertArrayEquals(level9, compressWith(LZ4.compressorJava(10), source),
                "levels above the maximum clamp to level 9");
        assertArrayEquals(fast, compressWith(LZ4.compressorJava(0), source),
                "levels below the minimum clamp to level 1");
        assertArrayEquals(fast, compressWith(LZ4.compressorJava(-1), source),
                "negative levels clamp to level 1");
        assertArrayEquals(source, referenceDecode(level9, source.length));
    }

    private static byte[] compressWith(LZ4.Compressor compressor, byte[] source) {
        byte[] destination = new byte[compressor.maxCompressedLength(source.length)];
        int length = compressor.compress(source, 0, source.length, destination, 0, destination.length);
        return Arrays.copyOf(destination, length);
    }

    private static byte[] referenceDecode(byte[] block, int originalLength) {
        byte[] output = new byte[originalLength];
        int decoded = LZ4Factory.safeInstance().safeDecompressor().decompress(
                block, 0, block.length, output, 0, originalLength);
        assertEquals(originalLength, decoded);
        return output;
    }

    @Test
    void blockChecksumOnlyCorruptionIsRejected() throws Exception {
        byte[] payload = deterministicBytes(4096);
        byte[] valid = referenceFrame(payload, Bits.BLOCK_INDEPENDENCE, Bits.BLOCK_CHECKSUM);
        assertArrayEquals(payload, readReference(valid));
        assertArrayEquals(payload, readFemto(valid));

        int blockPayloadLength = readLE32(valid, 7) & 0x7FFF_FFFF;
        int checksumOffset = 11 + blockPayloadLength;
        byte[] corrupted = incrementStoredChecksum(valid, checksumOffset);
        assertArrayEquals(valid, referenceFrame(payload, Bits.BLOCK_INDEPENDENCE, Bits.BLOCK_CHECKSUM),
                "fixture must be deterministic so only the checksum field differs");
        assertChecksumRejected(corrupted);
    }

    @Test
    void contentChecksumOnlyCorruptionIsRejected() throws Exception {
        byte[] payload = deterministicBytes(4096);
        byte[] valid = referenceFrame(payload, Bits.BLOCK_INDEPENDENCE, Bits.CONTENT_CHECKSUM);
        assertArrayEquals(payload, readReference(valid));
        assertArrayEquals(payload, readFemto(valid));

        byte[] corrupted = incrementStoredChecksum(valid, valid.length - 4);
        assertChecksumRejected(corrupted);
    }

    private static void assertChecksumRejected(byte[] corrupted) {
        IOException referenceFailure = assertThrows(IOException.class, () -> readReference(corrupted),
                "reference rejection control");
        assertTrue(referenceFailure.getMessage().contains("checksum mismatch"), referenceFailure.getMessage());
        assertThrows(LZ4Exception.class, () -> readFemto(corrupted),
                "a checksum-only mutation leaves the payload valid, so successful decoding is not acceptable");
    }

    private static byte[] incrementStoredChecksum(byte[] frame, int offset) {
        byte[] result = frame.clone();
        int stored = readLE32(frame, offset);
        assertNotEquals(Integer.MAX_VALUE, stored, "choose a fixture with room to increment");
        int corrupted = stored + 1; // signed value is greater: also detects an accidental '<' comparison
        result[offset] = (byte) corrupted;
        result[offset + 1] = (byte) (corrupted >>> 8);
        result[offset + 2] = (byte) (corrupted >>> 16);
        result[offset + 3] = (byte) (corrupted >>> 24);
        return result;
    }

    private static int readLE32(byte[] bytes, int offset) {
        return (bytes[offset] & 0xFF) | ((bytes[offset + 1] & 0xFF) << 8)
                | ((bytes[offset + 2] & 0xFF) << 16) | ((bytes[offset + 3] & 0xFF) << 24);
    }

    private static byte[] referenceFrame(byte[] payload, Bits... bits) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (var out = new net.jpountz.lz4.LZ4FrameOutputStream(
                bytes, BLOCKSIZE.SIZE_64KB, -1, bits)) {
            out.write(payload);
        }
        return bytes.toByteArray();
    }

    private static byte[] readReference(byte[] frame) throws Exception {
        try (var in = new net.jpountz.lz4.LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
            return in.readAllBytes();
        }
    }

    private static byte[] readFemto(byte[] frame) throws Exception {
        try (var in = new LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
            return in.readAllBytes();
        }
    }

    private static byte[] deterministicBytes(int length) {
        byte[] result = new byte[length];
        for (int i = 0; i < length; i++) result[i] = (byte) (i * 37 + i / 11);
        return result;
    }

    private static byte[] rawFrame(int blockSize, int payloadLength) throws Exception {
        int bd = switch (blockSize) {
            case 64 * 1024 -> 0x40;
            case 256 * 1024 -> 0x50;
            case 1024 * 1024 -> 0x60;
            case 4 * 1024 * 1024 -> 0x70;
            default -> throw new IllegalArgumentException("unexpected test block size");
        };
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(new byte[]{4, 0x22, 0x4D, 0x18, 0x60, (byte) bd});
        byte[] descriptor = {0x60, (byte) bd};
        frame.write((net.jpountz.xxhash.XXHashFactory.safeInstance().hash32()
                .hash(descriptor, 0, descriptor.length, 0) >>> 8) & 0xFF);
        int sizeField = payloadLength | 0x80000000;
        frame.write(new byte[]{(byte) sizeField, (byte) (sizeField >>> 8),
                (byte) (sizeField >>> 16), (byte) (sizeField >>> 24)});
        byte[] payload = new byte[payloadLength];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 37 + 11);
        frame.write(payload);
        frame.write(new byte[4]);
        return frame.toByteArray();
    }
}
