# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.3.0] - 2026-12-28

### Breaking changes
Source and binary compatibility: **none broken**. A `javap` comparison of all public and protected members of `LZ4`, `LZ4.Compressor`, `LZ4.Decompressor`, `LZ4Java`, `LZ4FrameInputStream`, `LZ4FrameOutputStream`, `LZ4Exception`, `XXHash32` and `Main` against 0.2.1 shows no added, removed or changed signature, no changed `throws` clause and no new checked exception; the output is identical. There is no `module-info`.

Behavioural breaks, with what to do:
- The fast decompressors return the compressed bytes consumed, not `originalLen`: use `originalLen` where you used the return value as the output size.
- Empty input compresses to the one-byte block `{0x00}` instead of zero bytes, and a zero-length compressed input is rejected with `LZ4Exception`: store or special-case empty data accordingly. Compressed bytes of non-empty data may also differ from 0.2.1 (they stay valid LZ4).
- Input that 0.2.1 accepted is now rejected with `LZ4Exception`: a block ending right after a match, an underfilled fast-decompressor output, a frame that ends before its end mark or in a partial magic number, a frame whose declared content size does not match, reserved bits set in the frame descriptor. Re-encode such data with a conforming encoder.
- Invalid arguments (null arrays, negative or out-of-range offsets and lengths) throw `NullPointerException`/`IndexOutOfBoundsException` up front (before: undefined behaviour in the native path or an `ArrayIndexOutOfBoundsException` after partial work); a too-small `maxDestLen` throws `LZ4Exception`; `LZ4.maxCompressedLength` throws `IllegalArgumentException` for negative or too large lengths. Catch `RuntimeException` as before, or pass valid arguments.
- `LZ4FrameInputStream` reads after `close()` throw `IOException` and `LZ4FrameOutputStream`'s constructors reject null arguments immediately.
- CLI: refuses an output that is the same file as the input, prints `error: ...` and exits with status 1 on any I/O or format error, and writes the output through a temporary file; scripts that relied on a stack trace or on a partially written output must adapt.
- `-Dnative.skip=true` now also stops an already packaged native library from loading.

### Added
- CI builds the native library per platform, uploads it as an artifact and the packaging job downloads both libraries, builds the JAR and checks that `native/linux-amd64/libfemtolz4.so` and `native/darwin-aarch64/libfemtolz4.dylib` are inside it.
- `build_native.py` finds the JDK headers through `/usr/libexec/java_home` on macOS when `JAVA_HOME` is not set, and stops with an explanation instead of trying a download that does not exist for the target.

### Changed
- **The fast decompressors now return the number of compressed bytes consumed**, like lz4-java's `LZ4FastDecompressor`, instead of `originalLen` (`LZ4.decompress()`, `LZ4.decompressor()`, `LZ4.decompressJava()`, `LZ4Java.fastDecompressor()` and `LZ4Java#decompress(src, srcOff, dst, dstOff, originalLen)`). They stop as soon as `originalLen` bytes are restored, ignore any trailing source bytes and throw `LZ4Exception` if the source ends before `originalLen` bytes were produced (an underfilled output used to be returned with stale bytes). `LZ4.decompress()` uses the native decoder when the native library is loaded and the Java decoder otherwise. Migration: code that used the return value as the output size must use `originalLen`; the return value is now the offset of the next block.
- **An empty input compresses to the standard one-byte block `{0x00}`** (it used to produce no bytes), and an empty compressed input is rejected with `LZ4Exception` instead of decoding to nothing. Migration: store the one-byte block for empty data, or special-case empty data before calling `decompress`.
- **A compressed block that ends right after a match is rejected as malformed**, in the Java and the native decoder: the block format requires the last sequence to consist of literals only. Blocks from conforming encoders are unaffected.
- **Invalid arguments fail up front with standard exceptions, before any native call**: `NullPointerException` for null arrays and `IndexOutOfBoundsException` for negative or out-of-range offsets and lengths (including `offset + length` overflowing `int`), in the compressors, decompressors, `XXHash32.hash`, the stream `read`/`write` methods and the Java-only helpers (`LZ4Java.compressJava`, `LZ4Java.decompressJavaWithMatchLowerBound`). `LZ4.maxCompressedLength` throws `IllegalArgumentException` for a negative length and for lengths whose bound does not fit an `int`. A `maxDestLen` smaller than the compressed output throws `LZ4Exception` and leaves the destination untouched; a destination of `n + n/255 + 16` bytes (the size lz4-java reports) is enough to compress directly.
- **Compressors are safe to share between threads and do not serialize**: a compressor instance (`LZ4Java`, and every handle from `LZ4.compressor(level)` / `LZ4.compressorJava(level)`) keeps no per-call state and takes no lock. The pure-Java hash tables come from a small pool that a compress call borrows from and returns to in `finally`: it keeps at most a few dozen idle table sets per table family (soft-referenced, so they are given back under memory pressure), nothing is tied to a thread (threads that end leave nothing behind, virtual threads are not pinned) and a nested or concurrent call simply borrows another set. Sixteen threads on one shared instance now reach the throughput of sixteen separate instances; 0.2.1 shared the tables and could corrupt output. Decompressors are stateless. The native path uses per-call native memory only.
- **Frame streams allocate lazily and release on close**: `LZ4FrameInputStream` and `LZ4FrameOutputStream` allocate their block buffers on first use and drop them in `close()`, and `LZ4Java` allocates its hash tables on the first non-trivial compression, so an open but idle stream or handle is cheap.
- **`LZ4FrameInputStream` is strict about truncation and metadata**: end of input inside a frame (before the end mark, inside a block or after a partial magic number following a complete frame) throws `LZ4Exception` instead of looking like a clean end of stream; a declared content size must match the decoded length; reserved bits in the frame descriptor are rejected; `read(byte[], int, int)` validates its arguments before the zero-length and end-of-stream shortcuts; `read`, `read(byte[], int, int)` and `skip` after `close()` throw `IOException`, `available()` returns 0 and `close()` may be repeated. A clean end between two frames still returns -1, but is no longer latched, so a stream over a growing file picks up frames appended later. A stream that contains only skippable frames reads as empty.
- **`LZ4FrameOutputStream` validates early and cleans up**: the constructors reject a null stream or compressor, `write(byte[], int, int)` checks its arguments before writing the frame header, and the header counts as written only after all of its bytes went out, so a failed first write can be retried. The header and every block size are written with one `write` call each instead of one call per byte. `close()` always closes the underlying stream, also when flushing fails (the second failure is added as suppressed) and releases its buffers.
- **CLI**: `compress` and `decompress` refuse an output that is the same file as the input (same path, relative path, symlink or hard link) and exit with status 1; I/O errors, unreadable files and malformed input print `error: ...` and exit with status 1 instead of a stack trace; output is written to a hidden temporary file next to the target and moved into place on success, so a failed run neither destroys an existing output file nor leaves a partial one (an existing file in a directory that cannot be written to is still overwritten in place); an input that is not an LZ4 file no longer leaks its file descriptor.
- **Native or Java is chosen per call from measured size thresholds** (they differ between Linux x86-64 and macOS aarch64, see the README table): small inputs run in Java because a JNI call costs more than the work, the native decoder is used only where it was measured to win (always Java on aarch64), and compression levels 8-9 on x86-64 use native only up to 16 KiB. The thresholds can be overridden with `femtolz4.native.*` system properties. Output stays valid LZ4 whichever path runs, but the bytes of a compressed block can differ from the previous release for inputs that now take the other path.
- `-Dnative.skip=true` now also prevents loading a native library that is already packaged as a resource, so it reliably selects the pure-Java path.
- README: default block size (4 MiB), implemented level range, supported native platforms and the native-access flags for JDK 24+ now match the code; the thread-safety, exception and CLI behaviour above is documented.

