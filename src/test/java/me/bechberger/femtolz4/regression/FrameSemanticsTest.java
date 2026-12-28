package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4Exception;
import me.bechberger.femtolz4.LZ4FrameInputStream;
import me.bechberger.femtolz4.LZ4FrameOutputStream;
import me.bechberger.femtolz4.XXHash32;
import net.jpountz.lz4.LZ4FrameOutputStream.BLOCKSIZE;
import net.jpountz.lz4.LZ4FrameOutputStream.FLG.Bits;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Deterministic frame-format differential and stream-contract probes for round 2. */
class FrameSemanticsTest {
    private static final int K64 = 64 * 1024;
    private static final int[] BLOCK_SIZES = {K64, 256 * 1024, 1024 * 1024, 4 * 1024 * 1024};
    private static final BLOCKSIZE[] REF_BLOCK_SIZES = {
            BLOCKSIZE.SIZE_64KB, BLOCKSIZE.SIZE_256KB, BLOCKSIZE.SIZE_1MB, BLOCKSIZE.SIZE_4MB
    };

    @Test
    void referenceFramesAcrossAllHeaderFeatureCombinationsDecode() throws Exception {
        byte[] data = mixedData(2 * K64 + 123);
        for (int block = 0; block < BLOCK_SIZES.length; block++) {
            for (boolean independent : new boolean[]{false, true}) {
                for (boolean blockChecksum : new boolean[]{false, true}) {
                    for (boolean contentChecksum : new boolean[]{false, true}) {
                        for (boolean contentSize : new boolean[]{false, true}) {
                            List<Bits> bits = new ArrayList<>();
                            bits.add(Bits.BLOCK_INDEPENDENCE);
                            if (blockChecksum) bits.add(Bits.BLOCK_CHECKSUM);
                            if (contentChecksum) bits.add(Bits.CONTENT_CHECKSUM);
                            if (contentSize) bits.add(Bits.CONTENT_SIZE);
                            byte[] frame = referenceFrame(data, REF_BLOCK_SIZES[block],
                                    contentSize ? data.length : -1, bits.toArray(Bits[]::new));
                            if (!independent) {
                                frame[4] &= (byte) ~0x20;
                                int hc = contentSize ? 14 : 6;
                                frame[hc] = (byte) ((XXHash32.hash(frame, 4, hc - 4) >>> 8) & 0xFF);
                            }
                            String label = "block=" + BLOCK_SIZES[block] + ", independent=" + independent
                                    + ", blockChecksum=" + blockChecksum + ", contentChecksum=" + contentChecksum
                                    + ", contentSize=" + contentSize;
                            if (independent) {
                                assertArrayEquals(data, readReference(frame), label + " (reference self-check)");
                            }
                            assertArrayEquals(data, readFemto(frame), label + " (femto)");
                        }
                    }
                }
            }
        }
    }

