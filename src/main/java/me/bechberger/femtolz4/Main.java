package me.bechberger.femtolz4;

import java.io.*;
import java.nio.file.*;

/**
 * Minimal command-line interface:
 * <pre>
 *   femtolz4.jar compress   &lt;input&gt; &lt;output.lz4&gt; [level]
 *   femtolz4.jar decompress &lt;input.lz4&gt; &lt;output&gt;
 * </pre>
 * Level is from 1 (fastest) to 9 (best ratio), default 1.
 * Higher levels spend more CPU time searching for longer matches before writing
 * the compressed frame.
 */
public final class Main {

    public static void main(String[] args) throws IOException {
        int exitCode = run(args, System.err);
        if (exitCode != 0) System.exit(exitCode);
    }

    static int run(String[] args, PrintStream err) throws IOException {
        if (args.length < 3) {
            err.println("usage: femtolz4 compress|decompress <input> <output> [level]");
            return 1;
        }
        String cmd    = args[0];
        Path   input  = Path.of(args[1]);
        Path   output = Path.of(args[2]);

        try {
            if (cmd.equals("compress")) {
                int level = parseLevel(args);
                rejectSameFile(input, output);
                try (InputStream in = Files.newInputStream(input)) {
                    writeOutput(output, os -> {
                        try (OutputStream out = new LZ4FrameOutputStream(os, level)) {
                            in.transferTo(out);
                        }
                    });
                }
            } else if (cmd.equals("decompress")) {
                rejectSameFile(input, output);
                try (InputStream in = openFrame(input)) {
                    writeOutput(output, os -> {
                        try (OutputStream out = os) {
                            in.transferTo(out);
                        }
                    });
                }
            } else {
                err.println("unknown command: " + cmd);
                return 1;
            }
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            return 1;
        } catch (IOException | LZ4Exception e) {
            err.println("error: " + e);
            return 1;
        }
        err.printf("%s %s → %s%n", cmd, input.getFileName(), output.getFileName());
        return 0;
    }

    /** Opens the frame decoder; the file is closed again when the header is invalid. */
    private static InputStream openFrame(Path input) throws IOException {
        InputStream raw = Files.newInputStream(input);
        try {
            return new LZ4FrameInputStream(raw);
        } catch (Throwable t) {
            try {
                raw.close();
            } catch (IOException suppressed) {
                t.addSuppressed(suppressed);
            }
            throw t;
        }
    }

    private interface Body {
        void write(OutputStream out) throws IOException;
    }

    /**
     * Writes the output so that a failure never leaves a partial file and never destroys an existing
     * one: a regular (or not yet existing) output is written to a hidden sibling file that replaces it
     * only after the body succeeded. Anything else (a symlink, a device such as /dev/stdout) is
     * written directly.
     */
    private static void writeOutput(Path output, Body body) throws IOException {
        boolean exists = Files.exists(output, LinkOption.NOFOLLOW_LINKS);
        if (exists && !Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS)) {
            try (OutputStream os = Files.newOutputStream(output)) {
                body.write(os);
            }
            return;
        }
        Path abs = output.toAbsolutePath();
        Path tmp = abs.resolveSibling("." + abs.getFileName() + "." + Long.toHexString(System.nanoTime()) + ".tmp");
        OutputStream first;
        try {
            first = Files.newOutputStream(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (AccessDeniedException e) {
            // A writable file in a directory we cannot create files in: write it in place.
            try (OutputStream os = Files.newOutputStream(output)) {
                body.write(os);
            }
            return;
        }
        boolean done = false;
        try {
            try (OutputStream os = first) {
                body.write(os);
            }
            if (exists) {
                try {
                    Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(output));
                } catch (UnsupportedOperationException | IOException ignored) {
                    // best effort: keep the permissions of the existing file
                }
            }
            try {
                Files.move(tmp, abs, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING);
            }
            done = true;
        } finally {
            if (!done) Files.deleteIfExists(tmp);
        }
    }

    private static void rejectSameFile(Path input, Path output) throws IOException {
        boolean same = input.toAbsolutePath().normalize().equals(output.toAbsolutePath().normalize());
        if (!same) {
            try {
                same = Files.isSameFile(input, output);
            } catch (NoSuchFileException ignored) {
                // A not-yet-created output cannot alias an existing input.
            }
        }
        if (same) throw new IllegalArgumentException("input and output must be different files");
    }

    private static int parseLevel(String[] args) {
        if (args.length < 4) return LZ4.LEVEL_FAST;
        try {
            int level = Integer.parseInt(args[3]);
            if (level < LZ4.LEVEL_FAST || level > LZ4.LEVEL_MAX)
                throw new IllegalArgumentException(
                    "level must be between " + LZ4.LEVEL_FAST + " and " + LZ4.LEVEL_MAX + ", got: " + level);
            return level;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid level: " + args[3]);
        }
    }
}
