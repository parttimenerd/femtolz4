package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4Exception;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** native-boundary and native-loading probes. */
class NativeBoundaryTest {
    @Test
    void nativeCompressRejectsNegativeSourceLength() throws Exception {
        assumeTrue(LZ4.isNativeAvailable());
        assertGracefulRangeFailure("compress-negative-length");
    }

    @Test
    void nativeCompressRejectsSourceLengthBeyondArray() throws Exception {
        assumeTrue(LZ4.isNativeAvailable());
        assertGracefulRangeFailure("compress-source-length");
    }

    @Test
    void nativeCompressRejectsNegativeDestinationOffset() throws Exception {
        assumeTrue(LZ4.isNativeAvailable());
        assertGracefulRangeFailure("compress-negative-dst-offset");
    }

    @Test
    void nativeDecompressRejectsDestinationExtentBeyondArray() throws Exception {
        assumeTrue(LZ4.isNativeAvailable());
        assertGracefulRangeFailure("decompress-dst-length");
    }

    @Test
    void nativeDecompressRejectsNegativeDestinationOffset() throws Exception {
        assumeTrue(LZ4.isNativeAvailable());
        assertGracefulRangeFailure("decompress-negative-dst-offset");
    }

    @Test
    void nativeDecompressRejectsDistantSourceOffsetWithoutCrashing() throws Exception {
        assumeTrue(LZ4.isNativeAvailable());
        assertGracefulRangeFailure("decompress-distant-src-offset");
    }

    @Test
    void nativeNullArgumentsThrowInsteadOfCrashing() throws Exception {
        assumeTrue(LZ4.isNativeAvailable());
        ChildResult result = runChild(null, "null-arguments");
        assertEquals(0, result.exitCode(), result.output());
    }

    @Test
    void corruptNativeLibraryFallsBackToJava() throws Exception {
        String os = System.getProperty("os.name", "").toLowerCase();
        String arch = System.getProperty("os.arch", "").toLowerCase();
        boolean linuxAmd64 = os.contains("linux") && (arch.equals("amd64") || arch.equals("x86_64"));
        boolean macArm64 = os.contains("mac") && (arch.equals("aarch64") || arch.equals("arm64"));
        assumeTrue(linuxAmd64 || macArm64);
        String resource = linuxAmd64
                ? "native/linux-amd64/libfemtolz4.so"
                : "native/darwin-aarch64/libfemtolz4.dylib";
        Path resourceRoot = Files.createTempDirectory(Path.of("target"), "corrupt-native-");
        try {
            Path library = resourceRoot.resolve(resource);
            Files.createDirectories(library.getParent());
            Files.write(library, new byte[]{1, 2, 3, 4, 5, 6, 7, 8});
            ChildResult result = runChild(resourceRoot, "fallback-requires-unavailable");
            assertEquals(0, result.exitCode(), result.output());
        } finally {
            deleteTree(resourceRoot);
        }
    }

    /** Child entry point, public so ProcessBuilder can invoke it without Maven. */
    public static void main(String[] args) {
        try {
            switch (args[0]) {
                case "compress-negative-length" -> expectRangeFailure(() ->
                        LZ4.compress(new byte[]{1}, 0, -1, new byte[128], 0, 1));
                case "compress-source-length" -> expectRangeFailure(() ->
                        LZ4.compress(new byte[17], 0, 100,
                                new byte[LZ4.maxCompressedLength(100)], 0, 1));
                case "compress-negative-dst-offset" -> expectRangeFailure(() ->
                        LZ4.compress(new byte[32], 0, 32, new byte[128], -1, 1));
                case "decompress-dst-length" -> expectRangeFailure(() ->
                        LZ4.decompress(new byte[]{0x30, 1, 2, 3}, 0, 4, new byte[2], 0, 3));
                case "decompress-negative-dst-offset" -> expectRangeFailure(() ->
                        LZ4.decompress(new byte[]{0x30, 1, 2, 3}, 0, 4, new byte[8], -1, 3));
                case "decompress-distant-src-offset" -> expectRangeFailure(() ->
                        LZ4.decompress(new byte[1], 16 * 1024 * 1024, 1, new byte[8], 0, 8));
                case "null-arguments" -> nullArguments();
                case "fallback-requires-unavailable" -> fallbackRequiresUnavailable();
                default -> throw new IllegalArgumentException(args[0]);
            }
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(90);
        }
    }

    private static void expectRangeFailure(Runnable operation) {
        try {
            operation.run();
        } catch (IndexOutOfBoundsException | IllegalArgumentException | LZ4Exception expected) {
            System.out.println("graceful=" + expected.getClass().getName());
            return;
        }
        throw new AssertionError("invalid array range returned normally");
    }

    private static void nullArguments() {
        expectNullFailure(() -> LZ4.compress(null, 0, 1, new byte[32], 0, 1));
        expectNullFailure(() -> LZ4.compress(new byte[1], 0, 1, null, 0, 1));
        expectNullFailure(() -> LZ4.decompress(null, 0, 1, new byte[32], 0, 1));
        expectNullFailure(() -> LZ4.decompress(new byte[1], 0, 1, null, 0, 1));
    }

    private static void expectNullFailure(Runnable operation) {
        try {
            operation.run();
        } catch (NullPointerException expected) {
            return;
        }
        throw new AssertionError("null argument returned normally");
    }

    private static void fallbackRequiresUnavailable() {
        if (LZ4.isNativeAvailable()) throw new AssertionError("corrupt library was loaded");
        byte[] source = "fallback payload fallback payload".getBytes(StandardCharsets.UTF_8);
        if (!Arrays.equals(source, LZ4.decompress(LZ4.compress(source), source.length))) {
            throw new AssertionError("Java fallback round-trip failed");
        }
        System.out.println("native=false, Java round-trip passed");
    }

    private static void assertGracefulRangeFailure(String mode) throws Exception {
        ChildResult result = runChild(null, mode);
        assertEquals(0, result.exitCode(), result.output());
    }

    private static ChildResult runChild(Path extraClasspath, String mode) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = extraClasspath == null
                ? System.getProperty("java.class.path")
                : extraClasspath + System.getProperty("path.separator") + System.getProperty("java.class.path");
        Path tmp = Files.createDirectories(Path.of("target", "tmp"));
        Process process = new ProcessBuilder(java, "-Xmx64m", "-Djava.io.tmpdir=" + tmp.toAbsolutePath(),
                "-cp", classpath, NativeBoundaryTest.class.getName(), mode)
                .redirectErrorStream(true).start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor();
            return new ChildResult(-1, "timed out");
        }
        String output;
        try (InputStream in = process.getInputStream()) {
            output = new String(in.readNBytes(4096), StandardCharsets.UTF_8);
        }
        return new ChildResult(process.exitValue(), output);
    }

    private static void deleteTree(Path root) throws IOException {
        if (root == null || !Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private record ChildResult(int exitCode, String output) {}
}