    @Test
    void femtoFramesAcrossAllBlockSizesDecodeWithReferenceAndFemto() throws Exception {
        for (int blockSize : BLOCK_SIZES) {
            byte[] data = mixedData(2 * blockSize + 123);
            ByteArrayOutputStream encoded = new ByteArrayOutputStream();
            try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(encoded, blockSize, 1)) {
                out.write(data, 0, 17);
                out.write(data, 17, blockSize);
                out.flush();
                out.write(data, 17 + blockSize, data.length - 17 - blockSize);
            }
            byte[] frame = encoded.toByteArray();
            assertArrayEquals(data, readReference(frame), "reference, blockSize=" + blockSize);
            assertArrayEquals(data, readFemto(frame), "femto, blockSize=" + blockSize);
        }
    }

    @Test
    void rawFullBlockFollowedByCompressedBlockDecodesLikeReference() throws Exception {
        byte[] data = new byte[2 * K64];
        new Random(0xFA17).nextBytes(data);
        Arrays.fill(data, K64, data.length, (byte) 0x5A);
        byte[] tail = "TAIL-MUST-SURVIVE!".getBytes(StandardCharsets.UTF_8);
        System.arraycopy(tail, 0, data, data.length - tail.length, tail.length);
        byte[] secondBlock = Arrays.copyOfRange(data, K64, data.length);
        byte[] compressed = net.jpountz.lz4.LZ4Factory.safeInstance().fastCompressor().compress(secondBlock);
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(new byte[]{0x04, 0x22, 0x4D, 0x18, 0x60, 0x40});
        frame.write((XXHash32.hash(new byte[]{0x60, 0x40}, 0, 2) >>> 8) & 0xFF);
        writeLE32(frame, K64 | 0x80000000);
        frame.write(data, 0, K64);
        writeLE32(frame, compressed.length);
        frame.write(compressed);
        writeLE32(frame, 0);
        byte[] bytes = frame.toByteArray();
        assertArrayEquals(data, readReference(bytes), "reference must accept the handcrafted frame");
        assertArrayEquals(data, readFemto(bytes), "raw full block followed by compressed block");
    }

    @Test
    void completeDataBlockWithoutEndMarkIsTruncationNotEof() throws Exception {
        byte[] frame = femtoFrame("segment-content".getBytes(StandardCharsets.UTF_8));
        byte[] truncated = Arrays.copyOf(frame, frame.length - 4);
        assertThrows(Exception.class, () -> readReference(truncated), "reference truncation oracle");
        assertThrows(LZ4Exception.class, () -> readFemto(truncated),
                "EOF where the mandatory end mark belongs must not be a clean EOF");
    }

    @Test
    void partialMagicAfterCompletedFrameIsTruncationNotEof() throws Exception {
        byte[] frame = femtoFrame("first-frame".getBytes(StandardCharsets.UTF_8));
        for (int suffixLength = 1; suffixLength <= 3; suffixLength++) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            bytes.write(frame);
            bytes.write(new byte[]{0x04, 0x22, 0x4D}, 0, suffixLength);
            byte[] truncated = bytes.toByteArray();
            assertThrows(LZ4Exception.class, () -> readFemto(truncated),
                    "truncated following magic of length " + suffixLength);
        }
    }

    @Test
    void declaredContentSizeMustMatchDecodedLength() throws Exception {
        byte[] data = "content-size-payload".getBytes(StandardCharsets.UTF_8);
        byte[] frame = referenceFrame(data, BLOCKSIZE.SIZE_64KB, data.length,
                Bits.BLOCK_INDEPENDENCE, Bits.CONTENT_SIZE);
        frame[6] ^= 1; // Declared size differs by one; preserve the valid frame otherwise.
        byte[] descriptor = Arrays.copyOfRange(frame, 4, 14);
        frame[14] = (byte) ((XXHash32.hash(descriptor, 0, descriptor.length) >>> 8) & 0xFF);
        byte[] invalid = frame;
        assertThrows(Exception.class, () -> readReference(invalid), "reference content-size oracle");
        assertThrows(LZ4Exception.class, () -> readFemto(invalid),
                "a valid header checksum must not make a false content size acceptable");
    }

    @Test
    void readArrayValidatesArgumentsBeforeZeroLengthAndEofShortcuts() throws Exception {
        byte[] frame = femtoFrame(new byte[]{1, 2, 3});
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
            assertAll(
                    () -> assertThrows(NullPointerException.class, () -> in.read(null, 0, 0)),
                    () -> assertThrows(IndexOutOfBoundsException.class, () -> in.read(new byte[2], -1, 0)),
                    () -> assertThrows(IndexOutOfBoundsException.class, () -> in.read(new byte[2], 3, 0)),
                    () -> assertThrows(IndexOutOfBoundsException.class,
                            () -> in.read(new byte[8], Integer.MAX_VALUE, 2)));
        }
    }

    @Test
    void negativeReadLengthIsRejectedEvenAtEof() throws Exception {
        byte[] frame = femtoFrame(new byte[0]);
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
            assertThrows(IndexOutOfBoundsException.class, () -> in.read(new byte[1], 0, -1));
        }
    }

    @Test
    void writeArrayValidatesArgumentsBeforeZeroLengthShortcut() throws Exception {
        assertAll(
                () -> {
                    LZ4FrameOutputStream out = new LZ4FrameOutputStream(OutputStream.nullOutputStream());
                    assertThrows(NullPointerException.class, () -> out.write(null, 0, 0));
                },
                () -> {
                    LZ4FrameOutputStream out = new LZ4FrameOutputStream(OutputStream.nullOutputStream());
                    assertThrows(IndexOutOfBoundsException.class, () -> out.write(new byte[2], -1, 0));
                },
                () -> {
                    LZ4FrameOutputStream out = new LZ4FrameOutputStream(OutputStream.nullOutputStream());
                    assertThrows(IndexOutOfBoundsException.class, () -> out.write(new byte[2], 3, 0));
                },
                () -> {
                    LZ4FrameOutputStream out = new LZ4FrameOutputStream(OutputStream.nullOutputStream());
                    assertThrows(IndexOutOfBoundsException.class, () -> out.write(new byte[2], 0, -1));
                });
    }

    @Test
    void flushedPrefixIsDecodableAfterSyntheticEndMark() throws Exception {
        byte[] first = "flushed JFR segment bytes".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        LZ4FrameOutputStream out = new LZ4FrameOutputStream(encoded, K64, 1);
        out.write(first);
        out.flush();
        ByteArrayOutputStream recoverablePrefix = new ByteArrayOutputStream();
        recoverablePrefix.write(encoded.toByteArray());
        recoverablePrefix.write(new byte[4]); // A recovery tool can terminate this independent-block frame.
        assertArrayEquals(first, readReference(recoverablePrefix.toByteArray()));
        out.write('-');
        out.close();
    }

    @Test
    void oneByteReadsSkipAndZeroLengthReadsRetainContract() throws Exception {
        byte[] data = mixedData(1000);
        byte[] frame = femtoFrame(data);
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
            assertFalse(in.markSupported());
            assertEquals(data[0] & 0xFF, in.read());
            assertEquals(0, in.read(new byte[0], 0, 0));
            assertEquals(99, in.skip(99));
            ByteArrayOutputStream tail = new ByteArrayOutputStream();
            in.transferTo(tail);
            assertArrayEquals(Arrays.copyOfRange(data, 100, data.length), tail.toByteArray());
            assertEquals(0, in.skip(10));
            assertEquals(-1, in.read());
        }
    }

    @Test
    void truncatedContentChecksumIsNotEof() throws Exception {
        byte[] data = mixedData(300);
        byte[] frame = referenceFrame(data, BLOCKSIZE.SIZE_64KB, -1,
                Bits.BLOCK_INDEPENDENCE, Bits.CONTENT_CHECKSUM);
        byte[] truncated = Arrays.copyOf(frame, frame.length - 2);
        assertThrows(LZ4Exception.class, () -> readFemto(truncated));
    }

    @Test
    void trailingGarbageAfterFrameIsRejected() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(femtoFrame(new byte[]{1, 2, 3}));
        bytes.write(new byte[]{9, 8, 7, 6});
        assertThrows(LZ4Exception.class, () -> readFemto(bytes.toByteArray()));
    }

    @Test
    void reservedFlgBitIsRejectedLikeReference() throws Exception {
        byte[] frame = rawFrame(0x62, 0x40, new byte[]{1, 2, 3}, new byte[0]);
        assertThrows(Exception.class, () -> readReference(frame), "reference reserved-bit oracle");
        assertThrows(LZ4Exception.class, () -> readFemto(frame));
    }

    @Test
    void reservedBdBitsAreRejectedLikeReference() throws Exception {
        byte[] frame = rawFrame(0x60, 0x41, new byte[]{1, 2, 3}, new byte[0]);
        assertThrows(Exception.class, () -> readReference(frame), "reference reserved-bit oracle");
        assertThrows(LZ4Exception.class, () -> readFemto(frame));
    }

    @Test
    void closingInputTwiceClosesUnderlyingStreamOnce() throws Exception {
        class CountingInputStream extends ByteArrayInputStream {
            int closeCount;
            CountingInputStream(byte[] bytes) { super(bytes); }
            @Override public void close() { closeCount++; }
        }
        CountingInputStream underlying = new CountingInputStream(femtoFrame(new byte[]{1}));
        LZ4FrameInputStream in = new LZ4FrameInputStream(underlying);
        in.close();
        in.close();
        assertEquals(1, underlying.closeCount, "Closeable.close must be idempotent");
    }

    @Test
    void contentSizeAndDictionaryIdHeaderFieldsAreBothParsed() throws Exception {
        byte[] optionalFields = new byte[12];
        optionalFields[0] = 3; // content size = 3
        optionalFields[8] = 0x11;
        optionalFields[9] = 0x22;
        optionalFields[10] = 0x33;
        optionalFields[11] = 0x44;
        byte[] frame = rawFrame(0x69, 0x40, new byte[]{1, 2, 3}, optionalFields);
        // The reference reader does not implement DictID; femtolz4 must at least parse both fields correctly.
        assertArrayEquals(new byte[]{1, 2, 3}, readFemto(frame));
    }

    @Test
    void legacyFrameIsRejectedRatherThanSilentlyAccepted() throws Exception {
        // lz4 1.11.1 -l encoding of "hello hello hello hello\n". Legacy is a separate format,
        // and neither Java frame API claims to decode it, but rejection must not return fake data.
        byte[] legacy = {2, 33, 76, 24, 15, 0, 0, 0, 105, 104, 101, 108, 108, 111, 32,
                6, 0, 80, 101, 108, 108, 111, 10};
        assertThrows(Exception.class, () -> readReference(legacy));
        assertThrows(LZ4Exception.class, () -> readFemto(legacy));
    }

    @Test
    void emptyAndConcatenatedReferenceFramesResetChecksumState() throws Exception {
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        byte[][] parts = {new byte[0], "one".getBytes(StandardCharsets.UTF_8),
                new byte[0], mixedData(1000)};
        for (byte[] part : parts) {
            encoded.write(referenceFrame(part, BLOCKSIZE.SIZE_64KB, part.length,
                    Bits.BLOCK_INDEPENDENCE, Bits.CONTENT_CHECKSUM, Bits.BLOCK_CHECKSUM));
        }
        assertArrayEquals("one".getBytes(StandardCharsets.UTF_8),
                Arrays.copyOf(readFemto(encoded.toByteArray()), 3));
        assertArrayEquals(concat(parts), readFemto(encoded.toByteArray()));
    }

    private static byte[] referenceFrame(byte[] data, BLOCKSIZE blockSize, long contentSize,
                                         Bits... bits) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (net.jpountz.lz4.LZ4FrameOutputStream out =
                     new net.jpountz.lz4.LZ4FrameOutputStream(bytes, blockSize, contentSize, bits)) {
            out.write(data);
        }
        return bytes.toByteArray();
    }

    private static byte[] femtoFrame(byte[] data) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(bytes, K64, 1)) {
            out.write(data);
        }
        return bytes.toByteArray();
    }

    private static byte[] readReference(byte[] frame) throws IOException {
        try (net.jpountz.lz4.LZ4FrameInputStream in =
                     new net.jpountz.lz4.LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
            return in.readAllBytes();
        }
    }

    private static byte[] readFemto(byte[] frame) throws IOException {
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
            return in.readAllBytes();
        }
    }

    private static byte[] rawFrame(int flg, int bd, byte[] payload, byte[] optionalFields) {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(new byte[]{0x04, 0x22, 0x4D, 0x18}, 0, 4);
        frame.write(flg);
        frame.write(bd);
        frame.write(optionalFields, 0, optionalFields.length);
        ByteArrayOutputStream descriptor = new ByteArrayOutputStream();
        descriptor.write(flg);
        descriptor.write(bd);
        descriptor.write(optionalFields, 0, optionalFields.length);
        byte[] descriptorBytes = descriptor.toByteArray();
        frame.write((XXHash32.hash(descriptorBytes, 0, descriptorBytes.length) >>> 8) & 0xFF);
        writeLE32(frame, payload.length | 0x80000000);
        frame.write(payload, 0, payload.length);
        writeLE32(frame, 0);
        return frame.toByteArray();
    }

    private static void writeLE32(ByteArrayOutputStream out, int value) {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 24) & 0xFF);
    }

    private static byte[] mixedData(int length) {
        byte[] data = new byte[length];
        for (int i = 0; i < length; i++) {
            data[i] = (i / 997) % 3 == 0 ? (byte) (i * 31 + i / 7)
                    : (byte) "FLJ JFR segment event thread=".charAt(i % 29);
        }
        return data;
    }

    private static byte[] concat(byte[][] arrays) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] array : arrays) out.write(array, 0, array.length);
        return out.toByteArray();
    }
}