### Fixed
- Decoding: valid frames that mix raw and compressed blocks no longer fail (the compressed-block buffer was reused as the output buffer); a zero-progress read from the underlying stream no longer makes the frame reader spin.
- Encoding: the native chain encoder obeys the end-of-block rules (last match must start 12 bytes before the end, last 5 bytes are literals), so its output is accepted by strict decoders; blocks up to 12 bytes are written as literals without touching a hash table; the native compressor no longer keeps per-thread malloc'ed tables alive after a worker thread ends and no longer clears its table twice per call.
- Frame writer: `flush()`-heavy use no longer costs one `write` call per header byte; the previous per-block `write(int)` calls were also not atomic on unbuffered streams.
- Build: macOS builds find the JDK headers without `JAVA_HOME`; the benchmark scripts and tests locate the JAR and the lz4-java version from the build instead of a hard-coded version number.

## [0.2.1] - 2026-08-25

### Added
- `LZ4FrameInputStream(InputStream, boolean readSingleFrame)` — when `true`, stops after the first non-skippable frame end mark without reading further bytes from the underlying stream; mirrors lz4-java's `readSingleFrame` parameter

## [0.2.0] - 2026-08-25

### Added
- `LZ4.compressor(int level)` — new preferred factory method with lz4 CLI-compatible level mapping (levels 1–9, where 1=fast and 9=best ratio)
- `LZ4.compressorJava(int level)` — pure-Java equivalent of `compressor(level)`
- `LZ4.LEVEL_FAST` (1), `LZ4.LEVEL_DEFAULT` (9), `LZ4.LEVEL_MAX` (9) constants
- `LZ4Java` now implements both `LZ4.Compressor` and `LZ4.Decompressor`; instances are reusable across calls, avoiding hash-table reallocation

### Changed
- `LEVEL_MAX` is 9; levels 10–12 (lz4opt) and 13–14 (whole-block DP) are not implemented — benchmarking showed only 1–2% ratio gain at 3–80× speed cost, not a worthwhile tradeoff
- `LZ4FrameOutputStream` deprecated constants (`MIN_LEVEL`, `MAX_LEVEL`, `LEVEL_FAST`, `LEVEL_NORMAL`) removed; use `LZ4.LEVEL_FAST` / `LZ4.LEVEL_MAX` instead

### Fixed
- `LZ4FrameInputStream`: clean EOF after a single frame no longer throws `LZ4Exception`; single-frame streams now decode correctly
- `LZ4FrameOutputStream.flush()`: now materializes any buffered partial block to the underlying stream, allowing callers to observe on-disk progress mid-stream

### Deprecated
- `LZ4.compressHigh(int level)` — use `LZ4.compressor(int level)`
- `LZ4.compressHighJava(int level)` — use `LZ4.compressorJava(int level)`
- `LZ4Java.highCompressor(int level)` — use `LZ4.compressor(int level)`

## [0.1.0] - 2026-08-24

### Added
- Initial release of the project
