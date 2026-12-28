# femtolz4

A small Java library for LZ4 block and frame compression.

femtolz4 is an independent implementation of LZ4 based on [LaurentChardon/lz4](https://github.com/LaurentChardon/lz4),
no copied source, no vendored C library. The pure-Java path and the bundled C
extension share the same algorithmic structure. The library picks the faster path
automatically at runtime and falls back to pure Java everywhere else.

The goal is a small codebase, with small (50KB) releases with competitive performance and an optimized
native implementation for linux/amd64 and Mac/darwin/aarch64 included in every JAR.

_This is a prototype of the SapMachine team._

## Install

```xml
<dependency>
  <groupId>me.bechberger</groupId>
  <artifactId>femtolz4</artifactId>
  <version>0.3.0</version>
</dependency>
```

Requirements: JDK 17+, no other runtime dependencies.

## Quick start

Compress and decompress files using the frame stream API:

```java
import me.bechberger.femtolz4.LZ4FrameOutputStream;
import me.bechberger.femtolz4.LZ4FrameInputStream;

// Compress
try (var out = new LZ4FrameOutputStream(Files.newOutputStream(path))) {
    out.write(data);          // or: inputStream.transferTo(out)
}

// Decompress
try (var in = new LZ4FrameInputStream(Files.newInputStream(path))) {
    byte[] restored = in.readAllBytes();
}
```

The output is compatible with the `lz4` CLI tool and any spec-compliant LZ4 decoder.

## API

### Frame streams

`LZ4FrameOutputStream` and `LZ4FrameInputStream` are drop-in replacements for
`GZIPOutputStream` / `GZIPInputStream`. They are the right choice for almost
all use cases — use them unless you have a specific reason to manage raw blocks.

**Constructors:**

```java
new LZ4FrameOutputStream(out)                      // default: 4 MiB blocks, level 1
new LZ4FrameOutputStream(out, level)               // level 1–9, default block size
new LZ4FrameOutputStream(out, blockSize, level)    // explicit block size and level
new LZ4FrameOutputStream(out, LZ4.compress())      // pass a Compressor directly
new LZ4FrameOutputStream(out, LZ4.compressHigh())

new LZ4FrameInputStream(in)                        // default: reads concatenated frames
new LZ4FrameInputStream(in, true)                  // readSingleFrame: stop after first frame,
                                                   // leave remaining bytes on the stream
```

`readSingleFrame=true` is useful when an LZ4 frame is embedded inside a larger file format
with a non-LZ4 footer (e.g. CJFR). After `read()` returns -1, the underlying `InputStream`
is positioned immediately after the LZ4 end mark, leaving any trailing bytes untouched.
Any skippable frames before the LZ4 frame are still consumed. Mirrors lz4-java's
`readSingleFrame` parameter.

**Compression levels** (1–9):

| Level | Speed | Ratio |
|-------|-------|-------|
| 1 (default) | fastest | good |
| 5 | balanced | better |
| 9 (`LEVEL_MAX`) | slower | best |

**Block sizes:** 64 KiB, 256 KiB, 1 MiB, 4 MiB.
The default is 4 MiB. Smaller blocks reduce peak memory use; larger blocks
can improve ratio on compressible data.

### Block API

Use this only when you manage raw LZ4 blocks directly — for example, embedding
compressed data in a custom binary format where you store the original size yourself.

```java
// Compress a byte array
byte[] compressed = LZ4.compress(data);          // fastest (level 1)
byte[] compressed = LZ4.compressHigh(data);      // best ratio (level 9)

// Decompress — you must know the original (uncompressed) size
byte[] original = LZ4.decompress(compressed, originalSize);

// Low-level: compress into an existing buffer (the last argument is the chain depth:
// 1 = fastest, 256 = best ratio; dst must have room for the output, see below)
int compressedLen = LZ4.compress(src, srcOff, srcLen, dst, dstOff, maxChain);

// Worst-case output size (for pre-allocating dst)
int maxLen = LZ4.maxCompressedLength(srcLen);
```

### Compressor and Decompressor handles

`LZ4.compressor(int level)` returns a reusable `LZ4.Compressor` handle.
Reusing the same instance across calls avoids re-allocating hash tables.

```java
LZ4.Compressor c = LZ4.compressor(LZ4.LEVEL_DEFAULT); // level 9

// Use with frame stream
try (var out = new LZ4FrameOutputStream(sink, c)) { ... }

// Use directly: maxDestLen is the room in dst starting at dstOff. A dst of
// LZ4.maxCompressedLength(srcLen) bytes always suffices; a smaller one works if the
// output happens to fit, otherwise LZ4Exception is thrown and dst is left untouched.
int n = c.compress(src, srcOff, srcLen, dst, dstOff, dst.length - dstOff);
```

**Level constants:**

| Constant | Value | Description |
|----------|-------|-------------|
| `LEVEL_FAST` | 1 | Fastest compression (chain=1) |
| `LEVEL_DEFAULT` | 9 | Default / best ratio (chain=256) |
| `LEVEL_MAX` | 9 | Same as `LEVEL_DEFAULT` |

**Level → algorithm:**

| Level | Algorithm |
|-------|-----------|
| 1–2 | Hash chain, depth 1 (fast) |
| 3 | Hash chain, depth 4 |
| 4 | Hash chain, depth 8 |
| 5 | Hash chain, depth 16 |
| 6 | Hash chain, depth 32 |
| 7 | Hash chain, depth 64 |
| 8 | Hash chain, depth 128 |
| 9 | Hash chain, depth 256 |

Values outside levels 1–9 are clamped to that range; optimal-parser levels are not implemented.

Similarly, `LZ4.decompress()` / `LZ4.decompressor()` return a `LZ4.Decompressor`:

```java
LZ4.Decompressor d = LZ4.decompressor();
int consumed = d.decompress(src, srcOff, dst, dstOff, originalLen);
```

Like lz4-java's `LZ4FastDecompressor`, the handle restores exactly `originalLen` bytes, ignores
any bytes after the block and returns the number of **compressed** bytes it consumed (the
offset of whatever follows the block). It throws `LZ4Exception` if the block ends before
`originalLen` bytes were produced.

### xxHash-32

```java
int hash = XXHash32.hash(data, 0, data.length);   // seed = 0
```

Used internally for frame checksums; also available as a standalone utility.

## Behavior and guarantees

### Thread safety

| Object | Shared between threads? |
| --- | --- |
| `LZ4.compress(...)`, `LZ4.decompress(...)`, `XXHash32.hash(...)` (static methods) | yes |
| `LZ4.Decompressor` handles | yes (stateless) |
| `LZ4.Compressor` from `LZ4.compressor(level)` | yes |
| `LZ4.Compressor` from `LZ4.compressorJava(level)` / `LZ4Java` instances | yes, and calls run in parallel (no lock) |
| `LZ4FrameOutputStream`, `LZ4FrameInputStream` | no, like any `InputStream`/`OutputStream` |

A compressor keeps no per-call state. Its hash tables (32 KB to about 770 KB, depending on the level)
are borrowed from a small shared pool for the duration of one call and returned afterwards: the pool
holds a bounded number of idle table sets per table family, softly referenced so the garbage collector
can reclaim them, and nothing is tied to a thread, so short-lived threads leave nothing behind and
virtual threads are not pinned. A call that finds the pool empty (more concurrent compressions than idle
tables, or a nested call) allocates a fresh set.

### Exceptions

- `NullPointerException` / `IndexOutOfBoundsException`: null arrays, negative or out-of-range
  offsets and lengths (checked before any native code runs; `offset + length` overflow is caught).
- `IllegalArgumentException`: unsupported frame block size, `maxCompressedLength` of a negative
  or too large length, invalid CLI arguments.
- `LZ4Exception` (unchecked): malformed or truncated block or frame data, checksum mismatch,
  a declared content size that differs from the decoded size, a compressed block that ends right
  after a match, an empty compressed input, a fast decompressor whose source ends before
  `originalLen` bytes, and a `maxDestLen` that is too small for the output.
- `IOException`: errors of the underlying stream, and using a stream after `close()`.

### Reading frames

`LZ4FrameInputStream` distinguishes the two kinds of end of input:

- Between frames (right after an end mark): a clean end, `read()` returns -1. It is not final:
  if the source grows (a file being appended to) the next `read()` looks for a new frame again.
  A stream holding only skippable frames reads as empty.
- Inside a frame (missing end mark, cut-off block, partial magic number): `LZ4Exception`.

`close()` may be called repeatedly; reading after it throws `IOException`. Block buffers are
allocated on the first read and released on `close()`.

### Native or Java

If a native library for the platform is bundled (`linux/amd64`, `darwin/aarch64`) and loads, femtolz4
uses it **where it was measured to be clearly faster**, and the Java implementation otherwise: a JNI
call costs 40-140 ns, and the native decoder is not faster than the Java one on every CPU. Both
produce valid LZ4 and decode the same data; only speed differs. The rule (sizes in bytes):

| Operation | Linux x86-64 | macOS aarch64 |
| --- | --- | --- |
| fast decompressor (`LZ4.decompress()`) | native from 1024 decoded bytes | always Java |
| block decoder (`LZ4.decompress(...)`, frame reader) | native from 512 compressed bytes | always Java |
| compression level 1-2 | native from 1024 input bytes | native from 4096 |
| compression level 3-7 | native from 1024 | native at every size |
| compression level 8-9 | native from 1024 up to 16 384 (beyond, Java is as fast and does not hold up the garbage collector during a long call) | native at every size |

Override with system properties (`-1` = never native, `0` = always native):
`femtolz4.native.decodeMinBytes`, `femtolz4.native.safeDecodeMinBytes`, `femtolz4.native.compressMinBytes`
(level 1-2), `femtolz4.native.compressChainMinBytes` (level 3-9) and `femtolz4.native.deepChainMaxBytes`.
`LZ4.compressorJava`, `LZ4.decompressJava()` and `LZ4Java` always run in Java, dependent-block frames
decode in Java, and Java is the fallback if the library cannot be loaded. `-Dnative.skip=true` forces the
pure-Java path even if a library is packaged; `LZ4.isNativeAvailable()` tells whether one is loaded.

Measured speed of the native path relative to Java (x; above 1 native is faster; single thread, input
sizes 16 B to 4 MiB with text-like, mixed, random and all-zero data were measured; JDK 21 and 25 agree,
8 threads agree with 1 thread; the rows show text-like and random data). The shape: native wins for
compressible data from about 1 KiB, loses below about 500 B everywhere, and for random data the decoder
only wins from 64 KiB (random data is rarely stored as compressed blocks, the frame writer keeps it raw).

Linux x86-64, AMD Threadripper PRO 3995WX, JDK 25 (JDK 21 within 5 percent), one thread

| operation | data | 100 B | 1 KiB | 64 KiB | 1 MiB |
| --- | --- | ---: | ---: | ---: | ---: |
| fastdec | text | 0.79 | 1.89 | 2.35 | 1.86 |
| fastdec | random | 0.30 | 0.45 | 1.39 | 1.33 |
| safedec | text | 0.74 | 1.64 | 2.16 | 1.64 |
| safedec | random | 0.28 | 0.39 | 1.55 | 1.40 |
| comp1 | text | 0.97 | 1.20 | 1.32 | 1.22 |
| comp1 | random | 1.15 | 1.40 | 1.38 | 1.19 |
| comp5 | text | 1.01 | 1.21 | 1.28 | 1.25 |
| comp5 | random | 1.01 | 1.11 | 1.41 | 0.80 |
| comp9 | text | 1.00 | 1.19 | 1.02 | 1.01 |
| comp9 | random | 1.06 | 1.15 | 1.30 | 0.79 |

macOS aarch64, Apple M4 Pro, JDK 25, one thread

| operation | data | 100 B | 1 KiB | 64 KiB | 1 MiB |
| --- | --- | ---: | ---: | ---: | ---: |
| fastdec | text | 0.15 | 0.50 | 0.57 | 0.58 |
| fastdec | random | 0.06 | 0.13 | 1.25 | 1.09 |
| safedec | text | 0.14 | 0.55 | 0.68 | 0.65 |
| safedec | random | 0.07 | 0.13 | 1.28 | 1.17 |
| comp1 | text | 0.46 | 0.83 | 1.33 | 1.22 |
| comp1 | random | 0.55 | 0.86 | 0.88 | 1.85 |
| comp5 | text | 1.31 | 1.43 | 1.58 | 1.52 |
| comp5 | random | 1.24 | 0.95 | 1.41 | 1.31 |
| comp9 | text | 1.28 | 1.45 | 1.21 | 1.16 |
| comp9 | random | 1.25 | 0.95 | 1.43 | 1.12 |


### Writing frames

`LZ4FrameOutputStream` writes the frame header with the first write, `flush()` writes the buffered
partial block as a block of its own, `close()` writes the end mark and always closes the underlying
stream (also when writing the end mark fails). Invalid `write` arguments are rejected before
anything is written.

## Compatibility and limits

- Output is standard LZ4 frame format, readable by the `lz4` CLI and all
  spec-compliant decoders.
- `LZ4FrameInputStream` handles concatenated frames, skippable frames,
  block-independent and block-dependent frames.
- `LZ4FrameOutputStream` writes block-independent frames only.
- Header checksum, block checksum, and content checksum are verified when present.
- Malformed or truncated input throws `LZ4Exception` — it never crashes.
- Native acceleration is bundled for `linux/amd64` and `darwin/aarch64`;
  all other OS/architecture combinations fall back to pure Java automatically.

Frame feature support:

| Feature | Decode | Encode |
| --- | :---: | :---: |
| Independent blocks | yes | yes |
| Dependent blocks | yes | no |
| Block checksum | yes | no |
| Content checksum | yes | no |
| Skippable frames | yes | no |

## Limitations

- **`LZ4FrameOutputStream` writes block-independent frames only.** Block-dependent
  mode (better ratio on small blocks) is not implemented.
- **Native acceleration supports `linux/amd64` and `darwin/aarch64`.** All other
  OS/architecture combinations fall back to pure Java automatically.

## Relationship to lz4-java

[lz4-java](https://github.com/lz4/lz4-java) (and its fork
[yawkat/lz4-java](https://github.com/yawkat/lz4-java)) inspired femtolz4.
lz4-java covers more platforms and has a longer track record. femtolz4 trades
breadth for a much smaller, simpler codebase that doesn't depend on the lz4 library,
with a 50KB JAR (vs ~870KB for lz4-java).

The `LZ4.Compressor` and `LZ4.Decompressor` interfaces are intentionally
compatible with lz4-java's `LZ4Compressor` and `LZ4FastDecompressor`, so
migration is mostly a find-and-replace of factory calls.

## CLI

```
java -jar femtolz4.jar compress   <input>     <output.lz4> [level]
java -jar femtolz4.jar decompress <input.lz4> <output>
```

`level` is from `1` (fastest) to `9` (best ratio), default `1`.

Safety guarantees:

- The input and the output must be different files; the same path, a relative path to it, a
  symlink or a hard link to it are refused (exit status 1) before anything is written.
- The output is written to a hidden temporary file in the target's directory and moved into place
  when everything succeeded: a failure (unreadable input, truncated or corrupt `.lz4`, full disk)
  never destroys an existing output file and never leaves a partial one behind.
- Errors print `error: ...` to stderr and exit with status 1; success exits with 0.

## Building

Requirements: JDK 17+, Maven 3.6+.

```bash
mvn package
```

The JAR lands at `target/femtolz4-<version>.jar`.


### Native libraries

Pre-built native libraries for linux/amd64 and darwin/aarch64 are bundled in the
JAR under `native/<platform>/`. To rebuild the ones the current host can build:

```bash
python3 build_native.py                  # all targets for this host
python3 build_native.py linux-amd64
python3 build_native.py --list           # show available targets
```

On macOS the JDK headers are found through `/usr/libexec/java_home` if `JAVA_HOME` is not set.

To skip native builds and force the pure-Java path:

```bash
mvn package -Dnative.skip=true
```

#### Native access on JDK 24+

JDK 24 and later warn when a library calls the restricted `System.load` method.
The opt-in depends on how femtolz4 is deployed:

```bash
# Classpath (unnamed module)
java --enable-native-access=ALL-UNNAMED ...

# Automatic module named femtolz4
java --enable-native-access=femtolz4 ...
```

The flags suppress the warning and retain native acceleration. If native access
is denied (for example with `--illegal-native-access=deny` on runtimes that
support it), femtolz4 catches the loading failure and transparently uses its
pure-Java implementation; compressed data remains compatible, but native-path
performance is unavailable.

## Testing

```bash
mvn test                    # fast suite: unit, round-trip and property tests
mvn test -Pfuzz             # deep-fuzz suite: 50× more jqwik tries, adds deep-fuzz tests
mvn test -Dtest.full=true   # full suite: also runs slow/exhaustive tests
mvn test -Dnative.skip=true # skip native build, exercise the pure-Java path only
```

**`RobustnessTest`** — the decompressor must never crash, only throw `LZ4Exception`:
- every possible truncation of a valid compressed block or frame stream,
- random-garbage fuzzing fed directly as "compressed" input,
- crafted adversarial blocks: overflowing literal/match length fields,
  huge or zero match offsets, oversized frame block-size fields.

**`DecompressorFuzzTest`** — decompressor correctness and safety:
- differential oracle: femto-java and femto-native must agree on every input,
- bit-flip and multi-byte mutation of valid compressed blocks (never crashes),
- crafted raw LZ4 blocks for all token combinations, all match offsets 1–65535,
  all match lengths at overflow-encoding thresholds (4, 18–20, 273–275, …),
- overlap copy exhaustive: all offsets 1–7 × all match lengths 4–256,
- `srcOff` / `dstOff` independence; `dstLen` boundary semantics,
- 3000 tries: femto always succeeds on yawkat/yawkat-HC compressed output.

**`YawkatFuzzTest`** — all 11 compressor modes vs yawkat oracle (34 properties):
- 3000 random inputs: all 11 modes → femto-native, femto-java, yawkat all agree,
- MFLIMIT boundary stress, match-followed-by-short-tail, exact boundary lengths,
- sorted, descending, sawtooth, cycling byte range, alternating 16-byte blocks,
- single-repeated-byte, short-pattern-repeated, all-zeros, all-0xFF,
- mixed compressible/incompressible, adaptive-skip reset, Fibonacci-spaced matches,
- 2000 cross-compatibility tries: every compressor mode → yawkat oracle.

**`SpecFuzzTest`** — spec-derived invariants (S1–S10) for every LZ4 block format rule:
- overflow chain encoding for all litLen and matchLen (15 + n×255 + r),
- offset=0 rejected; offset=1 produces byte-run; max offset=65535 accepted,
- offset past written output rejected; overlapping copy semantics (reads own output),
- MFLIMIT compliance: all compressor modes verified against yawkat decoder,
- source and dest bounds: no read past `srcOff+srcLen`, canary bytes beyond `dstLen`,
- compressor invariants: determinism, `maxCompressedLength` bound, short inputs,
- deep-fuzz (activated by `-Pfuzz`): random crash-safety, bit-flip, cross-compatibility.

**`ProbeEdgeTest`** — structural edge cases: srcLen 0–11, back-to-back zero-literal
tokens, large srcOff sentinel boundary, dstOff with matchLowerBound, copyLiterals
at VarHandle boundaries (litLen 1–129), copyMatch exhaustive (offset 1–16 × len 4–64).

Slow tests (large-payload fuzzing, exhaustive truncation at higher chain depths) are
tagged `"slow"` and excluded by default; use `-Dtest.full=true` to include them.
Deep-fuzz tests (high-volume property tests) are tagged `"deep-fuzz"` and activated
by `-Pfuzz` (50× default jqwik tries) or `-Dtest.full=true`.

## Benchmark

Measured on Apple M4 Pro (macOS), JDK 25.
Comparison against [yawkat/lz4-java](https://github.com/yawkat/lz4-java) 1.11.0.
`femto-fast` / `femto-hc` = dispatch path (Java on macOS, native on linux/amd64);
`femto-java-*` forces the pure-Java path explicitly.
`yawkat-native` is the yawkat library's native path; `yawkat-java` its pure-Java path.

Run `./benchmark.sh` to regenerate with numbers from your own machine.

<!-- BENCHMARK:START -->
<!-- generated by benchmark.sh on 2026-08-24 — Apple M4 Pro, macOS — java version 25.0.3 -->

### HA_gc_details.jfr  (3 MB)

| implementation | compress MB/s | decompress MB/s | ratio |
|----------------|:-------------:|:---------------:|:-----:|
| femto-fast             |           682 |             890 | 1,71x |
| femto-hc               |           174 |            1073 | 2,02x |
| femto-java-fast        |           345 |             884 | 1,71x |
| femto-java             |           172 |            1096 | 2,02x |
| femto-java-hc          |            97 |            1086 | 2,05x |
| yawkat-native          |           875 |            1167 | 1,68x |
| yawkat-java            |       **942** |        **1269** | 1,68x |

### jvm17-gc-jfc.jfr  (7 MB)

| implementation | compress MB/s | decompress MB/s | ratio |
|----------------|:-------------:|:---------------:|:-----:|
| femto-fast             |           996 |            1308 | 2,24x |
| femto-hc               |           236 |            1482 | 2,48x |
| femto-java-fast        |           851 |            1389 | 2,24x |
| femto-java             |           252 |            1493 | 2,48x |
| femto-java-hc          |           122 |            1413 | 2,51x |
| yawkat-native          |          1066 |            1612 | 2,23x |
| yawkat-java            |      **1103** |        **1618** | 2,23x |

### flight.jfr  (13 MB)

| implementation | compress MB/s | decompress MB/s | ratio |
|----------------|:-------------:|:---------------:|:-----:|
| femto-fast             |          1135 |            1614 | 2,76x |
| femto-hc               |           279 |            1707 | 3,06x |
| femto-java-fast        |           953 |            1597 | 2,76x |
| femto-java             |           296 |            1699 | 3,06x |
| femto-java-hc          |           155 |            1707 | 3,10x |
| yawkat-native          |          1237 |        **1966** | 2,75x |
| yawkat-java            |      **1246** |            1961 | 2,75x |

### failure.jfr  (19 MB)

| implementation | compress MB/s | decompress MB/s | ratio |
|----------------|:-------------:|:---------------:|:-----:|
| femto-fast             |      **1416** |            2118 | 2,59x |
| femto-hc               |           471 |            2105 | 2,63x |
| femto-java-fast        |          1109 |            2178 | 2,59x |
| femto-java             |           494 |            2142 | 2,63x |
| femto-java-hc          |           101 |            1900 | 2,75x |
| yawkat-native          |          1333 |        **2251** | 2,60x |
| yawkat-java            |          1346 |            2174 | 2,60x |

### large_test.bin  (267 MB)

| implementation | compress MB/s | decompress MB/s | ratio |
|----------------|:-------------:|:---------------:|:-----:|
| femto-fast             |      **1438** |            2196 | 2,59x |
| femto-hc               |           473 |            2133 | 2,63x |
| femto-java-fast        |          1116 |            2166 | 2,59x |
| femto-java             |           494 |            2111 | 2,63x |
| femto-java-hc          |           100 |            1892 | 2,75x |
| yawkat-native          |          1326 |            2209 | 2,60x |
| yawkat-java            |          1329 |        **2247** | 2,60x |

### large.jfr  (262 MB)

| implementation | compress MB/s | decompress MB/s | ratio |
|----------------|:-------------:|:---------------:|:-----:|
| femto-fast             |          1132 |            1505 | 2,72x |
| femto-hc               |           306 |            1724 | 3,19x |
| femto-java-fast        |           956 |            1515 | 2,72x |
| femto-java             |           319 |            1733 | 3,19x |
| femto-java-hc          |            91 |            1699 | 3,29x |
| yawkat-native          |          1179 |            1780 | 2,80x |
| yawkat-java            |      **1180** |        **1787** | 2,80x |

### json-10m.bin (10 MB)

| implementation | compress MB/s | decompress MB/s | ratio |
|----------------|:-------------:|:---------------:|:-----:|
| femto-fast             |      **2768** |            3136 | 6,05x |
| femto-hc               |           411 |            6316 | 9,67x |
| femto-java-fast        |          2517 |            3261 | 6,05x |
| femto-java             |           369 |        **8320** | 9,67x |
| yawkat-fast            |          1519 |            2187 | 6,03x |
| yawkat-hc              |            81 |            3180 | 9,79x |

### random-20m.bin (21 MB)

| implementation | compress MB/s | decompress MB/s | ratio |
|----------------|:-------------:|:---------------:|:-----:|
| femto-fast             |         10120 |       **69527** | 1,00x |
| femto-hc               |          7002 |           66636 | 1,00x |
| femto-java-fast        |          3814 |           55882 | 1,00x |
| femto-java             |          6786 |           56698 | 1,00x |
| yawkat-fast            |               |           57158 | 1,00x |
| yawkat-hc              |            51 |            3700 | 1,00x |

### mixed-20m.bin (21 MB)

| implementation | compress MB/s | decompress MB/s | ratio |
|----------------|:-------------:|:---------------:|:-----:|
| femto-fast             |     **12937** |           49817 | 1,98x |
| femto-hc               |          3917 |       **50117** | 1,97x |
| femto-java-fast        |         10000 |           45599 | 1,97x |
| femto-java             |          3645 |           45992 | 1,97x |
| yawkat-fast            |          3027 |            4538 | 1,94x |
| yawkat-hc              |           117 |            4558 | 1,98x |

<!-- BENCHMARK:END -->

## License

MIT, Copyright 2026 SAP SE and contributors
