package me.bechberger.femtolz4.regression;

import static org.junit.jupiter.api.Assertions.*;

import java.io.*;
import me.bechberger.femtolz4.*;
import org.junit.jupiter.api.Test;

/** The frame header and each block size field are single writes, not a call per byte. */
class OutputWriteGranularityTest {
    private static final class Counting extends OutputStream {
        int calls;
        final ByteArrayOutputStream sink = new ByteArrayOutputStream();
        @Override public void write(int b) { calls++; sink.write(b); }
        @Override public void write(byte[] b, int off, int len) { calls++; sink.write(b, off, len); }
    }

    @Test
    void flushOfASmallMessageIsAFewWritesNotOnePerHeaderByte() throws IOException {
        Counting c = new Counting();
        LZ4FrameOutputStream out = new LZ4FrameOutputStream(c, 64 * 1024, 1);
        out.write(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10}, 0, 10);
        out.flush();
        // header + block size + payload
        assertTrue(c.calls <= 3, "a flushed 10-byte message took " + c.calls + " write calls");
        int afterFlush = c.calls;
        out.write(new byte[100], 0, 100);
        out.flush();
        assertTrue(c.calls - afterFlush <= 2, "second flush took " + (c.calls - afterFlush) + " write calls");
        out.close();
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(c.sink.toByteArray()))) {
            assertEquals(110, in.readAllBytes().length);
        }
    }
}
