package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4FrameOutputStream;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Deterministic interruption/recovery probes isolated from the random soak. */
class InterruptionRecoveryTest {

    @Test
    void zeroByteHeaderInterruptionCanBeRetriedWithoutLosingFrameMagic() throws Exception {
        InterruptBeforeOneWrite delegate = new InterruptBeforeOneWrite();
        LZ4FrameOutputStream out = new LZ4FrameOutputStream(delegate, 64 * 1024, 1);
        delegate.throwInterruptedBeforeNextWrite();
        Thread.currentThread().interrupt();
        try {
            try {
                out.write('A');
                throw new AssertionError("the synthetic delegate must interrupt the first header write");
            } catch (InterruptedIOException expected) {
                assertEquals(0, expected.bytesTransferred, "no byte was accepted by the delegate");
            }
        } finally {
            assertTrue(Thread.interrupted(), "the interrupted status remains observable until cleared");
        }

        assertEquals(0, delegate.bytes().length,
                "fixture control: the failed header operation emitted no bytes at all");
        // Retry after clearing the interrupt. No bytes belonging to 'A' were accepted.
        out.write('B');
        out.close();
        byte[] frame = delegate.bytes();
        assertArrayEquals(new byte[]{'B'}, referenceDecode(frame),
                "a zero-byte-progress header interruption must be safely retryable");
    }

    @Test
    void zeroByteInterruptionAfterCompleteHeaderCanBeRetried() throws Exception {
        InterruptBeforeOneWrite delegate = new InterruptBeforeOneWrite();
        ByteArrayOutputStream expectedBytes = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(delegate, 64 * 1024, 1)) {
            out.write(new byte[0]); // Materialize the complete header before arming the fault.
            out.write('A');
            expectedBytes.write('A');
            delegate.throwInterruptedBeforeNextWrite();
            Thread.currentThread().interrupt();
            try {
                try {
                    out.flush();
                    throw new AssertionError("the synthetic delegate must interrupt this flush");
                } catch (InterruptedIOException expected) {
                    assertEquals(0, expected.bytesTransferred);
                }
            } finally {
                Thread.interrupted();
            }
            out.write('B');
            expectedBytes.write('B');
        }
        assertArrayEquals(expectedBytes.toByteArray(), referenceDecode(delegate.bytes()));
    }

    private static byte[] referenceDecode(byte[] frame) throws IOException {
        try (var in = new net.jpountz.lz4.LZ4FrameInputStream(new ByteArrayInputStream(frame))) {
            return in.readAllBytes();
        }
    }

    /** Fails once before accepting any bytes, matching bytesTransferred == 0. */
    private static final class InterruptBeforeOneWrite extends OutputStream {
        private final ByteArrayOutputStream delegate = new ByteArrayOutputStream();
        private boolean failNext;

        void throwInterruptedBeforeNextWrite() {
            failNext = true;
        }

        byte[] bytes() {
            return delegate.toByteArray();
        }

        private void check() throws InterruptedIOException {
            if (failNext && Thread.currentThread().isInterrupted()) {
                failNext = false;
                InterruptedIOException failure = new InterruptedIOException("synthetic zero-byte interruption");
                failure.bytesTransferred = 0;
                throw failure;
            }
        }

        @Override public void write(int b) throws IOException {
            check();
            delegate.write(b);
        }

        @Override public void write(byte[] b, int off, int len) throws IOException {
            check();
            delegate.write(b, off, len);
        }

        @Override public void flush() throws IOException {
            check();
            delegate.flush();
        }
    }
}
