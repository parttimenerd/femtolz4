package me.bechberger.femtolz4;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;

/**
 * The released JAR must contain the native library of every advertised platform.
 *
 * <p>Needs the packaged JAR: it is skipped in a plain {@code mvn test} (nothing is packaged yet).
 * CI runs it after packaging with {@code mvn surefire:test -Dtest=PackagedJarTest
 * -Dfemtolz4.requirePackagedJar=true}, which turns a missing JAR into a failure.
 */
class PackagedJarTest {

    private static Path packagedJar() throws IOException {
        Path target = Path.of("target");
        if (!Files.isDirectory(target)) return null;
        try (var files = Files.list(target)) {
            return files.filter(f -> f.getFileName().toString().matches("femtolz4-.*\\.jar"))
                    .filter(f -> !f.getFileName().toString().matches(".*-(sources|javadoc)\\.jar"))
                    .findFirst().orElse(null);
        }
    }

    @Test
    void jarIncludesBothAdvertisedNativeLibraries() throws Exception {
        Path jar = packagedJar();
        if (Boolean.getBoolean("femtolz4.requirePackagedJar")) {
            assertNotNull(jar, "no packaged JAR in target/: run mvn package first");
        } else {
            assumeTrue(jar != null, "no packaged JAR in target/ (run mvn package; CI does)");
        }
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            assertAll(
                    () -> assertTrue(zip.getEntry("native/linux-amd64/libfemtolz4.so") != null,
                            "no Linux/amd64 native library in " + jar),
                    () -> assertTrue(zip.getEntry("native/darwin-aarch64/libfemtolz4.dylib") != null,
                            "no Darwin/aarch64 native library in " + jar));
        }
    }
}
