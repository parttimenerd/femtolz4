package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4FrameOutputStream;
import net.jpountz.lz4.LZ4Factory;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** documentation and public-API contract reproducers. */
class DocumentationContractTest {

    @Test
    void readmeDefaultBlockSizeMatchesTheDefaultFrameWriter() throws Exception {
        assertEquals(4 << 20, LZ4FrameOutputStream.DEFAULT_BLOCK_SIZE,
                "production API control");
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream ignored = new LZ4FrameOutputStream(bytes)) {
            // An empty frame still exposes its negotiated block size in the descriptor.
        }
        assertEquals(0x70, bytes.toByteArray()[5] & 0xFF,
                "the default writer must advertise 4 MiB blocks");

        String readme = Files.readString(Path.of("README.md"));
        assertFalse(readme.contains("default: 1 MiB blocks")
                        || readme.contains("1 MiB (default)"),
                "README's two default-block-size statements must match DEFAULT_BLOCK_SIZE");
    }

    @Test
    void readmeDoesNotAdvertiseUnimplementedLevelsAndMissingConstants() throws Exception {
        assertEquals(9, LZ4.LEVEL_MAX, "implemented level ceiling control");
        assertThrows(NoSuchFieldException.class, () -> LZ4.class.getField("LZ4_BEST"));
        assertThrows(NoSuchFieldException.class, () -> LZ4.class.getField("LZ4_ULTRA"));
        String changelog = Files.readString(Path.of("CHANGELOG.md"));
        assertTrue(changelog.contains("levels 10–12 (lz4opt) and 13–14 (whole-block DP) are not implemented"),
                "changelog control");

        String readme = Files.readString(Path.of("README.md"));
        assertFalse(readme.contains("`LZ4_BEST`") || readme.contains("`LZ4_ULTRA`"),
                "README must not show constants which are absent from the public class");
        assertFalse(readme.contains("Levels 10–12 use")
                        || readme.contains("Levels 13–14 run"),
                "README must not claim optimal parsers which the changelog says are not implemented");
    }

    @Test
    void readmeNativePlatformLimitsMatchTheActualDarwinLoader() throws Exception {
        Method resourcePath = Class.forName("me.bechberger.femtolz4.NativeLZ4")
                .getDeclaredMethod("nativeResourcePath");
        resourcePath.setAccessible(true);
        String oldOs = System.getProperty("os.name");
        String oldArch = System.getProperty("os.arch");
        try {
            System.setProperty("os.name", "Mac OS X");
            System.setProperty("os.arch", "aarch64");
            assertEquals("/native/darwin-aarch64/libfemtolz4.dylib", resourcePath.invoke(null),
                    "loader control: Darwin/aarch64 is implemented");
        } finally {
            System.setProperty("os.name", oldOs);
            System.setProperty("os.arch", oldArch);
        }

        String readme = Files.readString(Path.of("README.md"));
        assertTrue(readme.contains("Mac/darwin/aarch64 included in every JAR"),
                "introductory native-platform control");
        assertFalse(readme.contains("Native acceleration is `linux/amd64` only")
                        || readme.contains("Native acceleration is bundled for `linux/amd64`;\nall other platforms fall back"),
                "README compatibility/limitations sections must not deny implemented Darwin native support");
    }

    @Test
    void maxCompressedLengthRejectsNegativeInputSizeLikeReference() {
        assertThrows(IllegalArgumentException.class,
                () -> LZ4Factory.safeInstance().fastCompressor().maxCompressedLength(-1),
                "reference argument-validation control");
        assertThrows(IllegalArgumentException.class, () -> LZ4.maxCompressedLength(-1),
                "a negative uncompressed size has no worst-case compressed length");
    }
}
