package me.bechberger.femtolz4.regression;

import static org.junit.jupiter.api.Assertions.*;

import java.io.*;
import me.bechberger.femtolz4.*;
import org.junit.jupiter.api.Test;

/** Output stream constructor arguments and input stream use after close. */
class StreamSiblingTest {

    @Test
    void outputStreamRejectsNullDelegateAtConstruction() {
        assertThrows(NullPointerException.class, () -> new LZ4FrameOutputStream(null));
        assertThrows(NullPointerException.class, () -> new LZ4FrameOutputStream(null, 5));
        assertThrows(NullPointerException.class,
                () -> new LZ4FrameOutputStream(null, LZ4FrameOutputStream.DEFAULT_BLOCK_SIZE, 1));
    }

    @Test
    void outputStreamRejectsNullCompressorAtConstruction() {
        assertThrows(NullPointerException.class,
                () -> new LZ4FrameOutputStream(new ByteArrayOutputStream(), (LZ4.Compressor) null));
    }

    private static byte[] frame(int n) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream o = new LZ4FrameOutputStream(bo, 64 * 1024, 1)) {
            for (int i = 0; i < n; i++) o.write(i % 7);
        }
        return bo.toByteArray();
    }

    @Test
    void inputStreamReadAfterCloseFails() throws IOException {
        LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(frame(300_000)));
        assertEquals(0, in.read());
        in.close();
        assertThrows(IOException.class, in::read);
        assertThrows(IOException.class, () -> in.read(new byte[10], 0, 10));
        assertThrows(IOException.class, () -> in.skip(5));
        assertEquals(0, in.available());
        in.close(); // still idempotent
    }
}
