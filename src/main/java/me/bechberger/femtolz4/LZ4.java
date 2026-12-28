package me.bechberger.femtolz4;

import java.util.Arrays;
import java.util.Objects;

/**
 * Pure-Java LZ4 block compressor and decompressor — dispatch layer only.
 *
 * <p>All implementation lives in {@link LZ4Java}.  This class owns the public
 * API, the native-vs-Java dispatch decision, and the lz4-java-compatible
 * factory interface.  It contains <em>no</em> compression or decompression logic.
 *
 * @see <a href="https://github.com/lz4/lz4/blob/dev/doc/lz4_Block_format.md">LZ4 block format spec</a>
 */
public final class LZ4 {

    static final int WINDOW_SIZE = 1 << 16;

    /** Sentinel for {@link LZ4Java#compressJavaImpl} repeatedSamplesHint: unknown. */
    static final int SAMPLE_COUNT_UNKNOWN = -1;

    /** Minimum src length before paying the cost of {@link #countRepeatedSamples}. */
    static final int X86_NATIVE_CHAIN_SAMPLE_MIN = 4096;

    /** Fastest compression level (lz4mid, chain=1). Matches {@code lz4 -1}. */
    public static final int LEVEL_FAST    = 1;
    /** Default compression level (lz4hc, chain=256). Matches {@code lz4} CLI default. */
    public static final int LEVEL_DEFAULT = 9;
    /**
     * Maximum compression level accepted by {@link #compressor(int)}.
     * Levels 1–9 use hash-chain compression; level 9 is the practical
     * ceiling for LZ4 compression ratio.
     */
    public static final int LEVEL_MAX   = 9;

    /**
     * Compressor handle returned by the factory methods, compatible with the
     * lz4-java {@code LZ4Compressor} API.
     */
    @FunctionalInterface
    public interface Compressor {
        int compress(byte[] src, int srcOff, int srcLen,
                     byte[] dst, int dstOff, int maxDestLen);

        default int maxCompressedLength(int srcLen) {
            return LZ4.maxCompressedLength(srcLen);
        }
    }

    /**
     * Decompressor handle returned by the factory methods, compatible with the
     * lz4-java {@code LZ4FastDecompressor} API.
     */
    @FunctionalInterface
    public interface Decompressor {
        /**
         * Restores exactly {@code originalLen} bytes into {@code dst[dstOff..)}, reading the block from
         * {@code src[srcOff..)}. Bytes after the block are ignored.
         *
         * @return the number of compressed bytes consumed (the offset of whatever follows the block)
         * @throws LZ4Exception if the data is malformed or ends before {@code originalLen} bytes were produced
         * @throws IndexOutOfBoundsException if an offset or length is outside its array
         */
        int decompress(byte[] src, int srcOff,
                       byte[] dst, int dstOff, int originalLen);
    }


    /** Returns a fast (chain=1) compressor. Equivalent to lz4-java's {@code fastCompressor()}. */
    public static Compressor compress() {
        return compressor(LEVEL_FAST);
    }

    /** Returns a high-compression (chain=256) compressor. Equivalent to lz4-java's {@code highCompressor()}. */
    public static Compressor compressHigh() {
        return compressor(LEVEL_DEFAULT);
    }

    /**
     * Returns a high-compression compressor at the given level.
     *
     * @param level chain depth from 1 to 256
     * @deprecated Use {@link #compressor(int)}.
     */
    @Deprecated
    public static Compressor compressHigh(int level) {
        int maxChain = Math.max(1, Math.min(256, level));
        return compressorJavaForChain(maxChain);
    }

