/*
 * JNI bindings for femtolz4.
 *
 * Compress uses per-call scratch state so native allocations cannot outlive
 * short-lived worker threads. Decompress is a C port of LZ4.java's method.
 */

/* Pull in the minimal lz4 implementation directly. */
#include "lz4_src.c"

#include <jni.h>
#include <stdint.h>
#include <string.h>

#define D_MIN_MATCH 4

/*
 * Compile femto_decompress as AVX2 on x86-64 so the compiler never emits
 * vzeroupper when transitioning between the inline YMM copies below and the
 * surrounding scalar control flow.
 */
#if defined(__x86_64__) || defined(_M_X64)
#define FEMTO_AVX2 __attribute__((target("avx2")))
#else
#define FEMTO_AVX2
#endif
/*
 * fast == 0: block decoder, the whole source is the block; returns the number of bytes produced.
 * fast == 1: fast-decompressor semantics (lz4-java's fastDecompressor): stop as soon as dst_len
 *            bytes are restored, ignore trailing source bytes, return the number of compressed
 *            bytes consumed; -10 if the source ends before dst_len bytes were produced.
 * Specialised by the always_inline wrappers below, so the block decoder is unchanged.
 */
FEMTO_AVX2 __attribute__((always_inline)) static inline
int femto_decompress_ex(const uint8_t *src, int src_off, int src_len,
                        uint8_t *dst,       int dst_off, int dst_len, const int fast)
{
    int ip      = src_off;
    int src_end = src_off + src_len;
    int op      = dst_off;
    int dst_end = dst_off + dst_len;

    while (ip < src_end) {
        int token   = src[ip++];
        /* int64_t accumulators: a crafted/truncated block with many 0xFF
           continuation bytes must not be able to overflow a 32-bit length
           into a negative value and slip past the bounds checks below. */
        int64_t lit_len = token >> 4;
        int mex     = token & 0xF;
        int b;

        if (__builtin_expect(lit_len == 15, 0)) {
            do {
                if (ip >= src_end) return -1;
                b = src[ip++];
                lit_len += b;
            } while (b == 255);
        }
        if ((int64_t)op + lit_len > (int64_t)dst_end) return -2;
        if ((int64_t)ip + lit_len > (int64_t)src_end) return -3;
        /* __builtin_memcpy cascade: compiler emits inline YMM stores throughout,
           no vzeroupper+PLT call.  Literal runs > 128 bytes are rare in typical
           heap data, so the final memcpy is not on the hot path. */
        if (lit_len <= 16) {
            __builtin_memcpy(dst + op, src + ip, (size_t)lit_len);
        } else if (lit_len <= 32) {
            __builtin_memcpy(dst + op,      src + ip,      16);
            __builtin_memcpy(dst + op + 16, src + ip + 16, (size_t)lit_len - 16);
        } else if (lit_len <= 64) {
            __builtin_memcpy(dst + op,      src + ip,      32);
            __builtin_memcpy(dst + op + 32, src + ip + 32, (size_t)lit_len - 32);
        } else if (lit_len <= 128) {
            __builtin_memcpy(dst + op,      src + ip,       64);
            __builtin_memcpy(dst + op + 64, src + ip + 64, (size_t)lit_len - 64);
        } else {
            memcpy(dst + op, src + ip, (size_t)lit_len);
        }
        ip += (int)lit_len;
        op += (int)lit_len;

        if (fast && op == dst_end) return ip - src_off;
        if (ip >= src_end) break; /* last sequence has no match */

        if (ip + 2 > src_end) return -4;
        int offset = (int)src[ip] | ((int)src[ip + 1] << 8);
        ip += 2;
        if (offset == 0) return -5;

        int64_t match_len = D_MIN_MATCH + mex;
        if (__builtin_expect(mex == 15, 0)) {
            do {
                if (ip >= src_end) return -6;
                b = src[ip++];
                match_len += b;
            } while (b == 255);
        }

        int ms = op - offset;
        if (ms < dst_off)                          return -7;
        if ((int64_t)op + match_len > (int64_t)dst_end) return -8;
        if (offset >= match_len) {
            /* No overlap: inline YMM copies up to 128 bytes; larger fall back
               to memcpy (still within the avx2 target, so no vzeroupper). */
            if (match_len <= 16) {
                __builtin_memcpy(dst + op, dst + ms, (size_t)match_len);
            } else if (match_len <= 32) {
                __builtin_memcpy(dst + op,      dst + ms,      16);
                __builtin_memcpy(dst + op + 16, dst + ms + 16, (size_t)match_len - 16);
            } else if (match_len <= 64) {
                __builtin_memcpy(dst + op,      dst + ms,      32);
                __builtin_memcpy(dst + op + 32, dst + ms + 32, (size_t)match_len - 32);
            } else if (match_len <= 128) {
                __builtin_memcpy(dst + op,      dst + ms,       64);
                __builtin_memcpy(dst + op + 64, dst + ms + 64, (size_t)match_len - 64);
            } else {
                memcpy(dst + op, dst + ms, (size_t)match_len);
            }
        } else if (offset == 1) {
            /* Run of one repeated byte: fill is fastest. */
            memset(dst + op, dst[ms], (size_t)match_len);
        } else if (offset >= 8) {
            /* Partial overlap but stride >= 8: lockstep copy stays ahead of reads. */
            const uint8_t *s = dst + ms;
            uint8_t *d = dst + op;
            int64_t rem = match_len;
            while (rem >= 8) { __builtin_memcpy(d, s, 8); d += 8; s += 8; rem -= 8; }
            while (rem > 0) { *d++ = *s++; rem--; }
        } else {
            /* Overlapping match (2 <= offset <= 7): prime an 8-byte tile by doubling,
               then blast forward in 8-byte strides reading from d+c-period. */
            uint8_t *d  = dst + op;
            int64_t rem = match_len;
            int64_t c   = 0;

            __builtin_memcpy(d, dst + ms, (size_t)offset);
            c = offset;

            while (c < 8 && c + c <= rem) {
                __builtin_memcpy(d + c, d, (size_t)c);
                c += c;
            }

            int64_t period = c;
            while (c + 8 <= rem) {
                __builtin_memcpy(d + c, d + c - period, 8);
                c += 8;
            }

            if (c < rem)
                __builtin_memcpy(d + c, d + c - period, (size_t)(rem - c));
        }
        op += (int)match_len;
        if (fast && op == dst_end) return ip - src_off;
        if (ip >= src_end) return -9; /* a match cannot be the final sequence */
    }
    if (fast) return -10; /* source ended before dst_len bytes were restored */
    return op - dst_off;
}

