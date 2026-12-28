package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4Exception;
import me.bechberger.femtolz4.LZ4FrameInputStream;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Differential reproducer for the initial skippable-frame EOF boundary. */
class SkippableOnlyStreamTest {

    @Test
    void completeSkippableOnlyStreamDecodesAsEmptyLikeReference() throws IOException {
        byte[] input = {
                0x50, 0x2A, 0x4D, 0x18, // complete skippable-frame magic
                0x03, 0x00, 0x00, 0x00, // metadata payload length
                0x01, 0x02, 0x03
        };
        for (boolean single : new boolean[]{false, true}) {
            assertArrayEquals(new byte[0], readReference(input, single),
                    "reference control, readSingleFrame=" + single);
            LZ4FrameInputStream in = assertDoesNotThrow(
                    () -> new LZ4FrameInputStream(new ByteArrayInputStream(input), single),
                    "a complete metadata-only frame sequence is not an empty/truncated byte stream");
            assertArrayEquals(new byte[0], in.readAllBytes(), "readSingleFrame=" + single);
            in.close();
        }
    }

    @Test
    void emptyAndTruncatedSkippableInputsRemainRejected() {
        assertThrows(LZ4Exception.class,
                () -> new LZ4FrameInputStream(new ByteArrayInputStream(new byte[0])));
        byte[] complete = {
                0x50, 0x2A, 0x4D, 0x18,
                0x03, 0x00, 0x00, 0x00,
                0x01, 0x02, 0x03
        };
        for (int length = 1; length < complete.length; length++) {
            byte[] truncated = Arrays.copyOf(complete, length);
            assertThrows(LZ4Exception.class,
                    () -> new LZ4FrameInputStream(new ByteArrayInputStream(truncated)),
                    "truncated length=" + length);
        }
    }

    private static byte[] readReference(byte[] input, boolean single) throws IOException {
        try (net.jpountz.lz4.LZ4FrameInputStream in = new net.jpountz.lz4.LZ4FrameInputStream(
                new ByteArrayInputStream(input), single)) {
            return in.readAllBytes();
        }
    }
}