    /**
     * Returns a compressor at the given level using the same level→chain mapping as
     * the reference {@code lz4} CLI:
     * <ul>
     *   <li>Level 1–2: fast (chain=1)</li>
     *   <li>Level 3: chain=4</li>
     *   <li>Level 4: chain=8</li>
     *   <li>Level 5: chain=16</li>
     *   <li>Level 6: chain=32</li>
     *   <li>Level 7: chain=64</li>
     *   <li>Level 8: chain=128</li>
     *   <li>Level 9: chain=256 (maximum; {@link #LEVEL_MAX})</li>
     * </ul>
     *
     * <p>The returned instance is an {@link LZ4Java} (or a native wrapper when
     * native is available). Reusing the same instance across calls avoids
     * re-allocating hash tables.
     *
     * @param level compression level from {@value #LEVEL_FAST} to {@value #LEVEL_MAX};
     *              values outside this range are clamped
     */
    public static Compressor compressor(int level) {
        int chain = levelToChain(level);
        if (NativeLZ4.AVAILABLE && chain > 0) {
            Compressor direct = (src, srcOff, srcLen, dst, dstOff, maxDestLen) -> {
                if (srcLen == 0) {
                    dst[dstOff] = 0; // standard empty block: a single zero token
                    return 1;
                }
                int repeatedSamples = (srcLen >= X86_NATIVE_CHAIN_SAMPLE_MIN)
                    ? LZ4Java.countRepeatedSamples(src, srcOff, srcLen) : 0;
                boolean useJava = !NativePolicy.nativeCompress(chain, srcLen)
                    || (chain == 1 && repeatedSamples >= 2 && repeatedSamples < 6);
                if (!useJava) {
                    int n = NativeLZ4.compress(src, srcOff, srcLen, dst, dstOff, maxDestLen, chain);
                    if (n > 0) return n;
                }
                return new LZ4Java(chain).compressJavaImpl(
                        src, srcOff, srcLen, dst, dstOff, chain, repeatedSamples);
            };
            return (src, srcOff, srcLen, dst, dstOff, maxDestLen) ->
                    compressWithLimit(src, srcOff, srcLen, dst, dstOff, maxDestLen, direct);
        }
        return compressorJavaForChain(chain);
    }

    /**
     * Like {@link #compressor(int)} but always uses the pure-Java path.
     *
     * @param level compression level from {@value #LEVEL_FAST} to {@value #LEVEL_MAX};
     *              values outside this range are clamped
     */
    public static Compressor compressorJava(int level) {
        int chain = levelToChain(level);
        return compressorJavaForChain(chain);
    }

    private static LZ4Java compressorJavaForChain(int chain) {
        return new LZ4Java(chain);
    }

    static int compressWithLimit(byte[] src, int srcOff, int srcLen,
                                 byte[] dst, int dstOff, int maxDestLen,
                                 Compressor direct) {
        Objects.requireNonNull(src, "src");
        Objects.requireNonNull(dst, "dst");
        Objects.checkFromIndexSize(srcOff, srcLen, src.length);
        Objects.checkFromIndexSize(dstOff, maxDestLen, dst.length);
        // The block-format worst case (what lz4-java's maxCompressedLength reports): a buffer of this
        // size is enough for the encoders, so a caller sized by lz4-java's formula needs no copy.
        if (maxDestLen >= (long) srcLen + srcLen / 255 + 16) {
            return direct.compress(src, srcOff, srcLen, dst, dstOff, maxDestLen);
        }
        byte[] tmp = new byte[maxCompressedLength(srcLen)];
        int n = direct.compress(src, srcOff, srcLen, tmp, 0, tmp.length);
        if (n > maxDestLen) throw new LZ4Exception("maxDestLen is too small");
        System.arraycopy(tmp, 0, dst, dstOff, n);
        return n;
    }

    private static int levelToChain(int level) {
        level = Math.max(LEVEL_FAST, Math.min(LEVEL_MAX, level));
        return switch (level) {
            case 1, 2 -> 1;
            case 3    -> 4;
            case 4    -> 8;
            case 5    -> 16;
            case 6    -> 32;
            case 7    -> 64;
            case 8    -> 128;
            default   -> 256; // 9
        };
    }

    /** Returns a fast decompressor. Equivalent to lz4-java's {@code fastDecompressor()}. */
    public static Decompressor decompress() {
        return LZ4::decompressFast;
    }

