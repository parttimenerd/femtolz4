package me.bechberger.femtolz4.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** The README dependency snippet shows the version of the pom: release.py updates both, this catches drift. */
class ReadmeVersionTest {
    private static final Pattern SNIPPET =
            Pattern.compile("<artifactId>femtolz4</artifactId>\\s*<version>([^<]+)</version>");

    private static String versionIn(String file) throws Exception {
        Matcher m = SNIPPET.matcher(Files.readString(Path.of(file)));
        assertTrue(m.find(), file + " has no femtolz4 dependency version");
        return m.group(1);
    }

    @Test
    void readmeDependencySnippetShowsThePomVersion() throws Exception {
        assertEquals(versionIn("pom.xml"), versionIn("README.md"),
                "README.md dependency snippet and pom.xml disagree; release.py updates both");
    }
}
