#include "bridge_pixels.h"

#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__SSSE3__)
#include <tmmintrin.h>
#endif

#if defined(__aarch64__) || defined(__SSSE3__)
// 16 像素：恰读 64 字节写 48 字节，无对齐要求
static inline void RgbaToBgr16(const uint8_t *s, uint8_t *dst) {
#if defined(__aarch64__)
    // 输出字节 i 取输入 4*(i/3)+2-i%3，三个查表窗口起点 0/16/32
    constexpr uint8x16_t k0 = {2, 1, 0, 6, 5, 4, 10, 9, 8, 14, 13, 12, 18, 17, 16, 22};
    constexpr uint8x16_t k1 = {5, 4, 10, 9, 8, 14, 13, 12, 18, 17, 16, 22, 21, 20, 26, 25};
    constexpr uint8x16_t k2 = {8, 14, 13, 12, 18, 17, 16, 22, 21, 20, 26, 25, 24, 30, 29, 28};
    const auto a = vld1q_u8(s);
    const auto b = vld1q_u8(s + 16);
    const auto c = vld1q_u8(s + 32);
    const auto d = vld1q_u8(s + 48);
    vst1q_u8(dst, vqtbl2q_u8({a, b}, k0));
    vst1q_u8(dst + 16, vqtbl2q_u8({b, c}, k1));
    vst1q_u8(dst + 32, vqtbl2q_u8({c, d}, k2));
#else
    // 每组去 alpha 剩 12 字节，空位依次放偏移 0/4/8/12，相邻两组一次 PALIGNR 拼满 16 字节
    const auto a = _mm_shuffle_epi8(_mm_loadu_si128(reinterpret_cast<const __m128i *>(s)),
            _mm_setr_epi8(-1, -1, -1, -1, 2, 1, 0, 6, 5, 4, 10, 9, 8, 14, 13, 12));
    const auto b = _mm_shuffle_epi8(_mm_loadu_si128(reinterpret_cast<const __m128i *>(s + 16)),
            _mm_setr_epi8(2, 1, 0, 6, -1, -1, -1, -1, 5, 4, 10, 9, 8, 14, 13, 12));
    const auto c = _mm_shuffle_epi8(_mm_loadu_si128(reinterpret_cast<const __m128i *>(s + 32)),
            _mm_setr_epi8(2, 1, 0, 6, 5, 4, 10, 9, -1, -1, -1, -1, 8, 14, 13, 12));
    const auto d = _mm_shuffle_epi8(_mm_loadu_si128(reinterpret_cast<const __m128i *>(s + 48)),
            _mm_setr_epi8(2, 1, 0, 6, 5, 4, 10, 9, 8, 14, 13, 12, -1, -1, -1, -1));
    _mm_storeu_si128(reinterpret_cast<__m128i *>(dst), _mm_alignr_epi8(b, a, 4));
    _mm_storeu_si128(reinterpret_cast<__m128i *>(dst + 16), _mm_alignr_epi8(c, b, 8));
    _mm_storeu_si128(reinterpret_cast<__m128i *>(dst + 32), _mm_alignr_epi8(d, c, 12));
#endif
}
#endif

void ProcessFrameDataV2(
        const uint8_t *__restrict src,
        uint8_t *__restrict dst_bgr,
        int width,
        int height,
        size_t src_stride) {
    for (int y = 0; y < height; ++y) {
        const uint8_t *s = src + static_cast<size_t>(y) * src_stride;
        uint8_t *d3 = dst_bgr + static_cast<size_t>(y) * width * 3;
        int x = 0;

#if defined(__aarch64__) || defined(__SSSE3__)
        // 每轮两组独立的 16 像素
        for (; x <= width - 32; x += 32) {
            RgbaToBgr16(s, d3);
            RgbaToBgr16(s + 64, d3 + 48);
            s += 128;
            d3 += 96;
        }
        if (x <= width - 16) {
            RgbaToBgr16(s, d3);
            s += 64;
            d3 += 48;
            x += 16;
        }
#endif
#if defined(__aarch64__)
        if (x <= width - 8) {
            x += 8;
            const auto rgba = vld4_u8(s);
            const uint8x8x3_t bgr = {rgba.val[2], rgba.val[1], rgba.val[0]};
            vst3_u8(d3, bgr);
            s += 32;
            d3 += 24;
        }
#endif
        // 余下逐像素
        for (; x < width; ++x) {
            d3[0] = s[2];
            d3[1] = s[1];
            d3[2] = s[0];
            s += 4;
            d3 += 3;
        }
    }
}