    /**
     * Fast-decompressor semantics: restores exactly {@code originalLen} bytes, ignores trailing source
     * bytes and returns the number of compressed bytes consumed. Native when loaded, else (and on any
     * native error, which then reports the precise failure) the Java decoder.
     */
    static int decompressFast(byte[] src, int srcOff, byte[] dst, int dstOff, int originalLen) {
        Objects.requireNonNull(src, "src");
        Objects.requireNonNull(dst, "dst");
        Objects.checkFromIndexSize(dstOff, originalLen, dst.length);
        if (srcOff < 0 || srcOff > src.length) {
            throw new IndexOutOfBoundsException("srcOff " + srcOff + " out of bounds for length " + src.length);
        }
        int srcLen = src.length - srcOff;
        if (srcLen == 0) throw new LZ4Exception("empty compressed input");
        if (NativePolicy.nativeFastDecode(originalLen)) {
            int n = NativeLZ4.decompressFast(src, srcOff, srcLen, dst, dstOff, originalLen);
            if (n >= 0) return n;
        }
        return LZ4Java.decompressJavaImpl(src, srcOff, srcLen, dst, dstOff, originalLen, dstOff, true);
    }

    /** Returns a decompressor. */
    public static Decompressor decompressor() {
        return decompress();
    }

    /** Returns a fast (chain=1) compressor that always uses the pure-Java path. */
    public static Compressor compressJava() {
        return new LZ4Java(1);
    }

    /** Returns a high-compression (chain=256) compressor that always uses the pure-Java path. */
    public static Compressor compressHighJava() {
        return new LZ4Java(256);
    }

    /**
     * Returns a high-compression compressor at the given level that always uses the pure-Java path.
     *
     * @param level chain depth from 1 to 256
     * @deprecated Use {@link #compressorJava(int)}.
     */
    @Deprecated
    public static Compressor compressHighJava(int level) {
        int maxChain = Math.max(1, Math.min(256, level));
        return new LZ4Java(maxChain);
    }

    /** Returns a decompressor that always uses the pure-Java path. */
    public static Decompressor decompressJava() {
        return (src, srcOff, dst, dstOff, originalLen) ->
                LZ4Java.decompressJavaImpl(src, srcOff, src.length - srcOff,
                        dst, dstOff, originalLen, dstOff, true);
    }

    /** Worst-case output size for {@code srcLen} uncompressed bytes. */
    public static int maxCompressedLength(int srcLen) {
        if (srcLen < 0) throw new IllegalArgumentException("length must be >= 0, got " + srcLen);
        long bound = (long) srcLen + 16 + (srcLen / 255) + 1;
        if (bound > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("length too large for a compressed block bound: " + srcLen);
        }
        return (int) bound;
    }


    /** True when the native library was loaded successfully. */
    public static boolean isNativeAvailable() { return NativeLZ4.AVAILABLE; }

    /**
     * Count how many of 8 evenly-spaced 4-byte windows have the same value as
     * the window 4 positions earlier (offset-4 repeat pattern).
     *
     * @return number of repeated-pattern probes in [0, 8]
     */
    static int countRepeatedSamples(byte[] src, int srcOff, int srcLen) {
        return LZ4Java.countRepeatedSamples(src, srcOff, srcLen);
    }

    /**
     * Compress {@code srcLen} bytes from {@code src[srcOff..]} into {@code dst[dstOff..]}.
     *
     * @param maxChain hash-chain depth: 0 = 2-way fast, 1 = fastest, 2+ = hash-chain with lazy
     * @return number of bytes written into dst
     */
    public static int compress(byte[] src, int srcOff, int srcLen,
                               byte[] dst, int dstOff, int maxChain) {
        return compressWithLimit(src, srcOff, srcLen, dst, dstOff, dst == null ? 0 : dst.length - dstOff,
                (s, so, sl, d, doff, ignored) -> compressDirect(s, so, sl, d, doff, maxChain));
    }

