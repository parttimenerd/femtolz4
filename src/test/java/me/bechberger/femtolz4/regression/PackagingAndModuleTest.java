package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** probes for JDK compatibility, JPMS execution, and native access. */
class PackagingAndModuleTest {
    private static final String MAIN = "me.bechberger.femtolz4.Main";

    @Test
    void automaticModuleCliRoundTripWorksOnCurrentJdk() throws Exception {
        Path root = Files.createTempDirectory(Path.of("target"), "module-");
        try {
            Path jar = root.resolve("femtolz4.jar");
            createProductionJar(jar);
            Path input = root.resolve("input.bin");
            Path compressed = root.resolve("payload.lz4");
            Path restored = root.resolve("restored.bin");
            byte[] payload = new byte[16 * 1024 + 37];
            for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i % 29);
            Files.write(input, payload);

            ChildResult compression = runModuleMain(jar, "compress",
                    input.toString(), compressed.toString(), "5");
            assertEquals(0, compression.exitCode(), compression.output());
            ChildResult decompression = runModuleMain(jar, "decompress",
                    compressed.toString(), restored.toString());
            assertEquals(0, decompression.exitCode(), decompression.output());
            assertArrayEquals(payload, Files.readAllBytes(restored));
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void nativeSkipReallySelectsPureJavaAfterNativeLibraryWasBuilt() throws Exception {
        assumeTrue(isMacArm64());
        Path resourceRoot = Files.createTempDirectory(Path.of("target"), "native-skip-");
        try {
            ChildResult build = buildDarwinNativeLibrary(resourceRoot);
            assertEquals(0, build.exitCode(), build.output());

            ChildResult result = runChild(resourceRoot, "native-access", true);
            assertEquals(0, result.exitCode(), result.output());
            assertTrue(result.output().contains("native=false"),
                    "-Dnative.skip=true still loaded the previously built native resource: " + result.output());
        } finally {
            deleteTree(resourceRoot);
        }
    }

    @Test
    void darwinNativeBuildWorksWithoutJavaHomeEnvironmentVariable() throws Exception {
        assumeTrue(isMacArm64());
        Path root = Files.createTempDirectory(Path.of("target"), "darwin-build-");
        try {
            Path script = root.resolve("build_native.py");
            Files.copy(Path.of("build_native.py"), script);
            Path nativeSource = Files.createDirectories(root.resolve("src/main/native"));
            for (String name : new String[]{"femtolz4_jni.c", "lz4_src.c", "lz4.h"}) {
                Files.copy(Path.of("src/main/native").resolve(name), nativeSource.resolve(name));
            }
            Files.createDirectories(root.resolve("tmp"));
            ProcessBuilder builder = new ProcessBuilder("python3", script.toAbsolutePath().toString(), "darwin-aarch64")
                    .directory(root.toFile()).redirectErrorStream(true);
            builder.environment().remove("JAVA_HOME");
            builder.environment().put("TMPDIR", root.resolve("tmp").toAbsolutePath().toString());
            Process process = builder.start();
            process.getOutputStream().close();

            String output;
            try (InputStream in = process.getInputStream()) {
                output = new String(in.readNBytes(8192), StandardCharsets.UTF_8);
            }
            boolean finished = process.waitFor(30, TimeUnit.SECONDS);
            if (!finished) process.destroyForcibly();
            assertTrue(finished, "Darwin native build timed out: " + output);
            assertEquals(0, process.exitValue(), output);
        } finally {
            deleteTree(root);
        }
    }

    @Test
    void jdk24PlusNativeAccessMitigationsAreDocumented() throws Exception {
        assumeTrue(Runtime.version().feature() >= 24);
        String resource = nativeResourceForThisPlatform();
        assumeTrue(resource != null);

        Path resourceRoot = Files.createTempDirectory(Path.of("target"), "native-resource-");
        try {
            Path library = resourceRoot.resolve(resource);
            Files.createDirectories(library.getParent());
            // System.load performs the JDK native-access check before trying to parse the file.
            Files.write(library, new byte[]{1, 2, 3, 4, 5, 6, 7, 8});
            ChildResult result = runChild(resourceRoot, "native-access");
            assertEquals(0, result.exitCode(), result.output());
            assertTrue(result.output().contains(
                            "java.lang.System::load has been called by me.bechberger.femtolz4.NativeLZ4"),
                    result.output());
            assertTrue(result.output().contains("native=false, round-trip passed"), result.output());

            String readme = Files.readString(Path.of("README.md"), StandardCharsets.UTF_8);
            assertAll("Document the two distinct native-access module names required by real deployments",
                    () -> assertTrue(readme.contains("--enable-native-access=ALL-UNNAMED"),
                            "README has no classpath guidance for JDK 24+"),
                    () -> assertTrue(readme.contains("--enable-native-access=femtolz4"),
                            "README has no automatic-module guidance for JDK 24+"));
        } finally {
            deleteTree(resourceRoot);
        }
    }

    /** Child entry point, public so ProcessBuilder can invoke it without Maven. */
    public static void main(String[] args) throws Exception {
        if (!Arrays.equals(args, new String[]{"native-access"})) {
            throw new IllegalArgumentException(Arrays.toString(args));
        }
        byte[] source = "native access probe native access probe".getBytes(StandardCharsets.UTF_8);
        byte[] compressed = LZ4.compress(source);
        byte[] restored = LZ4.decompress(compressed, source.length);
        if (!Arrays.equals(source, restored)) throw new AssertionError("round-trip failed");
        System.out.println("native=" + LZ4.isNativeAvailable() + ", round-trip passed");
    }

    private static void createProductionJar(Path jar) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, MAIN);
        Path classes = Path.of("target", "classes");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest);
             var paths = Files.walk(classes)) {
            for (Path file : paths.filter(Files::isRegularFile).sorted().toList()) {
                String name = classes.relativize(file).toString().replace(file.getFileSystem().getSeparator(), "/");
                out.putNextEntry(new JarEntry(name));
                Files.copy(file, out);
                out.closeEntry();
            }
        }
    }

    private static ChildResult runModuleMain(Path jar, String... arguments) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String[] command = new String[5];
        command[0] = java;
        command[1] = "-Djava.io.tmpdir=" + jar.getParent().toAbsolutePath();
        command[2] = "-p";
        command[3] = jar.toAbsolutePath().toString();
        command[4] = "-m";
        String[] moduleAndArguments = new String[1 + arguments.length];
        moduleAndArguments[0] = "femtolz4/" + MAIN;
        System.arraycopy(arguments, 0, moduleAndArguments, 1, arguments.length);
        return run(command, moduleAndArguments);
    }

    private static ChildResult buildDarwinNativeLibrary(Path resourceRoot) throws Exception {
        String javaHome = System.getProperty("java.home");
        Path library = resourceRoot.resolve("native/darwin-aarch64/libfemtolz4.dylib");
        Files.createDirectories(library.getParent());
        return run(new String[]{"clang", "-O2", "-arch", "arm64", "-shared", "-fPIC",
                "-fvisibility=hidden", "-I" + javaHome + "/include", "-I" + javaHome + "/include/darwin",
                "-I" + Path.of("src/main/native").toAbsolutePath(),
                Path.of("src/main/native/femtolz4_jni.c").toAbsolutePath().toString(),
                "-o", library.toAbsolutePath().toString()});
    }

    private static ChildResult runChild(Path extraClasspath, String mode) throws Exception {
        return runChild(extraClasspath, mode, false);
    }

    private static ChildResult runChild(Path extraClasspath, String mode, boolean nativeSkip) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Path tmp = Files.createDirectories(Path.of("target", "tmp"));
        String classpath = extraClasspath + System.getProperty("path.separator")
                + System.getProperty("java.class.path");
        return run(new String[]{java, "-Djava.io.tmpdir=" + tmp.toAbsolutePath(),
                "-Dnative.skip=" + nativeSkip, "-cp", classpath,
                PackagingAndModuleTest.class.getName()}, mode);
    }

    private static ChildResult run(String[] prefix, String... arguments) throws Exception {
        String[] command = Arrays.copyOf(prefix, prefix.length + arguments.length);
        System.arraycopy(arguments, 0, command, prefix.length, arguments.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor();
            return new ChildResult(-1, "timed out");
        }
        String output;
        try (InputStream in = process.getInputStream()) {
            output = new String(in.readNBytes(8192), StandardCharsets.UTF_8);
        }
        return new ChildResult(process.exitValue(), output);
    }

    private static boolean isMacArm64() {
        String os = System.getProperty("os.name", "").toLowerCase();
        String arch = System.getProperty("os.arch", "").toLowerCase();
        return os.contains("mac") && (arch.equals("aarch64") || arch.equals("arm64"));
    }

    private static String nativeResourceForThisPlatform() {
        String os = System.getProperty("os.name", "").toLowerCase();
        String arch = System.getProperty("os.arch", "").toLowerCase();
        if (os.contains("linux") && (arch.equals("amd64") || arch.equals("x86_64"))) {
            return "native/linux-amd64/libfemtolz4.so";
        }
        if (os.contains("mac") && (arch.equals("aarch64") || arch.equals("arm64"))) {
            return "native/darwin-aarch64/libfemtolz4.dylib";
        }
        return null;
    }

    private static void deleteTree(Path root) throws IOException {
        if (root == null || !Files.exists(root)) return;
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }

    private record ChildResult(int exitCode, String output) {}
}
