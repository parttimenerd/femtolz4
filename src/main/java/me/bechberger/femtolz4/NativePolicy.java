package me.bechberger.femtolz4;

/**
 * Decides per call whether the native library or the Java implementation does the work.
 *
 * <p>Both produce valid, interchangeable LZ4; the choice is only about speed. A JNI call costs about
 * 40-140 ns and the native decoder is not faster than the Java one on every CPU, so the native path is
 * used only where it was measured to win by a clear margin (see the README table). The thresholds are in
 * bytes and can be overridden with system properties (a negative value means "never native", 0 means
 * "always native"):
 * <ul>
 *   <li>{@code femtolz4.native.decodeMinBytes}: fast decompressor, decoded size at least this</li>
 *   <li>{@code femtolz4.native.safeDecodeMinBytes}: block decoder used by the frame reader, compressed
 *       size at least this</li>
 *   <li>{@code femtolz4.native.compressMinBytes}: fast compressor (level 1-2), input size at least this</li>
 *   <li>{@code femtolz4.native.compressChainMinBytes}: compressors of levels 3-9, input size at least this</li>
 *   <li>{@code femtolz4.native.deepChainMaxBytes}: compression levels 8 and 9 (chain depth 128 or
 *       more) use native only up to this input size; beyond it Java is as fast and does not block
 *       garbage collection for the duration of a long call</li>
 * </ul>
 */
final class NativePolicy {
    /** Chain depth from which {@link #deepChainMaxBytes} applies (levels 8 and 9). */
    static final int DEEP_CHAIN = 128;

    private static final boolean X86_64;
    static {
        String arch = System.getProperty("os.arch", "").toLowerCase();
        X86_64 = arch.equals("amd64") || arch.equals("x86_64");
    }

    // Defaults, in bytes (-1 = never native): Linux x86-64 (Zen 2, JDK 21 and 25) and macOS aarch64 (M4 Pro, JDK 25).
    private static volatile int decodeMinBytes;
    private static volatile int safeDecodeMinBytes;
    private static volatile int compressMinBytes;
    private static volatile int compressChainMinBytes;
    private static volatile int deepChainMaxBytes;
    static { force(null); }

    private static int prop(String name, int dflt) {
        return Integer.getInteger("femtolz4.native." + name, dflt);
    }

    private static boolean atLeast(int size, int threshold) {
        return threshold >= 0 && size >= threshold;
    }

    static boolean nativeFastDecode(int originalLen) {
        return NativeLZ4.AVAILABLE && atLeast(originalLen, decodeMinBytes);
    }

    static boolean nativeSafeDecode(int compressedLen) {
        return NativeLZ4.AVAILABLE && atLeast(compressedLen, safeDecodeMinBytes);
    }

    static boolean nativeCompress(int chain, int srcLen) {
        if (!NativeLZ4.AVAILABLE || chain <= 0) return false;
        if (chain == 1) return atLeast(srcLen, compressMinBytes);
        if (!atLeast(srcLen, compressChainMinBytes)) return false;
        return chain < DEEP_CHAIN || srcLen <= deepChainMaxBytes;
    }

    /** Test hook: force every operation native ({@code true}), Java ({@code false}) or restore the defaults ({@code null}). */
    static void force(Boolean nativeEverywhere) {
        if (nativeEverywhere == null) {
            // x86-64: native decodes from 1 KiB (2x faster), compresses from 1 KiB (1.2-1.5x); aarch64: the
            // Java decoder is faster at every size, native compresses levels 3-9 at every size, level 1 from 4 KiB.
            decodeMinBytes        = prop("decodeMinBytes", X86_64 ? 1024 : -1);
            safeDecodeMinBytes    = prop("safeDecodeMinBytes", X86_64 ? 512 : -1);
            compressMinBytes      = prop("compressMinBytes", X86_64 ? 1024 : 4096);
            compressChainMinBytes = prop("compressChainMinBytes", X86_64 ? 1024 : 0);
            deepChainMaxBytes     = prop("deepChainMaxBytes", X86_64 ? 16 * 1024 : Integer.MAX_VALUE);
        } else if (nativeEverywhere) {
            decodeMinBytes = safeDecodeMinBytes = compressMinBytes = compressChainMinBytes = 0;
            deepChainMaxBytes = Integer.MAX_VALUE;
        } else {
            decodeMinBytes = safeDecodeMinBytes = compressMinBytes = compressChainMinBytes = -1;
        }
    }

    private NativePolicy() {}
}
