package me.bechberger.femtolz4.regression;

import static org.junit.jupiter.api.Assertions.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;
import me.bechberger.femtolz4.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** CLI error handling and data safety. Main#run is package-private: called reflectively. */
class MainRobustnessTest {
    @TempDir Path dir;

    private static int run(String... args) throws Exception {
        var m = Class.forName("me.bechberger.femtolz4.Main").getDeclaredMethod("run", String[].class, PrintStream.class);
        m.setAccessible(true);
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try {
            return (int) m.invoke(null, args, new PrintStream(err));
        } catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof Exception ex) throw ex;
            throw e;
        }
    }

    private static void runIgnoringFailure(Path in, Path out) {
        try { run("decompress", in.toString(), out.toString()); } catch (Exception expectedBeforeFix) { }
    }

    private Path validLz4(String name, int n) throws IOException {
        Path raw = dir.resolve(name + ".raw");
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (i % 11);
        Files.write(raw, b);
        Path out = dir.resolve(name + ".lz4");
        try (OutputStream o = new LZ4FrameOutputStream(Files.newOutputStream(out), 64 * 1024, 1)) { o.write(b); }
        return out;
    }

    @Test
    void ioProblemsAreReportedWithExitCodeOneNotAStackTrace() throws Exception {
        assertEquals(1, run("compress", dir.resolve("missing").toString(), dir.resolve("o.lz4").toString()));
        Path in = dir.resolve("in.bin");
        Files.write(in, new byte[100]);
        Path outDir = Files.createDirectory(dir.resolve("outdir"));
        assertEquals(1, run("compress", in.toString(), outDir.toString()));
        assertEquals(1, run("decompress", validLz4("v", 1000).toString(), outDir.toString()));
        assertEquals(1, run("decompress", in.toString(), dir.resolve("x").toString())); // not an LZ4 file
    }

    @Test
    void failedDecompressionKeepsAnExistingOutputAndLeavesNoPartialFile() throws Exception {
        Path lz4 = validLz4("t", 300_000);
        byte[] all = Files.readAllBytes(lz4);
        Path truncated = dir.resolve("trunc.lz4");
        Files.write(truncated, Arrays.copyOf(all, all.length / 2));
        Path existing = dir.resolve("precious.txt");
        Files.writeString(existing, "precious");
        assertEquals(1, run("decompress", truncated.toString(), existing.toString()));
        assertEquals("precious", Files.readString(existing));
        Path fresh = dir.resolve("fresh.out");
        assertEquals(1, run("decompress", truncated.toString(), fresh.toString()));
        assertFalse(Files.exists(fresh), "partial output left behind");
        try (Stream<Path> s = Files.list(dir)) {
            assertEquals(List.of(), s.map(p -> p.getFileName().toString()).filter(n -> n.contains("tmp")).toList());
        }
    }

    @Test
    void successfulRoundTripStillWorksAndOverwritesAnExistingOutput() throws Exception {
        Path lz4 = validLz4("ok", 200_000);
        Path out = dir.resolve("ok.out");
        Files.writeString(out, "old");
        assertEquals(0, run("decompress", lz4.toString(), out.toString()));
        assertEquals(200_000, Files.size(out));
        Path again = dir.resolve("again.lz4");
        assertEquals(0, run("compress", out.toString(), again.toString(), "3"));
        Path back = dir.resolve("back.out");
        assertEquals(0, run("decompress", again.toString(), back.toString()));
        assertArrayEquals(Files.readAllBytes(out), Files.readAllBytes(back));
    }

    @Test
    void notAnLz4FileDoesNotLeakTheInputDescriptor() throws Exception {
        Path fdDir = Path.of("/dev/fd");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isDirectory(fdDir));
        Path junk = dir.resolve("junk");
        Files.write(junk, new byte[64]);
        Path out = dir.resolve("junk.out");
        runIgnoringFailure(junk, out);
        long before; try (Stream<Path> s = Files.list(fdDir)) { before = s.count(); }
        for (int i = 0; i < 40; i++) runIgnoringFailure(junk, out);
        long after; try (Stream<Path> s = Files.list(fdDir)) { after = s.count(); }
        assertTrue(after - before < 10, "open descriptors grew by " + (after - before));
    }

    @Test
    void anExistingWritableOutputInAReadOnlyDirectoryStillWorks() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                dir.getFileSystem().supportedFileAttributeViews().contains("posix") && !"root".equals(System.getProperty("user.name")));
        Path sub = Files.createDirectory(dir.resolve("ro"));
        Path out = sub.resolve("out.bin");
        Files.writeString(out, "old");
        Path lz4 = validLz4("ro", 5000);
        Files.setPosixFilePermissions(sub, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assertEquals(0, run("decompress", lz4.toString(), out.toString()));
            assertEquals(5000, Files.size(out));
        } finally {
            Files.setPosixFilePermissions(sub, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }
}