    private static int compressDirect(byte[] src, int srcOff, int srcLen,
                                      byte[] dst, int dstOff, int maxChain) {
        if (srcLen == 0) {
            dst[dstOff] = 0; // standard empty block: a single zero token
            return 1;
        }
        if (NativeLZ4.AVAILABLE && maxChain > 0) {
            int repeatedSamples = (srcLen >= X86_NATIVE_CHAIN_SAMPLE_MIN)
                ? LZ4Java.countRepeatedSamples(src, srcOff, srcLen) : 0;
            boolean useJava = !NativePolicy.nativeCompress(maxChain, srcLen)
                || (maxChain == 1 && repeatedSamples >= 2 && repeatedSamples < 6);
            if (!useJava) {
                int n = NativeLZ4.compress(src, srcOff, srcLen, dst, dstOff, dst.length - dstOff, maxChain);
                if (n > 0) return n;
            }
        }
        return new LZ4Java(maxChain).compressJavaImpl(
                src, srcOff, srcLen, dst, dstOff, maxChain, SAMPLE_COUNT_UNKNOWN);
    }

    /** Convenience: fast compress, returns a trimmed copy. */
    public static byte[] compress(byte[] src) {
        return compress(src, 1);
    }

    /** Convenience: high-ratio compress, returns a trimmed copy. */
    public static byte[] compressHigh(byte[] src) {
        return compress(src, 256);
    }

    /** Convenience: allocates an output buffer and returns a trimmed copy. */
    public static byte[] compress(byte[] src, int maxChain) {
        int maxLen = maxCompressedLength(src.length);
        byte[] dst = new byte[maxLen];
        int len = compress(src, 0, src.length, dst, 0, maxChain);
        return Arrays.copyOf(dst, len);
    }

    /** Pure-Java compress, bypassing the native path. For benchmarking. */
    static byte[] compressJava(byte[] src, int maxChain) {
        int maxLen = maxCompressedLength(src.length);
        byte[] dst = new byte[maxLen];
        int len = new LZ4Java(maxChain).compressJavaImpl(src, 0, src.length, dst, 0, maxChain,
                                                          SAMPLE_COUNT_UNKNOWN);
        return Arrays.copyOf(dst, len);
    }

    /** Pure-Java compress at chain=1, bypassing the native path. */
    static byte[] compressJava(byte[] src) {
        return compressJava(src, 1);
    }

    /** Pure-Java compress with offsets — no allocation. */
    static int compressJava(byte[] src, int srcOff, int srcLen,
                            byte[] dst, int dstOff, int maxChain) {
        return LZ4Java.compressJava(src, srcOff, srcLen, dst, dstOff, maxChain);
    }


    /**
     * Decompress an LZ4 block from {@code src[srcOff..srcOff+srcLen)} into
     * {@code dst[dstOff..dstOff+dstLen)}.
     *
     * @return number of bytes written into dst
     * @throws LZ4Exception on malformed input
     */
    public static int decompress(byte[] src, int srcOff, int srcLen,
                                 byte[] dst, int dstOff, int dstLen) {
        Objects.requireNonNull(src, "src");
        Objects.requireNonNull(dst, "dst");
        Objects.checkFromIndexSize(srcOff, srcLen, src.length);
        Objects.checkFromIndexSize(dstOff, dstLen, dst.length);
        if (srcLen == 0) throw new LZ4Exception("empty compressed input");
        if (NativePolicy.nativeSafeDecode(srcLen)) {
            int n = NativeLZ4.decompress(src, srcOff, srcLen, dst, dstOff, dstLen);
            if (n >= 0) return n;
        }
        return LZ4Java.decompressJavaImpl(src, srcOff, srcLen, dst, dstOff, dstLen, dstOff);
    }

    /** Convenience: decompresses into a freshly allocated buffer of {@code decompressedSize}. */
    public static byte[] decompress(byte[] src, int decompressedSize) {
        byte[] dst = new byte[decompressedSize];
        int n = decompress(src, 0, src.length, dst, 0, decompressedSize);
        return n == decompressedSize ? dst : Arrays.copyOf(dst, n);
    }

    /** Pure-Java decompress, bypassing the native path. */
    static byte[] decompressJava(byte[] src, int decompressedSize) {
        return LZ4Java.decompressJava(src, decompressedSize);
    }

    static int decompressJavaWithMatchLowerBound(byte[] src, int srcOff, int srcLen,
                                                 byte[] dst, int dstOff, int dstLen,
                                                 int matchLowerBound) {
        return LZ4Java.decompressJavaImpl(src, srcOff, srcLen, dst, dstOff, dstLen, matchLowerBound);
    }

    private LZ4() {}
}
