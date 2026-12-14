#include "bridge_pixels.h"
#include "test_main.h"

#include <vector>

namespace {

void CheckFrame(int width, int height, int padding) {
    const size_t stride = static_cast<size_t>(width + padding) * 4;
    // 输入输出不按 16 字节对齐，输出两端放哨兵防越界写
    constexpr size_t srcOffset = 4;
    constexpr size_t dstOffset = 11;
    std::vector<uint8_t> src(srcOffset + (height - 1) * stride + width * 4, 0xee);
    std::vector<uint8_t> dst(dstOffset + width * height * 3 + 32, 0xcd);
    auto expected = dst;
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            auto *rgba = src.data() + srcOffset + y * stride + x * 4;
            rgba[0] = static_cast<uint8_t>(x + y * 13);
            rgba[1] = static_cast<uint8_t>(x * 7 + y + 19);
            rgba[2] = static_cast<uint8_t>(x * 3 + y * 5 + 43);
            rgba[3] = static_cast<uint8_t>(x * 11 + y * 17);
            auto *bgr = expected.data() + dstOffset + (y * width + x) * 3;
            bgr[0] = rgba[2];
            bgr[1] = rgba[1];
            bgr[2] = rgba[0];
        }
    }
    ProcessFrameDataV2(src.data() + srcOffset, dst.data() + dstOffset, width, height, stride);
    const bool matches = dst == expected;
    if (!matches) {
        std::printf("  width=%d height=%d padding=%d\n", width, height, padding);
    }
    CHECK(matches);
}

} // namespace

TEST(PixelConversionHandlesAllTailsAndRowPadding) {
    for (int width = 1; width <= 97; ++width) {
        CheckFrame(width, 5, 0);
        CheckFrame(width, 5, 7);
    }
}

TEST(PixelConversionHandlesVirtualDisplaySizes) {
    CheckFrame(1280, 720, 0);
    CheckFrame(1920, 1080, 0);
}

TEST_MAIN()
