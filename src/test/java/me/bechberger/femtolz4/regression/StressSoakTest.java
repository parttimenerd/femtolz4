package me.bechberger.femtolz4.regression;

import me.bechberger.femtolz4.LZ4;
import me.bechberger.femtolz4.LZ4FrameInputStream;
import me.bechberger.femtolz4.LZ4FrameOutputStream;
import me.bechberger.femtolz4.LZ4Java;
import me.bechberger.femtolz4.XXHash32;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4FrameOutputStream.BLOCKSIZE;
import net.jpountz.lz4.LZ4FrameOutputStream.FLG.Bits;
import net.jpountz.xxhash.XXHashFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reproducible stress/soak driver for round 15. The actual workload runs in a
 * 256 MiB child JVM. Use {@code -Dsoak.seconds=...} to select its duration.
 * Every failure logs both the worker seed and the individual operation seed.
 */
@Tag("slow")
class StressSoakTest {
    private static final LZ4Factory REFERENCE = LZ4Factory.safeInstance();
    private static final net.jpountz.xxhash.XXHash32 REFERENCE_HASH =
            XXHashFactory.safeInstance().hash32();
    private static final int WORKERS = 8;
    private static final AtomicInteger FAILURES = new AtomicInteger();
    private static final AtomicLong OPERATIONS = new AtomicLong();
    private static final AtomicLong HEARTBEAT = new AtomicLong(System.nanoTime());
    private static final AtomicInteger ABANDONED = new AtomicInteger();
    private static final AtomicInteger INTERRUPTED = new AtomicInteger();
    private static final AtomicInteger CHURNED = new AtomicInteger();
    private static volatile boolean running = true;

