#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>

namespace {

constexpr int kBlock = 8;
constexpr int kSearch = 6;
constexpr int kScale = 4;

inline uint8_t grayAt(const uint8_t* rgba, int w, int h, int x, int y) {
    x = std::clamp(x, 0, w - 1);
    y = std::clamp(y, 0, h - 1);
    const uint8_t* p = rgba + (y * w + x) * 4;
    return static_cast<uint8_t>((p[0] * 77 + p[1] * 150 + p[2] * 29) >> 8);
}

inline void sampleBilinear(const uint8_t* rgba, int w, int h, float fx, float fy, float out[4]) {
    const float cx = std::clamp(fx, 0.0f, static_cast<float>(w - 1));
    const float cy = std::clamp(fy, 0.0f, static_cast<float>(h - 1));
    const int x0 = static_cast<int>(cx);
    const int y0 = static_cast<int>(cy);
    const int x1 = std::min(x0 + 1, w - 1);
    const int y1 = std::min(y0 + 1, h - 1);
    const float tx = cx - x0;
    const float ty = cy - y0;
    const uint8_t* p00 = rgba + (y0 * w + x0) * 4;
    const uint8_t* p10 = rgba + (y0 * w + x1) * 4;
    const uint8_t* p01 = rgba + (y1 * w + x0) * 4;
    const uint8_t* p11 = rgba + (y1 * w + x1) * 4;
    for (int c = 0; c < 4; ++c) {
        const float top = p00[c] + (p10[c] - p00[c]) * tx;
        const float bottom = p01[c] + (p11[c] - p01[c]) * tx;
        out[c] = top + (bottom - top) * ty;
    }
}

}  // namespace

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_videopreview_sdk_render_NativeFrameInterpolator_nativeInterpolate(
    JNIEnv* env,
    jclass,
    jbyteArray frameA,
    jbyteArray frameB,
    jint width,
    jint height,
    jfloat time) {
    if (width <= 0 || height <= 0 || frameA == nullptr || frameB == nullptr) {
        return nullptr;
    }
    const jsize sizeA = env->GetArrayLength(frameA);
    const jsize sizeB = env->GetArrayLength(frameB);
    const jsize expected = width * height * 4;
    if (sizeA < expected || sizeB < expected) {
        return nullptr;
    }

    std::vector<uint8_t> a(expected);
    std::vector<uint8_t> b(expected);
    env->GetByteArrayRegion(frameA, 0, expected, reinterpret_cast<jbyte*>(a.data()));
    env->GetByteArrayRegion(frameB, 0, expected, reinterpret_cast<jbyte*>(b.data()));

    const int smallW = std::max(1, width / kScale);
    const int smallH = std::max(1, height / kScale);
    const int blocksX = (smallW + kBlock - 1) / kBlock;
    const int blocksY = (smallH + kBlock - 1) / kBlock;
    std::vector<float> flowX(static_cast<size_t>(blocksX) * blocksY, 0.0f);
    std::vector<float> flowY(static_cast<size_t>(blocksX) * blocksY, 0.0f);

    std::vector<uint8_t> grayA(static_cast<size_t>(smallW) * smallH);
    std::vector<uint8_t> grayB(static_cast<size_t>(smallW) * smallH);
    for (int y = 0; y < smallH; ++y) {
        for (int x = 0; x < smallW; ++x) {
            grayA[static_cast<size_t>(y) * smallW + x] =
                grayAt(a.data(), width, height, x * kScale, y * kScale);
            grayB[static_cast<size_t>(y) * smallW + x] =
                grayAt(b.data(), width, height, x * kScale, y * kScale);
        }
    }

    for (int by = 0; by < blocksY; ++by) {
        for (int bx = 0; bx < blocksX; ++bx) {
            const int x0 = bx * kBlock;
            const int y0 = by * kBlock;
            int bestSad = INT32_MAX;
            int bestDx = 0;
            int bestDy = 0;
            for (int dy = -kSearch; dy <= kSearch; ++dy) {
                for (int dx = -kSearch; dx <= kSearch; ++dx) {
                    int sad = 0;
                    for (int yy = 0; yy < kBlock && sad < bestSad; ++yy) {
                        const int sy = y0 + yy;
                        if (sy >= smallH) {
                            break;
                        }
                        for (int xx = 0; xx < kBlock; ++xx) {
                            const int sx = x0 + xx;
                            if (sx >= smallW) {
                                break;
                            }
                            const int tx = std::clamp(sx + dx, 0, smallW - 1);
                            const int ty = std::clamp(sy + dy, 0, smallH - 1);
                            const int diff = static_cast<int>(grayA[static_cast<size_t>(sy) * smallW + sx]) -
                                             static_cast<int>(grayB[static_cast<size_t>(ty) * smallW + tx]);
                            sad += std::abs(diff);
                        }
                    }
                    if (sad < bestSad) {
                        bestSad = sad;
                        bestDx = dx;
                        bestDy = dy;
                    }
                }
            }
            flowX[static_cast<size_t>(by) * blocksX + bx] = static_cast<float>(bestDx * kScale);
            flowY[static_cast<size_t>(by) * blocksX + bx] = static_cast<float>(bestDy * kScale);
        }
    }

    const float t = std::clamp(static_cast<float>(time), 0.0f, 1.0f);
    std::vector<uint8_t> output(expected);
    for (int y = 0; y < height; ++y) {
        for (int x = 0; x < width; ++x) {
            const float gx = (x / static_cast<float>(kScale)) / kBlock - 0.5f;
            const float gy = (y / static_cast<float>(kScale)) / kBlock - 0.5f;
            const int bx0 = std::clamp(static_cast<int>(std::floor(gx)), 0, blocksX - 1);
            const int by0 = std::clamp(static_cast<int>(std::floor(gy)), 0, blocksY - 1);
            const int bx1 = std::min(bx0 + 1, blocksX - 1);
            const int by1 = std::min(by0 + 1, blocksY - 1);
            const float tx = std::clamp(gx - bx0, 0.0f, 1.0f);
            const float ty = std::clamp(gy - by0, 0.0f, 1.0f);
            const float vx =
                (flowX[static_cast<size_t>(by0) * blocksX + bx0] * (1 - tx) +
                 flowX[static_cast<size_t>(by0) * blocksX + bx1] * tx) * (1 - ty) +
                (flowX[static_cast<size_t>(by1) * blocksX + bx0] * (1 - tx) +
                 flowX[static_cast<size_t>(by1) * blocksX + bx1] * tx) * ty;
            const float vy =
                (flowY[static_cast<size_t>(by0) * blocksX + bx0] * (1 - tx) +
                 flowY[static_cast<size_t>(by0) * blocksX + bx1] * tx) * (1 - ty) +
                (flowY[static_cast<size_t>(by1) * blocksX + bx0] * (1 - tx) +
                 flowY[static_cast<size_t>(by1) * blocksX + bx1] * tx) * ty;

            float ca[4];
            float cb[4];
            sampleBilinear(a.data(), width, height, x - t * vx, y - t * vy, ca);
            sampleBilinear(b.data(), width, height, x + (1 - t) * vx, y + (1 - t) * vy, cb);
            uint8_t* out = output.data() + (y * width + x) * 4;
            for (int c = 0; c < 4; ++c) {
                out[c] = static_cast<uint8_t>(std::clamp(ca[c] * (1 - t) + cb[c] * t, 0.0f, 255.0f));
            }
        }
    }

    jbyteArray result = env->NewByteArray(expected);
    if (result == nullptr) {
        return nullptr;
    }
    env->SetByteArrayRegion(result, 0, expected, reinterpret_cast<const jbyte*>(output.data()));
    return result;
}