FEMTO_AVX2 static int femto_decompress(const uint8_t *src, int src_off, int src_len,
                                       uint8_t *dst,       int dst_off, int dst_len)
{
    return femto_decompress_ex(src, src_off, src_len, dst, dst_off, dst_len, 0);
}

FEMTO_AVX2 static int femto_decompress_fast(const uint8_t *src, int src_off, int src_len,
                                            uint8_t *dst,       int dst_off, int dst_len)
{
    return femto_decompress_ex(src, src_off, src_len, dst, dst_off, dst_len, 1);
}

/*
 * JNI_OnLoad: verify that the CPU supports every SIMD/ISA feature compiled in.
 * Returns JNI_ERR if a required feature is absent — System.load() will then
 * throw UnsatisfiedLinkError, and NativeLZ4.AVAILABLE stays false so the
 * Java fallback is used instead of crashing with SIGILL.
 *
 * On x86-64 (amd64) we require: SSE2, AVX2.
 * Note: FMA/BMI1/BMI2/POPCNT are NOT required — neither the compressor nor the
 * decompressor uses floating-point FMA, bit-manipulation, or population-count
 * instructions. Requiring them would unnecessarily reject CPUs that have AVX2.
 */
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved)
{
    (void)vm; (void)reserved;

#if defined(__x86_64__) || defined(_M_X64) || defined(__i386__) || defined(_M_IX86)
    unsigned int eax, ebx, ecx, edx;

    /* ── Leaf 1: SSE2, XSAVE (needed for OS AVX state management) ── */
    __asm__ volatile("cpuid" : "=a"(eax),"=b"(ebx),"=c"(ecx),"=d"(edx)
                             : "a"(1), "c"(0));
    if (!(edx & (1u << 26))) return JNI_ERR;  /* SSE2 (EDX bit 26) */
    if (!(ecx & (1u << 27))) return JNI_ERR;  /* XSAVE/XRESTORE (ECX bit 27) — needed for AVX2 */

    /* ── OS must have enabled YMM state (XCR0 bits 2:1) ── */
    unsigned int xcr0_lo;
    __asm__ volatile("xgetbv" : "=a"(xcr0_lo) : "c"(0) : "edx");
    if ((xcr0_lo & 0x6u) != 0x6u) return JNI_ERR;

    /* ── Leaf 7 sub-leaf 0: AVX2 ── */
    __asm__ volatile("cpuid" : "=a"(eax),"=b"(ebx),"=c"(ecx),"=d"(edx)
                             : "a"(7), "c"(0));
    if (!(ebx & (1u <<  5))) return JNI_ERR;  /* AVX2 (EBX bit 5) */

    (void)eax; (void)ecx; (void)edx;
#endif
    return JNI_VERSION_1_6;
}