    @Test
    void boundedChildSoakHasNoUnknownFailuresOrHangs() throws Exception {
        int seconds = Integer.getInteger("soak.seconds", 20);
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String[] command = {java, "-Xmx256m", "-XX:+UseSerialGC", "-cp",
                System.getProperty("java.class.path"), StressSoakTest.class.getName(),
                "child", Long.toString(150015001500L), Integer.toString(seconds)};
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        Thread output = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                in.transferTo(System.out);
            } catch (IOException ignored) {
                // The watchdog/destruction path owns abnormal process termination.
            }
        }, "output");
        output.setDaemon(true);
        output.start();
        boolean finished = false;
        try {
            finished = process.waitFor(seconds + 90L, TimeUnit.SECONDS);
        } finally {
            if (!finished && process.isAlive()) process.destroyForcibly();
        }
        output.join(5000);
        assertTrue(finished, "soak child exceeded its watchdog");
        assertEquals(0, process.exitValue(), "soak child reported an unknown failure or hang");
    }

    /** Public child entry point so the same workload can be run without Maven. */
    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !args[0].equals("child")) {
            throw new IllegalArgumentException("usage: child <masterSeed> <seconds>");
        }
        int status = runChild(Long.parseLong(args[1]), Integer.parseInt(args[2]));
        if (status != 0) System.exit(status);
    }

    private static int runChild(long masterSeed, int seconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        System.out.println("SOAK start seed=" + masterSeed + " seconds=" + seconds
                + " native=" + LZ4.isNativeAvailable() + " maxHeap="
                + Runtime.getRuntime().maxMemory());
        ExecutorService pool = Executors.newFixedThreadPool(WORKERS);
        List<Future<?>> futures = new ArrayList<>();
        for (int worker = 0; worker < WORKERS; worker++) {
            long workerSeed = masterSeed + worker * 0x9E3779B97F4A7C15L;
            futures.add(pool.submit(() -> worker(workerSeed, deadline)));
        }
        ScheduledExecutorService monitor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "monitor");
            t.setDaemon(true);
            return t;
        });
        monitor.scheduleAtFixedRate(() -> monitor(masterSeed), 5, 5, TimeUnit.SECONDS);
        Thread churn = new Thread(() -> churnLoop(masterSeed ^ 0x51A7E, deadline), "churn");
        churn.start();
        pool.shutdown();
        boolean terminated = pool.awaitTermination(seconds + 70L, TimeUnit.SECONDS);
        running = false;
        churn.join(5000);
        monitor.shutdownNow();
        if (!terminated || churn.isAlive()) {
            dumpWatchdog("termination timeout");
            return 3;
        }
        for (Future<?> future : futures) {
            try {
                future.get();
            } catch (java.util.concurrent.ExecutionException e) {
                logFailure("worker-future", masterSeed, masterSeed, e.getCause());
            }
        }
        System.out.println("SOAK end operations=" + OPERATIONS.get() + " abandoned=" + ABANDONED.get()
                + " interrupted=" + INTERRUPTED.get() + " churned=" + CHURNED.get()
                + " failures=" + FAILURES.get() + " heap=" + heapUsed() + " rssKiB=" + rssKiB());
        return FAILURES.get() == 0 ? 0 : 2;
    }

    private static void worker(long workerSeed, long deadline) {
        Random random = new Random(workerSeed);
        LZ4.Compressor[] compressors = {
                new LZ4Java(0), LZ4.compressorJava(1), LZ4.compressorJava(2),
                LZ4.compressorJava(3), LZ4.compressorJava(6), LZ4.compressorJava(9)
        };
        long iteration = 0;
        try {
            while (running && System.nanoTime() < deadline && FAILURES.get() < 20) {
                long operationSeed = random.nextLong();
                Random operation = new Random(operationSeed);
                int kind = operation.nextInt(12);
                try {
                    switch (kind) {
                        case 0, 1 -> blockRoundTrip(operation, operationSeed, compressors);
                        case 2 -> referenceBlockToFemto(operation, operationSeed);
                        case 3, 4 -> femtoFrameToReference(operation, operationSeed, compressors);
                        case 5, 6 -> referenceFrameToFemto(operation, operationSeed);
                        case 7 -> concatenatedFramesAndFooter(operation, operationSeed, compressors);
                        case 8 -> abandonedStreams(operation, operationSeed, compressors);
                        case 9 -> interruptedOutput(operation, operationSeed);
                        case 10 -> interruptedInput(operation, operationSeed);
                        default -> sharedReadOnlyDecode(operation, operationSeed);
                    }
                    OPERATIONS.incrementAndGet();
                    HEARTBEAT.set(System.nanoTime());
                } catch (Throwable failure) {
                    logFailure("kind-" + kind, workerSeed, operationSeed, failure);
                } finally {
                    // Synthetic interrupting delegates deliberately leave the flag set.
                    if (Thread.interrupted()) INTERRUPTED.incrementAndGet();
                }
                iteration++;
            }
        } catch (Throwable failure) {
            logFailure("worker-outer-iteration-" + iteration, workerSeed, workerSeed, failure);
        }
    }

    private static void blockRoundTrip(Random random, long seed, LZ4.Compressor[] compressors)
            throws IOException {
        int length = length(random, 96 * 1024);
        byte[] data = data(length, random, false);
        int srcOff = random.nextInt(7);
        int dstOff = random.nextInt(7);
        byte[] source = pad(data, srcOff, random.nextInt(4), (byte) 0x31);
        LZ4.Compressor compressor = compressors[random.nextInt(compressors.length)];
        byte[] compressed = new byte[dstOff + compressor.maxCompressedLength(length) + 4];
        Arrays.fill(compressed, (byte) 0x72);
        int n = compressor.compress(source, srcOff, length, compressed, dstOff,
                compressed.length - dstOff - 3);
        byte[] block = Arrays.copyOfRange(compressed, dstOff, dstOff + n);
        assertEquals(REFERENCE_HASH.hash(source, srcOff, length, 0), XXHash32.hash(source, srcOff, length),
                "hash operation seed=" + seed);
        if (length == 0) {
            assertEquals(0, LZ4Java.decompressJava(block, 0).length, "empty block seed=" + seed);
        } else {
            assertArrayEqualsSmall(data, referenceBlockDecode(block, length), "reference decode seed=" + seed);
        }
        assertArrayEqualsSmall(data, LZ4Java.decompressJava(block, length), "Java decode seed=" + seed);
        assertArrayEqualsSmall(data, LZ4.decompress(block, length), "dispatch decode seed=" + seed);
        for (int i = 0; i < dstOff; i++) assertEquals((byte) 0x72, compressed[i], "prefix canary");
        for (int i = dstOff + n; i < compressed.length; i++) {
            assertEquals((byte) 0x72, compressed[i], "suffix canary");
        }
    }

    private static void referenceBlockToFemto(Random random, long seed) {
        int length = 1 + length(random, 70_000);
        byte[] data = data(length, random, false);
        LZ4Compressor compressor = random.nextBoolean() ? REFERENCE.fastCompressor()
                : REFERENCE.highCompressor(1 + random.nextInt(17));
        byte[] block = compressor.compress(data);
        assertArrayEqualsSmall(data, LZ4Java.decompressJava(block, length), "reference block seed=" + seed);
        assertArrayEqualsSmall(data, LZ4.decompress(block, length), "reference dispatch seed=" + seed);
        byte[] output = new byte[length + 5];
        int decoded = LZ4.decompress(block, 0, block.length, output, 3, length);
        assertEquals(length, decoded, "offset decode length seed=" + seed);
        assertArrayEqualsSmall(data, Arrays.copyOfRange(output, 3, 3 + length), "offset decode seed=" + seed);
    }

    private static void femtoFrameToReference(Random random, long seed, LZ4.Compressor[] handles)
            throws IOException {
        int blockSize = random.nextBoolean() ? 64 * 1024 : 256 * 1024;
        byte[] expected = data(length(random, blockSize + 90_000), random, true);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(bytes, blockSize,
                handles[1 + random.nextInt(handles.length - 1)])) {
            writeRandom(out, expected, random);
        }
        byte[] encoded = bytes.toByteArray();
        try (InputStream in = new net.jpountz.lz4.LZ4FrameInputStream(new ChunkedInput(encoded, random))) {
            assertArrayEqualsSmall(expected, readRandom(in, expected, random),
                    "femto frame/reference seed=" + seed);
        }
        // Also read our own output with independently randomized read operations.
        try (InputStream in = new LZ4FrameInputStream(new ChunkedInput(encoded, random))) {
            assertArrayEqualsSmall(expected, readRandom(in, expected, random), "femto frame seed=" + seed);
        }
    }

    private static void referenceFrameToFemto(Random random, long seed) throws IOException {
        byte[] expected = data(length(random, 170_000), random, true);
        boolean dependent = random.nextBoolean();
        List<Bits> bits = new ArrayList<>();
        // lz4-java can only write independent blocks. Start with the supported
        // independent encoding, then designate those still-valid blocks as
        // dependent to exercise the dependent-reader history path.
        bits.add(Bits.BLOCK_INDEPENDENCE);
        if (random.nextBoolean()) bits.add(Bits.BLOCK_CHECKSUM);
        if (random.nextBoolean()) bits.add(Bits.CONTENT_CHECKSUM);
        if (random.nextBoolean()) bits.add(Bits.CONTENT_SIZE);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        LZ4Compressor compressor = random.nextBoolean() ? REFERENCE.fastCompressor()
                : REFERENCE.highCompressor(1 + random.nextInt(9));
        try (net.jpountz.lz4.LZ4FrameOutputStream out = new net.jpountz.lz4.LZ4FrameOutputStream(
                bytes, BLOCKSIZE.SIZE_64KB, expected.length, compressor, REFERENCE_HASH,
                bits.toArray(Bits[]::new))) {
            writeRandom(out, expected, random);
        }
        byte[] encoded = bytes.toByteArray();
        if (dependent) {
            encoded[4] = (byte) (encoded[4] & ~0x20);
            int hcPosition = (encoded[4] & 0x08) != 0 ? 14 : 6;
            int descriptorLength = hcPosition - 4;
            encoded[hcPosition] = (byte) ((REFERENCE_HASH.hash(encoded, 4, descriptorLength, 0) >>> 8) & 255);
        }
        try (InputStream in = new LZ4FrameInputStream(new ChunkedInput(encoded, random))) {
            assertArrayEqualsSmall(expected, readRandom(in, expected, random),
                    "reference frame/femto seed=" + seed + " dependent=" + dependent);
        }
    }

    private static void concatenatedFramesAndFooter(Random random, long seed, LZ4.Compressor[] handles)
            throws IOException {
        byte[][] parts = {data(length(random, 30_000), random, true),
                data(length(random, 30_000), random, true)};
        ByteArrayOutputStream joined = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(joined, 64 * 1024,
                    handles[1 + random.nextInt(handles.length - 1)])) {
                writeRandom(out, part, random);
            }
        }
        ByteArrayInputStream underlying;
        byte[] footer = new byte[1 + random.nextInt(19)];
        random.nextBytes(footer);
        byte[] withFooter = Arrays.copyOf(joined.toByteArray(), joined.size() + footer.length);
        System.arraycopy(footer, 0, withFooter, joined.size(), footer.length);
        underlying = new ByteArrayInputStream(withFooter);
        try (LZ4FrameInputStream in = new LZ4FrameInputStream(underlying, true)) {
            assertArrayEqualsSmall(parts[0], readRandom(in, parts[0], random), "single frame seed=" + seed);
        }
        // The exact split is obtained by independently consuming just the first reference frame.
        ByteArrayInputStream referenceUnderlying = new ByteArrayInputStream(withFooter);
        try (var in = new net.jpountz.lz4.LZ4FrameInputStream(referenceUnderlying, true)) {
            in.readAllBytes();
        }
        assertEquals(referenceUnderlying.available(), underlying.available(), "single-frame tail seed=" + seed);
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.writeBytes(parts[0]);
        all.writeBytes(parts[1]);
        try (InputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(joined.toByteArray()))) {
            assertArrayEqualsSmall(all.toByteArray(), in.readAllBytes(), "concatenated frames seed=" + seed);
        }
    }

    private static void abandonedStreams(Random random, long seed, LZ4.Compressor[] handles)
            throws IOException {
        byte[] data = data(length(random, 90_000), random, true);
        for (int i = 0; i < 3; i++) {
            LZ4FrameOutputStream out = new LZ4FrameOutputStream(new ByteArrayOutputStream(), 64 * 1024,
                    handles[1 + random.nextInt(handles.length - 1)]);
            int n = data.length == 0 ? 0 : random.nextInt(data.length + 1);
            out.write(data, 0, n);
            if (random.nextBoolean()) out.flush();
            // Deliberately no close: only GC/liveness is under test for these partial frames.
            ABANDONED.incrementAndGet();
        }
        ByteArrayOutputStream complete = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(complete, 64 * 1024, 1)) {
            out.write(data);
        }
        for (int i = 0; i < 3; i++) {
            LZ4FrameInputStream in = new LZ4FrameInputStream(new ByteArrayInputStream(complete.toByteArray()));
            if (data.length != 0) in.readNBytes(random.nextInt(data.length + 1));
            ABANDONED.incrementAndGet();
        }
    }

    private static void interruptedOutput(Random random, long seed) throws IOException {
        InterruptBeforeOutput delegate = new InterruptBeforeOutput(1 + random.nextInt(20));
        LZ4FrameOutputStream out = new LZ4FrameOutputStream(delegate, 64 * 1024, 1);
        byte[] data = data(length(random, 90_000), random, true);
        Thread.currentThread().interrupt();
        try {
            out.write(data);
        } catch (InterruptedIOException expected) {
            INTERRUPTED.incrementAndGet();
        } finally {
            // The synthetic delegate intentionally follows the JDK convention of
            // leaving the interrupt status set after InterruptedIOException.
            Thread.interrupted();
        }
        ABANDONED.incrementAndGet();
    }

    private static void interruptedInput(Random random, long seed) throws IOException {
        byte[] data = data(length(random, 90_000), random, true);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        try (LZ4FrameOutputStream out = new LZ4FrameOutputStream(encoded, 64 * 1024, 1)) {
            out.write(data);
        }
        InterruptBeforeInput delegate = new InterruptBeforeInput(encoded.toByteArray(), 1 + random.nextInt(25));
        Thread.currentThread().interrupt();
        try {
            LZ4FrameInputStream in = new LZ4FrameInputStream(delegate);
            in.readAllBytes();
            ABANDONED.incrementAndGet();
        } catch (InterruptedIOException expected) {
            INTERRUPTED.incrementAndGet();
            ABANDONED.incrementAndGet();
        } finally {
            Thread.interrupted();
        }
    }

    private static void sharedReadOnlyDecode(Random random, long seed) {
        byte[] data = data(1 + length(random, 65_536), random, false);
        byte[] referenceCompressed = REFERENCE.fastCompressor().compress(data);
        for (int i = 0; i < 6; i++) {
            assertArrayEqualsSmall(data, LZ4.decompress(referenceCompressed, data.length),
                    "shared read-only source seed=" + seed + " iteration=" + i);
        }
    }

    private static void churnLoop(long masterSeed, long deadline) {
        int id = 0;
        while (running && System.nanoTime() < deadline && id < 2048) {
            long seed = masterSeed + id;
            int level = (id & 15) == 0 ? 9 : 1;
            Thread thread = new Thread(() -> {
                try {
                    byte[] data = new byte[8192];
                    new Random(seed).nextBytes(data);
                    Arrays.fill(data, 256, 4096, (byte) 0x55);
                    LZ4.Compressor compressor = LZ4.compressor(level);
                    byte[] destination = new byte[compressor.maxCompressedLength(data.length)];
                    int n = compressor.compress(data, 0, data.length, destination, 0, destination.length);
                    byte[] block = Arrays.copyOf(destination, n);
                    assertArrayEqualsSmall(data, LZ4.decompress(block, data.length), "churn seed=" + seed);
                    assertArrayEqualsSmall(data, referenceBlockDecode(block, data.length),
                            "churn reference decode seed=" + seed);
                } catch (Throwable failure) {
                    logFailure("thread-churn", masterSeed, seed, failure);
                }
            }, "one-shot-" + id);
            thread.start();
            try {
                thread.join(3000);
                if (thread.isAlive()) {
                    thread.interrupt();
                    logFailure("churn-join-timeout", masterSeed, seed, new TimeoutExceptionLite());
                    break;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            id++;
            CHURNED.incrementAndGet();
            try {
                Thread.sleep(15);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private static int monitorTicks;

    private static void monitor(long masterSeed) {
        long now = System.nanoTime();
        long stalledMillis = TimeUnit.NANOSECONDS.toMillis(now - HEARTBEAT.get());
        if (stalledMillis > 25_000) dumpWatchdog("no operation heartbeat for " + stalledMillis + " ms");
        if (stalledMillis > 75_000) {
            System.out.println("WATCHDOG fatal; halting child");
            Runtime.getRuntime().halt(3);
        }
        if (monitorTicks++ % 6 == 0) {
            System.gc();
            System.out.println("METRIC operations=" + OPERATIONS + " abandoned=" + ABANDONED
                    + " interrupted=" + INTERRUPTED + " churned=" + CHURNED + " failures=" + FAILURES
                    + " threads=" + Thread.activeCount() + " heap=" + heapUsed() + " rssKiB=" + rssKiB());
        }
    }

    private static void dumpWatchdog(String reason) {
        System.out.println("WATCHDOG " + reason + " operations=" + OPERATIONS + " failures=" + FAILURES);
        Thread.getAllStackTraces().forEach((thread, frames) -> {
            System.out.println("THREAD " + thread.getName() + " state=" + thread.getState());
            for (int i = 0; i < Math.min(8, frames.length); i++) System.out.println("  " + frames[i]);
        });
    }

    private static long heapUsed() {
        return Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
    }

    private static String rssKiB() {
        try {
            Process ps = new ProcessBuilder("/bin/ps", "-o", "rss=", "-p",
                    Long.toString(ProcessHandle.current().pid())).redirectErrorStream(true).start();
            String value = new String(ps.getInputStream().readNBytes(64), StandardCharsets.US_ASCII).trim();
            return ps.waitFor(2, TimeUnit.SECONDS) && ps.exitValue() == 0 ? value : "unknown";
        } catch (Exception e) {
            return "unknown";
        }
    }

    private static void writeRandom(OutputStream out, byte[] data, Random random) throws IOException {
        int position = 0;
        while (position < data.length) {
            int operation = random.nextInt(9);
            if (operation == 0) {
                out.write(data[position++] & 255);
            } else {
                int n = Math.min(switch (operation) {
                    case 1, 2 -> 1;
                    case 3 -> 2 + random.nextInt(23);
                    case 4 -> data.length - position;
                    default -> 1 + random.nextInt(2048);
                }, data.length - position);
                if (random.nextBoolean()) {
                    out.write(data, position, n);
                } else {
                    int padding = 1 + random.nextInt(2);
                    byte[] padded = new byte[padding + n];
                    System.arraycopy(data, position, padded, padding, n);
                    out.write(padded, padding, n);
                }
                position += n;
            }
            if (random.nextInt(7) == 0) out.flush();
        }
        if (random.nextBoolean()) out.flush();
    }

    private static byte[] readRandom(InputStream in, byte[] expected, Random random) throws IOException {
        ByteArrayOutputStream decoded = new ByteArrayOutputStream();
        int remaining = expected.length;
        while (true) {
            int operation = random.nextInt(11);
            if (operation == 0) {
                int r = in.read(new byte[0], 0, 0);
                if (r != 0 && !(r == -1 && remaining == 0)) throw new AssertionError("zero read=" + r);
                if (remaining == 0 && r == -1) break;
                continue;
            }
            if (operation == 1) {
                int b = in.read();
                if (b < 0) break;
                decoded.write(b);
                remaining--;
            } else if (operation == 2 && remaining > 0) {
                long wanted = Math.min(random.nextInt(24), remaining);
                long skipped = in.skip(wanted);
                if (skipped < 0 || skipped > wanted) throw new AssertionError("skip=" + skipped);
                int position = decoded.size();
                decoded.write(expected, position, (int) skipped);
                remaining -= skipped;
            } else {
                int wanted = switch (operation) {
                    case 3, 4 -> 1;
                    case 5 -> expected.length + 17;
                    default -> 1 + random.nextInt(2048);
                };
                byte[] buffer = new byte[wanted + random.nextInt(3)];
                int n = in.read(buffer, 0, buffer.length);
                if (n < 0) break;
                decoded.write(buffer, 0, n);
                remaining -= n;
            }
            if (remaining < 0) throw new AssertionError("decoded more than expected");
        }
        if (remaining != 0) throw new AssertionError("short decoded stream, remaining=" + remaining);
        return decoded.toByteArray();
    }

    private static byte[] referenceBlockDecode(byte[] block, int length) {
        byte[] output = new byte[length];
        int n = REFERENCE.safeDecompressor().decompress(block, 0, block.length, output, 0, length);
        assertEquals(length, n, "reference decoded length");
        return output;
    }

    private static byte[] data(int length, Random random, boolean frameSafe) {
        byte[] result = new byte[length];
        int family = random.nextInt(8);
        switch (family) {
            case 0 -> random.nextBytes(result);
            case 1 -> Arrays.fill(result, (byte) random.nextInt());
            case 2 -> {
                byte[] pattern = new byte[1 + random.nextInt(32)];
                random.nextBytes(pattern);
                for (int i = 0; i < length; i++) result[i] = pattern[i % pattern.length];
            }
            case 3 -> {
                for (int i = 0; i < length; ) {
                    int run = Math.min(1 + random.nextInt(90), length - i);
                    Arrays.fill(result, i, i + run, (byte) random.nextInt());
                    i += run;
                    int noise = Math.min(random.nextInt(80), length - i);
                    for (int j = 0; j < noise; j++) result[i + j] = (byte) random.nextInt();
                    i += noise;
                }
            }
            case 4 -> {
                random.nextBytes(result);
                for (int at = 64; at + 24 < length; at += 101) System.arraycopy(result, 0, result, at, 24);
            }
            case 5 -> {
                byte[] record = "FLJ\0jdk.ExecutionSample\0thread=soak-worker\0value=731\n"
                        .getBytes(StandardCharsets.ISO_8859_1);
                for (int i = 0; i < length; i++) result[i] = record[i % record.length];
            }
            case 6 -> {
                for (int i = 0; i < length; i++) result[i] = (byte) (i * 31 + i / 7);
            }
            default -> {
                for (int i = 0; i < length; i++) result[i] = (byte) (random.nextInt(9) == 0 ? random.nextInt() : 0);
            }
        }
        return result;
    }

    private static int length(Random random, int maximum) {
        int choice = random.nextInt(100);
        int value;
        if (choice < 30) value = random.nextInt(33);
        else if (choice < 65) value = random.nextInt(Math.min(maximum, 2048) + 1);
        else if (choice < 90) value = random.nextInt(maximum + 1);
        else value = Math.max(0, maximum - random.nextInt(Math.min(maximum + 1, 12)));
        return value;
    }

    private static byte[] pad(byte[] data, int prefix, int suffix, byte fill) {
        byte[] padded = new byte[prefix + data.length + suffix];
        Arrays.fill(padded, fill);
        System.arraycopy(data, 0, padded, prefix, data.length);
        return padded;
    }

    private static void assertArrayEqualsSmall(byte[] expected, byte[] actual, String message) {
        if (!Arrays.equals(expected, actual)) {
            int at = Arrays.mismatch(expected, actual);
            throw new AssertionError(message + ": expectedLength=" + expected.length + " actualLength="
                    + actual.length + " mismatch=" + at + (at >= 0 && at < expected.length && at < actual.length
                    ? " expected=" + (expected[at] & 255) + " actual=" + (actual[at] & 255) : ""));
        }
    }

    private static void logFailure(String kind, long workerSeed, long operationSeed, Throwable failure) {
        int number = FAILURES.incrementAndGet();
        if (number <= 20) {
            System.out.println("FAILURE #" + number + " kind=" + kind + " workerSeed=" + workerSeed
                    + " operationSeed=" + operationSeed + " exception=" + failure);
            StackTraceElement[] stack = failure.getStackTrace();
            for (int i = 0; i < Math.min(stack.length, 10); i++) System.out.println("  " + stack[i]);
        }
    }

    private static final class ChunkedInput extends ByteArrayInputStream {
        private final int chunk;
        private final boolean noSkip;
        ChunkedInput(byte[] data, Random random) {
            super(data);
            chunk = switch (random.nextInt(6)) {
                case 0, 1 -> 1;
                case 2 -> 2 + random.nextInt(15);
                default -> 17 + random.nextInt(4096);
            };
            noSkip = random.nextInt(4) == 0;
        }
        @Override public synchronized int read(byte[] b, int off, int len) {
            return super.read(b, off, Math.min(len, chunk));
        }
        @Override public synchronized long skip(long n) {
            return noSkip ? 0 : super.skip(Math.min(n, chunk));
        }
    }

    private static final class InterruptBeforeOutput extends OutputStream {
        private final ByteArrayOutputStream delegate = new ByteArrayOutputStream();
        private final long throwAt;
        private long calls;
        InterruptBeforeOutput(long throwAt) { this.throwAt = throwAt; }
        private void check() throws IOException {
            if (++calls == throwAt && Thread.currentThread().isInterrupted()) {
                InterruptedIOException failure = new InterruptedIOException("synthetic interrupt before output");
                failure.bytesTransferred = 0;
                throw failure;
            }
        }
        @Override public void write(int b) throws IOException { check(); delegate.write(b); }
        @Override public void write(byte[] b, int off, int len) throws IOException {
            check(); delegate.write(b, off, len);
        }
        @Override public void flush() throws IOException { check(); delegate.flush(); }
        @Override public void close() throws IOException { check(); delegate.close(); }
    }

    private static final class InterruptBeforeInput extends InputStream {
        private final ByteArrayInputStream delegate;
        private final long throwAt;
        private long calls;
        InterruptBeforeInput(byte[] data, long throwAt) {
            delegate = new ByteArrayInputStream(data);
            this.throwAt = throwAt;
        }
        private void check() throws InterruptedIOException {
            if (++calls == throwAt && Thread.currentThread().isInterrupted()) {
                InterruptedIOException failure = new InterruptedIOException("synthetic interrupt before input");
                failure.bytesTransferred = 0;
                throw failure;
            }
        }
        @Override public int read() throws IOException { check(); return delegate.read(); }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            check(); return delegate.read(b, off, len);
        }
        @Override public long skip(long n) throws IOException { check(); return delegate.skip(n); }
        @Override public int available() { return delegate.available(); }
    }

    private static final class TimeoutExceptionLite extends Exception {
        TimeoutExceptionLite() { super("one-shot compression thread did not join"); }
    }
}
