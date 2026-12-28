package me.bechberger.femtolz4.regression;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The project version lives in pom.xml only; jar names elsewhere must not hard-code it. */
class VersionLiteralTest {
    private static final Pattern JAR_NAME = Pattern.compile("femtolz4-" + "\\d+\\.\\d+\\.\\d+");

    @Test
    void noFileHardCodesAVersionedJarName() throws IOException {
        List<Path> files = new ArrayList<>();
        files.add(Path.of("README.md"));
        files.add(Path.of("release.py"));
        try (Stream<Path> s = Files.list(Path.of("."))) {
            s.filter(p -> p.toString().endsWith(".sh")).forEach(files::add);
        }
        try (Stream<Path> s = Files.walk(Path.of(".github"))) {
            s.filter(Files::isRegularFile).forEach(files::add);
        }
        try (Stream<Path> s = Files.walk(Path.of("src/test/java"))) {
            s.filter(p -> p.toString().endsWith(".java"))
             .filter(p -> !p.getFileName().toString().equals("VersionLiteralTest.java"))
             .forEach(files::add);
        }
        List<String> offenders = new ArrayList<>();
        for (Path f : files) {
            if (!Files.isRegularFile(f)) continue;
            String[] lines = Files.readString(f).split("\n");
            for (int i = 0; i < lines.length; i++) {
                if (JAR_NAME.matcher(lines[i]).find()) offenders.add(f + ":" + (i + 1) + ": " + lines[i].trim());
            }
        }
        assertTrue(offenders.isEmpty(), "hard-coded versions: " + offenders);
    }
}