JNIEXPORT jint JNICALL
Java_me_bechberger_femtolz4_NativeLZ4_compress(JNIEnv *env, jclass cls,
    jbyteArray jSrc, jint src_off, jint src_len,
    jbyteArray jDst, jint dst_off, jint dst_len,
    jint max_chain)
{
    (void)cls;
    jbyte *src = (*env)->GetPrimitiveArrayCritical(env, jSrc, NULL);
    if (!src) return 0;
    jbyte *dst = (*env)->GetPrimitiveArrayCritical(env, jDst, NULL);
    if (!dst) {
        (*env)->ReleasePrimitiveArrayCritical(env, jSrc, src, JNI_ABORT);
        return 0;
    }
    /* Owned per-call state cannot survive a dead worker thread. The chain=1 table lives on the
       stack (32 KB; lz4__compress_dispatch resets it on every call, so it is not reset here again);
       the chain>=2 stream is malloc'ed per call. */
    uint64_t      htab_buf[LZ4_HASH_SIZE_FAST];
    uint64_t     *htab = max_chain == 1 ? htab_buf : NULL;
    lz4_stream_t *s    = max_chain == 1 ? NULL : (lz4_stream_t *)malloc(sizeof(lz4_stream_t));
    if (max_chain != 1 && !s) {
        (*env)->ReleasePrimitiveArrayCritical(env, jDst, dst, 0);
        (*env)->ReleasePrimitiveArrayCritical(env, jSrc, src, JNI_ABORT);
        return 0;
    }
    int result = lz4__compress_dispatch(s,
                     (const uint8_t *)(src + src_off),
                     (uint8_t *)(dst + dst_off),
                     src_len, max_chain, htab);
    free(s);
    (*env)->ReleasePrimitiveArrayCritical(env, jDst, dst, 0);
    (*env)->ReleasePrimitiveArrayCritical(env, jSrc, src, JNI_ABORT);
    return result;
}

JNIEXPORT jint JNICALL
Java_me_bechberger_femtolz4_NativeLZ4_decompress(JNIEnv *env, jclass cls,
    jbyteArray jSrc, jint src_off, jint src_len,
    jbyteArray jDst, jint dst_off, jint dst_len)
{
    (void)cls;
    jbyte *src = (*env)->GetPrimitiveArrayCritical(env, jSrc, NULL);
    if (!src) return -1;
    jbyte *dst = (*env)->GetPrimitiveArrayCritical(env, jDst, NULL);
    if (!dst) {
        (*env)->ReleasePrimitiveArrayCritical(env, jSrc, src, JNI_ABORT);
        return -1;
    }
    int result = femto_decompress((const uint8_t *)src, src_off, src_len,
                                  (uint8_t *)dst,       dst_off, dst_len);
    (*env)->ReleasePrimitiveArrayCritical(env, jDst, dst, 0);
    (*env)->ReleasePrimitiveArrayCritical(env, jSrc, src, JNI_ABORT);
    return result;
}

/* Fast-decompressor semantics: returns the compressed bytes consumed, or negative on error. */
JNIEXPORT jint JNICALL
Java_me_bechberger_femtolz4_NativeLZ4_decompressFast(JNIEnv *env, jclass cls,
    jbyteArray jSrc, jint src_off, jint src_len,
    jbyteArray jDst, jint dst_off, jint dst_len)
{
    (void)cls;
    jbyte *src = (*env)->GetPrimitiveArrayCritical(env, jSrc, NULL);
    if (!src) return -1;
    jbyte *dst = (*env)->GetPrimitiveArrayCritical(env, jDst, NULL);
    if (!dst) {
        (*env)->ReleasePrimitiveArrayCritical(env, jSrc, src, JNI_ABORT);
        return -1;
    }
    int result = femto_decompress_fast((const uint8_t *)src, src_off, src_len,
                                       (uint8_t *)dst,       dst_off, dst_len);
    (*env)->ReleasePrimitiveArrayCritical(env, jDst, dst, 0);
    (*env)->ReleasePrimitiveArrayCritical(env, jSrc, src, JNI_ABORT);
    return result;
}
