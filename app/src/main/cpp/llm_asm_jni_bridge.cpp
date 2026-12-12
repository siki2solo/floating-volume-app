#include <jni.h>
#include <android/log.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cctype>
#include <cmath>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <random>
#include <string>
#include <thread>
#include <unordered_map>
#include <utility>
#include <vector>

#define ASM_LOG_TAG "FerriteLlmAsmJNI"
#define ASM_LOGI(...) __android_log_print(ANDROID_LOG_INFO, ASM_LOG_TAG, __VA_ARGS__)
#define ASM_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, ASM_LOG_TAG, __VA_ARGS__)

extern "C" {
#if defined(__aarch64__)
float ferrite_asm_q8_0_vec_dot(const void* q8_weights, const void* q8_activations, int64_t num_blocks);
float ferrite_asm_q4_0_vec_dot(const void* q4_weights, const void* q8_activations, int64_t num_blocks);
float ferrite_asm_q4_k_vec_dot(const void* q4_k_weights, const void* q8_activations, int64_t num_super_blocks);
float ferrite_asm_q6_k_vec_dot(const void* q6_k_weights, const void* q8_activations, int64_t num_super_blocks);
float ferrite_asm_f16_vec_dot(const uint16_t* f16_weights, const float* x, int64_t n);
float ferrite_asm_f32_vec_dot(const float* a, const float* b, int64_t n);
void ferrite_asm_rmsnorm_f32(float* out, const float* x, const float* weight, int64_t n, float eps);
void ferrite_asm_vec_mul_f32(float* out, const float* a, const float* b, int64_t n);
#endif
}

namespace {

constexpr uint32_t kGgufMagic = 0x46554747u; // "GGUF" little-endian
constexpr uint32_t kGgmlTypeF32  = 0;
constexpr uint32_t kGgmlTypeF16  = 1;
constexpr uint32_t kGgmlTypeQ4_0 = 2;
constexpr uint32_t kGgmlTypeQ4_1 = 3;
constexpr uint32_t kGgmlTypeQ5_0 = 6;
constexpr uint32_t kGgmlTypeQ5_1 = 7;
constexpr uint32_t kGgmlTypeQ8_0 = 8;
constexpr uint32_t kGgmlTypeQ4_K = 12;
constexpr uint32_t kGgmlTypeQ5_K = 13;
constexpr uint32_t kGgmlTypeQ6_K = 14;
constexpr uint32_t kGgmlTypeBF16 = 30;

#pragma pack(push, 1)
struct BlockQ4_0 {
    uint16_t d;
    uint8_t qs[16];
};
struct BlockQ4_1 {
    uint16_t d;
    uint16_t m;
    uint8_t qs[16];
};
struct BlockQ5_0 {
    uint16_t d;
    uint8_t qh[4];
    uint8_t qs[16];
};
struct BlockQ5_1 {
    uint16_t d;
    uint16_t m;
    uint8_t qh[4];
    uint8_t qs[16];
};
struct BlockQ8_0 {
    uint16_t d;
    int8_t qs[32];
};
struct BlockQ4_K {
    uint16_t d;
    uint16_t dmin;
    uint8_t scales[12];
    uint8_t qs[128];
};
struct BlockQ5_K {
    uint16_t d;
    uint16_t dmin;
    uint8_t scales[12];
    uint8_t qh[32];
    uint8_t qs[128];
};
struct BlockQ6_K {
    uint8_t ql[128];
    uint8_t qh[64];
    int8_t scales[16];
    uint16_t d;
};
#pragma pack(pop)
static_assert(sizeof(BlockQ4_0) == 18, "BlockQ4_0 must be strictly 18 bytes");
static_assert(sizeof(BlockQ4_1) == 20, "BlockQ4_1 must be strictly 20 bytes");
static_assert(sizeof(BlockQ5_0) == 22, "BlockQ5_0 must be strictly 22 bytes");
static_assert(sizeof(BlockQ5_1) == 24, "BlockQ5_1 must be strictly 24 bytes");
static_assert(sizeof(BlockQ8_0) == 34, "BlockQ8_0 must be strictly 34 bytes");
static_assert(sizeof(BlockQ4_K) == 144, "BlockQ4_K must be strictly 144 bytes");
static_assert(sizeof(BlockQ5_K) == 176, "BlockQ5_K must be strictly 176 bytes");
static_assert(sizeof(BlockQ6_K) == 210, "BlockQ6_K must be strictly 210 bytes");

inline float fp16ToFp32(uint16_t h) {
    const uint32_t sign = static_cast<uint32_t>(h & 0x8000u) << 16;
    const uint32_t exp = (h >> 10) & 0x1Fu;
    const uint32_t mant = h & 0x03FFu;
    uint32_t fBits = 0;
    if (exp == 0) {
        if (mant == 0) {
            fBits = sign;
        } else {
            uint32_t m = mant;
            uint32_t e = 127 - 14;
            while ((m & 0x0400u) == 0) {
                m <<= 1;
                --e;
            }
            m &= 0x03FFu;
            fBits = sign | (e << 23) | (m << 13);
        }
    } else if (exp == 31) {
        fBits = sign | 0x7F800000u | (mant << 13);
    } else {
        fBits = sign | ((exp + (127 - 15)) << 23) | (mant << 13);
    }
    float out = 0.0f;
    std::memcpy(&out, &fBits, sizeof(out));
    return out;
}

inline uint16_t fp32ToFp16(float value) {
    uint32_t bits = 0;
    std::memcpy(&bits, &value, sizeof(bits));
    const uint32_t sign = (bits >> 16) & 0x8000u;
    const int32_t exp = static_cast<int32_t>((bits >> 23) & 0xFFu) - 127 + 15;
    const uint32_t mant = bits & 0x007FFFFFu;
    if (exp <= 0) return static_cast<uint16_t>(sign);
    if (exp >= 31) return static_cast<uint16_t>(sign | 0x7C00u);
    return static_cast<uint16_t>(sign | (static_cast<uint32_t>(exp) << 10) | (mant >> 13));
}

inline void getScaleMinK4(int j, const uint8_t* q, uint8_t& dOut, uint8_t& mOut) {
    if (j < 4) {
        dOut = q[j] & 63;
        mOut = q[j + 4] & 63;
    } else {
        dOut = static_cast<uint8_t>((q[j + 4] & 0x0Fu) | ((q[j - 4] >> 6) << 4));
        mOut = static_cast<uint8_t>((q[j + 4] >> 4) | ((q[j] >> 6) << 4));
    }
}

inline float q8DotDispatch(const BlockQ8_0* w, const BlockQ8_0* a, int64_t numBlocks) {
#if defined(__aarch64__)
    return ferrite_asm_q8_0_vec_dot(w, a, numBlocks);
#else
    float acc = 0.0f;
    for (int64_t b = 0; b < numBlocks; ++b) {
        const float scale = fp16ToFp32(w[b].d) * fp16ToFp32(a[b].d);
        int32_t sum = 0;
        for (int i = 0; i < 32; ++i) {
            sum += static_cast<int32_t>(w[b].qs[i]) * static_cast<int32_t>(a[b].qs[i]);
        }
        acc += scale * static_cast<float>(sum);
    }
    return acc;
#endif
}

inline float q4DotDispatch(const BlockQ4_0* w, const BlockQ8_0* a, int64_t numBlocks) {
#if defined(__aarch64__)
    return ferrite_asm_q4_0_vec_dot(w, a, numBlocks);
#else
    float acc = 0.0f;
    for (int64_t b = 0; b < numBlocks; ++b) {
        const float scale = fp16ToFp32(w[b].d) * fp16ToFp32(a[b].d);
        int32_t sum = 0;
        for (int i = 0; i < 16; ++i) {
            const int32_t q0 = static_cast<int32_t>(w[b].qs[i] & 0x0Fu) - 8;
            const int32_t q1 = static_cast<int32_t>(w[b].qs[i] >> 4) - 8;
            sum += q0 * static_cast<int32_t>(a[b].qs[i]);
            sum += q1 * static_cast<int32_t>(a[b].qs[i + 16]);
        }
        acc += scale * static_cast<float>(sum);
    }
    return acc;
#endif
}

float dotRowQ4_K(const BlockQ4_K* w, const float* x, int nSuperBlocks);
float dotRowQ6_K(const BlockQ6_K* w, const float* x, int nSuperBlocks);

inline float q4KDotDispatch(const BlockQ4_K* w, const BlockQ8_0* a, const float* x, int64_t numSuperBlocks) {
#if defined(__aarch64__)
    (void)x;
    return ferrite_asm_q4_k_vec_dot(w, a, numSuperBlocks);
#else
    (void)a;
    return dotRowQ4_K(w, x, static_cast<int>(numSuperBlocks));
#endif
}

inline float q6KDotDispatch(const BlockQ6_K* w, const BlockQ8_0* a, const float* x, int64_t numSuperBlocks) {
#if defined(__aarch64__)
    (void)x;
    return ferrite_asm_q6_k_vec_dot(w, a, numSuperBlocks);
#else
    (void)a;
    return dotRowQ6_K(w, x, static_cast<int>(numSuperBlocks));
#endif
}

inline float f16DotDispatch(const uint16_t* w, const float* x, int64_t n) {
#if defined(__aarch64__)
    return ferrite_asm_f16_vec_dot(w, x, n);
#else
    float sum = 0.0f;
    for (int64_t c = 0; c < n; ++c) sum += fp16ToFp32(w[c]) * x[c];
    return sum;
#endif
}

inline float f32DotDispatch(const float* a, const float* b, int64_t n) {
#if defined(__aarch64__)
    return ferrite_asm_f32_vec_dot(a, b, n);
#else
    float sum = 0.0f;
    for (int64_t i = 0; i < n; ++i) sum += a[i] * b[i];
    return sum;
#endif
}

inline void rmsNormDispatch(float* out, const float* x, const float* weight, int64_t n, float eps) {
#if defined(__aarch64__)
    ferrite_asm_rmsnorm_f32(out, x, weight, n, eps);
#else
    float ss = 0.0f;
    for (int64_t i = 0; i < n; ++i) ss += x[i] * x[i];
    const float inv = 1.0f / std::sqrt(ss / static_cast<float>(n) + eps);
    for (int64_t i = 0; i < n; ++i) out[i] = x[i] * inv * weight[i];
#endif
}

inline void rmsNormUnitWeight(float* out, const float* x, int n, float eps) {
    float ss = 0.0f;
    for (int i = 0; i < n; ++i) ss += x[i] * x[i];
    const float inv = 1.0f / std::sqrt(ss / static_cast<float>(n) + eps);
    for (int i = 0; i < n; ++i) out[i] = x[i] * inv;
}

inline float bf16ToFp32(uint16_t b) {
    const uint32_t fBits = static_cast<uint32_t>(b) << 16;
    float out = 0.0f;
    std::memcpy(&out, &fBits, sizeof(out));
    return out;
}

inline float geluTanh(float x) {
    return 0.5f * x * (1.0f + std::tanh(0.7978845608f * (x + 0.044715f * x * x * x)));
}

inline void vecMulDispatch(float* out, const float* a, const float* b, int64_t n) {
#if defined(__aarch64__)
    ferrite_asm_vec_mul_f32(out, a, b, n);
#else
    for (int64_t i = 0; i < n; ++i) out[i] = a[i] * b[i];
#endif
}

void quantizeRowQ8_0(const float* src, BlockQ8_0* dst, int n) {
    const int nBlocks = n / 32;
    for (int b = 0; b < nBlocks; ++b) {
        const float* x = src + b * 32;
        float amax = 0.0f;
        for (int i = 0; i < 32; ++i) {
            const float v = std::fabs(x[i]);
            if (v > amax) amax = v;
        }
        const float d = amax / 127.0f;
        const float id = d > 0.0f ? (1.0f / d) : 0.0f;
        dst[b].d = fp32ToFp16(d);
        for (int i = 0; i < 32; ++i) {
            int32_t q = static_cast<int32_t>(std::lrintf(x[i] * id));
            if (q > 127) q = 127;
            if (q < -127) q = -127;
            dst[b].qs[i] = static_cast<int8_t>(q);
        }
    }
}

float dotRowQ4_1(const BlockQ4_1* w, const float* x, int nBlocks) {
    float acc = 0.0f;
    for (int b = 0; b < nBlocks; ++b) {
        const float d = fp16ToFp32(w[b].d);
        const float m = fp16ToFp32(w[b].m);
        const float* xb = x + b * 32;
        float sumQx = 0.0f;
        float sumX = 0.0f;
        for (int i = 0; i < 16; ++i) {
            const uint8_t packed = w[b].qs[i];
            const float x0 = xb[i];
            const float x1 = xb[i + 16];
            sumQx += static_cast<float>(packed & 0x0Fu) * x0 + static_cast<float>(packed >> 4) * x1;
            sumX += x0 + x1;
        }
        acc += d * sumQx + m * sumX;
    }
    return acc;
}

float dotRowQ5_0(const BlockQ5_0* w, const float* x, int nBlocks) {
    float acc = 0.0f;
    for (int b = 0; b < nBlocks; ++b) {
        const float d = fp16ToFp32(w[b].d);
        uint32_t qhBits = 0;
        std::memcpy(&qhBits, w[b].qh, sizeof(qhBits));
        const float* xb = x + b * 32;
        float sum = 0.0f;
        for (int i = 0; i < 16; ++i) {
            const uint8_t packed = w[b].qs[i];
            const int32_t xh0 = static_cast<int32_t>(((qhBits >> i) & 1u) << 4);
            const int32_t xh1 = static_cast<int32_t>(((qhBits >> (i + 16)) & 1u) << 4);
            const int32_t q0 = static_cast<int32_t>((packed & 0x0Fu) | xh0) - 16;
            const int32_t q1 = static_cast<int32_t>((packed >> 4) | xh1) - 16;
            sum += static_cast<float>(q0) * xb[i] + static_cast<float>(q1) * xb[i + 16];
        }
        acc += d * sum;
    }
    return acc;
}

float dotRowQ5_1(const BlockQ5_1* w, const float* x, int nBlocks) {
    float acc = 0.0f;
    for (int b = 0; b < nBlocks; ++b) {
        const float d = fp16ToFp32(w[b].d);
        const float m = fp16ToFp32(w[b].m);
        uint32_t qhBits = 0;
        std::memcpy(&qhBits, w[b].qh, sizeof(qhBits));
        const float* xb = x + b * 32;
        float sumQx = 0.0f;
        float sumX = 0.0f;
        for (int i = 0; i < 16; ++i) {
            const uint8_t packed = w[b].qs[i];
            const uint32_t xh0 = ((qhBits >> i) & 1u) << 4;
            const uint32_t xh1 = ((qhBits >> (i + 16)) & 1u) << 4;
            const uint32_t q0 = (packed & 0x0Fu) | xh0;
            const uint32_t q1 = (packed >> 4) | xh1;
            const float x0 = xb[i];
            const float x1 = xb[i + 16];
            sumQx += static_cast<float>(q0) * x0 + static_cast<float>(q1) * x1;
            sumX += x0 + x1;
        }
        acc += d * sumQx + m * sumX;
    }
    return acc;
}

float dotRowQ4_K(const BlockQ4_K* w, const float* x, int nSuperBlocks) {
    float acc = 0.0f;
    for (int sb = 0; sb < nSuperBlocks; ++sb) {
        const float d = fp16ToFp32(w[sb].d);
        const float minBase = fp16ToFp32(w[sb].dmin);
        const uint8_t* q = w[sb].qs;
        const float* xs = x + sb * 256;
        int is = 0;
        for (int j = 0; j < 256; j += 64) {
            uint8_t sc0 = 0, m0 = 0, sc1 = 0, m1 = 0;
            getScaleMinK4(is + 0, w[sb].scales, sc0, m0);
            getScaleMinK4(is + 1, w[sb].scales, sc1, m1);
            const float d1 = d * static_cast<float>(sc0);
            const float min1 = minBase * static_cast<float>(m0);
            const float d2 = d * static_cast<float>(sc1);
            const float min2 = minBase * static_cast<float>(m1);
            float sumQ0 = 0.0f, sumX0 = 0.0f;
            float sumQ1 = 0.0f, sumX1 = 0.0f;
            const float* xc = xs + j;
            for (int l = 0; l < 32; ++l) {
                const uint8_t packed = q[l];
                const float x0 = xc[l];
                const float x1 = xc[l + 32];
                sumQ0 += static_cast<float>(packed & 0x0Fu) * x0;
                sumX0 += x0;
                sumQ1 += static_cast<float>(packed >> 4) * x1;
                sumX1 += x1;
            }
            acc += (d1 * sumQ0 - min1 * sumX0) + (d2 * sumQ1 - min2 * sumX1);
            q += 32;
            is += 2;
        }
    }
    return acc;
}

float dotRowQ5_K(const BlockQ5_K* w, const float* x, int nSuperBlocks) {
    float acc = 0.0f;
    for (int sb = 0; sb < nSuperBlocks; ++sb) {
        const float d = fp16ToFp32(w[sb].d);
        const float minBase = fp16ToFp32(w[sb].dmin);
        const uint8_t* ql = w[sb].qs;
        const uint8_t* qh = w[sb].qh;
        const float* xs = x + sb * 256;
        int is = 0;
        uint8_t u1 = 1;
        uint8_t u2 = 2;
        for (int j = 0; j < 256; j += 64) {
            uint8_t sc0 = 0, m0 = 0, sc1 = 0, m1 = 0;
            getScaleMinK4(is + 0, w[sb].scales, sc0, m0);
            getScaleMinK4(is + 1, w[sb].scales, sc1, m1);
            const float d1 = d * static_cast<float>(sc0);
            const float min1 = minBase * static_cast<float>(m0);
            const float d2 = d * static_cast<float>(sc1);
            const float min2 = minBase * static_cast<float>(m1);
            float sumQ0 = 0.0f, sumX0 = 0.0f;
            float sumQ1 = 0.0f, sumX1 = 0.0f;
            const float* xc = xs + j;
            for (int l = 0; l < 32; ++l) {
                const uint8_t packed = ql[l];
                const int q0 = (packed & 0x0Fu) + ((qh[l] & u1) ? 16 : 0);
                const int q1 = (packed >> 4) + ((qh[l] & u2) ? 16 : 0);
                const float x0 = xc[l];
                const float x1 = xc[l + 32];
                sumQ0 += static_cast<float>(q0) * x0;
                sumX0 += x0;
                sumQ1 += static_cast<float>(q1) * x1;
                sumX1 += x1;
            }
            acc += (d1 * sumQ0 - min1 * sumX0) + (d2 * sumQ1 - min2 * sumX1);
            ql += 32;
            is += 2;
            u1 <<= 2;
            u2 <<= 2;
        }
    }
    return acc;
}

float dotRowQ6_K(const BlockQ6_K* w, const float* x, int nSuperBlocks) {
    float acc = 0.0f;
    for (int sb = 0; sb < nSuperBlocks; ++sb) {
        const float d = fp16ToFp32(w[sb].d);
        const uint8_t* ql = w[sb].ql;
        const uint8_t* qh = w[sb].qh;
        const int8_t* sc = w[sb].scales;
        const float* xs = x + sb * 256;
        for (int n = 0; n < 256; n += 128) {
            const float* xc = xs + n;
            float blockSum = 0.0f;
            for (int l = 0; l < 32; ++l) {
                const int is = l / 16;
                const int8_t q1 = static_cast<int8_t>((ql[l + 0] & 0x0Fu) | (((qh[l] >> 0) & 3u) << 4)) - 32;
                const int8_t q2 = static_cast<int8_t>((ql[l + 32] & 0x0Fu) | (((qh[l] >> 2) & 3u) << 4)) - 32;
                const int8_t q3 = static_cast<int8_t>((ql[l + 0] >> 4) | (((qh[l] >> 4) & 3u) << 4)) - 32;
                const int8_t q4 = static_cast<int8_t>((ql[l + 32] >> 4) | (((qh[l] >> 6) & 3u) << 4)) - 32;
                blockSum += static_cast<float>(sc[is + 0] * q1) * xc[l + 0];
                blockSum += static_cast<float>(sc[is + 2] * q2) * xc[l + 32];
                blockSum += static_cast<float>(sc[is + 4] * q3) * xc[l + 64];
                blockSum += static_cast<float>(sc[is + 6] * q4) * xc[l + 96];
            }
            acc += d * blockSum;
            ql += 64;
            qh += 32;
            sc += 8;
        }
    }
    return acc;
}

struct GgufTensorView {
    std::string name;
    std::vector<uint64_t> dims;
    uint32_t type = 0;
    uint64_t offset = 0;
    const uint8_t* data = nullptr;
};

struct LayerWeights {
    const GgufTensorView* attnNorm = nullptr;
    const GgufTensorView* attnPostNorm = nullptr;
    const GgufTensorView* wq = nullptr;
    const GgufTensorView* wk = nullptr;
    const GgufTensorView* wv = nullptr;
    const GgufTensorView* wo = nullptr;
    const GgufTensorView* bq = nullptr;
    const GgufTensorView* bk = nullptr;
    const GgufTensorView* bv = nullptr;
    const GgufTensorView* qNorm = nullptr;
    const GgufTensorView* kNorm = nullptr;
    const GgufTensorView* ffnNorm = nullptr;
    const GgufTensorView* ffnPostNorm = nullptr;
    const GgufTensorView* wGate = nullptr;
    const GgufTensorView* wUp = nullptr;
    const GgufTensorView* wDown = nullptr;
    // Gemma 4 Per-Layer Embedding (PLE) & residual scaling tensors
    const GgufTensorView* inpGate = nullptr;
    const GgufTensorView* pleProj = nullptr;
    const GgufTensorView* plePostNorm = nullptr;
    const GgufTensorView* layerOutScale = nullptr;

    // Per-layer dynamic geometry (supports Gemma 4 hybrid SWA/Global + shared KV + double-wide MLP)
    int headDim = 0;
    int kvHeads = 0;
    int ffnDim = 0;
    bool isSliding = false;
    bool isKvShared = false;
    bool kEqV = false;
    int kvSourceLayer = -1;
    size_t kvCacheOffset = 0;
};

class BinaryReader {
public:
    BinaryReader(const uint8_t* base, size_t size) : base_(base), size_(size), pos_(0) {}

    bool ok(size_t need) const { return pos_ + need <= size_; }
    size_t pos() const { return pos_; }
    void skip(size_t n) { pos_ = std::min(size_, pos_ + n); }

    template <typename T>
    bool read(T& out) {
        if (!ok(sizeof(T))) return false;
        std::memcpy(&out, base_ + pos_, sizeof(T));
        pos_ += sizeof(T);
        return true;
    }

    bool readString(std::string& out) {
        uint64_t len = 0;
        if (!read(len) || !ok(static_cast<size_t>(len))) return false;
        out.assign(reinterpret_cast<const char*>(base_ + pos_), static_cast<size_t>(len));
        pos_ += static_cast<size_t>(len);
        return true;
    }

private:
    const uint8_t* base_;
    size_t size_;
    size_t pos_;
};

bool skipGgufValue(BinaryReader& r, uint32_t vtype) {
    switch (vtype) {
        case 0: case 1: case 7: r.skip(1); return true;
        case 2: case 3: r.skip(2); return true;
        case 4: case 5: case 6: r.skip(4); return true;
        case 10: case 11: case 12: r.skip(8); return true;
        case 8: {
            std::string tmp;
            return r.readString(tmp);
        }
        case 9: {
            uint32_t elemType = 0;
            uint64_t count = 0;
            if (!r.read(elemType) || !r.read(count)) return false;
            for (uint64_t i = 0; i < count; ++i) {
                if (!skipGgufValue(r, elemType)) return false;
            }
            return true;
        }
        default:
            return false;
    }
}

bool readGgufInt(BinaryReader& r, uint32_t vtype, int64_t& out) {
    switch (vtype) {
        case 0: { uint8_t v; if (!r.read(v)) return false; out = v; return true; }
        case 1: { int8_t v; if (!r.read(v)) return false; out = v; return true; }
        case 2: { uint16_t v; if (!r.read(v)) return false; out = v; return true; }
        case 3: { int16_t v; if (!r.read(v)) return false; out = v; return true; }
        case 4: { uint32_t v; if (!r.read(v)) return false; out = v; return true; }
        case 5: { int32_t v; if (!r.read(v)) return false; out = v; return true; }
        case 10: { uint64_t v; if (!r.read(v)) return false; out = static_cast<int64_t>(v); return true; }
        case 11: { int64_t v; if (!r.read(v)) return false; out = v; return true; }
        default: return skipGgufValue(r, vtype);
    }
}

bool readGgufFloat(BinaryReader& r, uint32_t vtype, float& out) {
    if (vtype == 6) {
        return r.read(out);
    }
    if (vtype == 12) {
        double d = 0.0;
        if (!r.read(d)) return false;
        out = static_cast<float>(d);
        return true;
    }
    return skipGgufValue(r, vtype);
}

class AsmThreadPool {
public:
    explicit AsmThreadPool(int totalThreads) {
        const int nWorkers = std::max(0, totalThreads - 1);
        workers_.reserve(static_cast<size_t>(nWorkers));
        for (int i = 0; i < nWorkers; ++i) {
            workers_.emplace_back([this, workerIdx = i + 1]() { workerLoop(workerIdx); });
        }
    }

    ~AsmThreadPool() {
        {
            std::lock_guard<std::mutex> lock(mu_);
            stop_ = true;
            ++generation_;
        }
        cvWork_.notify_all();
        for (auto& t : workers_) {
            if (t.joinable()) t.join();
        }
    }

    int size() const { return static_cast<int>(workers_.size()) + 1; }

    template <typename Fn>
    void parallelFor(int outDim, Fn&& fn) {
        const int total = size();
        if (total <= 1 || outDim < 128) {
            fn(0, outDim);
            return;
        }
        TaskFn wrapper = [](void* ctx, int start, int end) {
            (*static_cast<Fn*>(ctx))(start, end);
        };
        {
            std::lock_guard<std::mutex> lock(mu_);
            taskFn_ = wrapper;
            taskCtx_ = &fn;
            taskOutDim_ = outDim;
            taskTotal_ = total;
            activeWorkers_ = total - 1;
            ++generation_;
        }
        cvWork_.notify_all();

        const int chunk = (outDim + total - 1) / total;
        const int rEnd0 = std::min(outDim, chunk);
        if (rEnd0 > 0) fn(0, rEnd0);

        std::unique_lock<std::mutex> lock(mu_);
        cvDone_.wait(lock, [this]() { return activeWorkers_ == 0; });
    }

private:
    using TaskFn = void (*)(void*, int, int);

    void workerLoop(int workerIdx) {
        uint64_t seenGen = 0;
        while (true) {
            TaskFn fn = nullptr;
            void* ctx = nullptr;
            int outDim = 0;
            int total = 1;
            {
                std::unique_lock<std::mutex> lock(mu_);
                cvWork_.wait(lock, [this, seenGen]() { return stop_ || generation_ != seenGen; });
                if (stop_) return;
                seenGen = generation_;
                fn = taskFn_;
                ctx = taskCtx_;
                outDim = taskOutDim_;
                total = taskTotal_;
            }
            const int chunk = (outDim + total - 1) / total;
            const int rStart = workerIdx * chunk;
            const int rEnd = std::min(outDim, rStart + chunk);
            if (rStart < rEnd && fn != nullptr) {
                fn(ctx, rStart, rEnd);
            }
            std::lock_guard<std::mutex> lock(mu_);
            if (--activeWorkers_ == 0) {
                cvDone_.notify_one();
            }
        }
    }

    std::vector<std::thread> workers_;
    std::mutex mu_;
    std::condition_variable cvWork_;
    std::condition_variable cvDone_;
    TaskFn taskFn_ = nullptr;
    void* taskCtx_ = nullptr;
    int taskOutDim_ = 0;
    int taskTotal_ = 1;
    int activeWorkers_ = 0;
    uint64_t generation_ = 0;
    bool stop_ = false;
};

struct Gpt2ByteTables {
    std::array<std::string, 256> byteToUtf8;
    std::unordered_map<std::string, uint8_t> utf8ToByte;

    Gpt2ByteTables() {
        std::array<bool, 256> direct{};
        for (int b = 33; b <= 126; ++b) direct[b] = true;
        for (int b = 161; b <= 172; ++b) direct[b] = true;
        for (int b = 174; b <= 255; ++b) direct[b] = true;
        int extra = 256;
        for (int b = 0; b < 256; ++b) {
            const uint32_t cp = direct[b] ? static_cast<uint32_t>(b) : static_cast<uint32_t>(extra++);
            std::string s;
            if (cp < 0x80) {
                s.push_back(static_cast<char>(cp));
            } else if (cp < 0x800) {
                s.push_back(static_cast<char>(0xC0u | (cp >> 6)));
                s.push_back(static_cast<char>(0x80u | (cp & 0x3Fu)));
            }
            byteToUtf8[static_cast<size_t>(b)] = s;
            utf8ToByte[s] = static_cast<uint8_t>(b);
        }
    }
};

enum PromptFormat {
    kPromptChatMl = 0,
    kPromptLlama3 = 1,
    kPromptGemma = 2,
    kPromptGemma4 = 3
};

struct LlmAsmHandle {
    int fd = -1;
    uint8_t* mapped = nullptr;
    size_t fileSize = 0;

    std::string arch = "qwen3";
    std::string tokenizerModel = "gpt2";
    std::string quantLabel = "Q8_0";
    PromptFormat promptFormat = kPromptChatMl;
    bool useNeoxRope = true;
    bool addBosToken = false;
    bool isGemma = false;
    bool isGemma4 = false;
    bool kEqVGlobal = false;
    int nLayers = 0;
    int dim = 0;
    int hiddenDim = 0;
    int maxHiddenDim = 0;
    int nHeads = 0;
    int nKvHeads = 0;
    int headDim = 0;
    int headDimSwa = 0;
    int maxHeadDim = 0;
    int pleDim = 0;
    int slidingWindow = 0;
    int nSharedKvLayers = 0;
    int ropeDimGlobal = 0;
    int ropeDimSwa = 0;
    int vocabSize = 0;
    int nCtx = 1536;
    int nThreads = 4;
    float rmsEps = 1e-6f;
    float ropeTheta = 1000000.0f;
    float ropeThetaSwa = 10000.0f;
    float finalLogitSoftcap = 0.0f;
    int bosTokenId = -1;
    int eosTokenId = -1;
    int imEndTokenId = -1;
    int eotTokenId = -1;
    int endOfTurnTokenId = -1;
    int turnEndTokenId = -1;

    std::vector<int> layerFfnLengths;
    std::vector<int> layerKvHeadCounts;
    std::vector<bool> slidingPattern;

    std::vector<std::string> vocab;
    std::vector<float> tokenScores;
    std::vector<int32_t> tokenTypes;
    std::vector<std::pair<std::string, int>> specialTokens;
    std::unordered_map<std::string, int> tokenToId;
    std::unordered_map<std::string, int> mergeRanks;
    Gpt2ByteTables gpt2Tables;
    std::unordered_map<std::string, GgufTensorView> tensors;
    std::vector<LayerWeights> layers;
    const GgufTensorView* tokenEmbd = nullptr;
    const GgufTensorView* outputNorm = nullptr;
    const GgufTensorView* outputWeight = nullptr;
    // Gemma 4 global PLE tensors (mmap-streamed, zero heap weight copies)
    const GgufTensorView* perLayerTokenEmbd = nullptr;
    const GgufTensorView* perLayerModelProj = nullptr;
    const GgufTensorView* perLayerProjNorm = nullptr;

    std::vector<float> keyCache;
    std::vector<float> valueCache;
    std::vector<int> cachedTokens;
    std::vector<float> x, xb, xb2, q, k, v, att, hb, hb2, logits, normTmp;
    std::vector<float> pleTokBuf, pleProjBuf, pleGateBuf;
    std::vector<BlockQ8_0> qActBuf;
    std::unique_ptr<AsmThreadPool> threadPool;

    std::string diagnosticError;
    std::string modelDiagSummary;
    std::string lastGenDiag;
    std::atomic<bool> cancelRequested{false};
    std::mutex sessionMutex;

    ~LlmAsmHandle() {
        threadPool.reset();
        if (mapped != nullptr && mapped != MAP_FAILED) {
            munmap(mapped, fileSize);
            mapped = nullptr;
        }
        if (fd >= 0) {
            close(fd);
            fd = -1;
        }
    }
};

void loadVectorF32(const GgufTensorView* t, float* dst, int n) {
    if (!t || !t->data) return;
    if (t->type == kGgmlTypeF32) {
        std::memcpy(dst, t->data, static_cast<size_t>(n) * sizeof(float));
    } else if (t->type == kGgmlTypeF16) {
        const auto* src = reinterpret_cast<const uint16_t*>(t->data);
        for (int i = 0; i < n; ++i) dst[i] = fp16ToFp32(src[i]);
    } else if (t->type == kGgmlTypeBF16) {
        const auto* src = reinterpret_cast<const uint16_t*>(t->data);
        for (int i = 0; i < n; ++i) dst[i] = bf16ToFp32(src[i]);
    } else if (t->type == kGgmlTypeQ8_0) {
        const auto* blocks = reinterpret_cast<const BlockQ8_0*>(t->data);
        const int nb = n / 32;
        for (int b = 0; b < nb; ++b) {
            const float d = fp16ToFp32(blocks[b].d);
            for (int i = 0; i < 32; ++i) {
                dst[b * 32 + i] = d * static_cast<float>(blocks[b].qs[i]);
            }
        }
    }
}

float loadScalarF32(const GgufTensorView* t, float fallback = 1.0f) {
    if (!t || !t->data) return fallback;
    if (t->type == kGgmlTypeF32) {
        float v = fallback;
        std::memcpy(&v, t->data, sizeof(float));
        return v;
    }
    if (t->type == kGgmlTypeF16) {
        uint16_t v = 0;
        std::memcpy(&v, t->data, sizeof(uint16_t));
        return fp16ToFp32(v);
    }
    if (t->type == kGgmlTypeBF16) {
        uint16_t v = 0;
        std::memcpy(&v, t->data, sizeof(uint16_t));
        return bf16ToFp32(v);
    }
    return fallback;
}

void lookupEmbeddingRow(const GgufTensorView* emb, int tokenId, float* dst, int dim) {
    if (!emb || !emb->data || tokenId < 0) return;
    const size_t tid = static_cast<size_t>(tokenId);
    if (emb->type == kGgmlTypeQ8_0) {
        const size_t rowBlocks = static_cast<size_t>(dim / 32);
        const auto* row = reinterpret_cast<const BlockQ8_0*>(emb->data) + tid * rowBlocks;
        for (size_t b = 0; b < rowBlocks; ++b) {
            const float d = fp16ToFp32(row[b].d);
            for (int i = 0; i < 32; ++i) {
                dst[b * 32 + i] = d * static_cast<float>(row[b].qs[i]);
            }
        }
    } else if (emb->type == kGgmlTypeQ4_0) {
        const size_t rowBlocks = static_cast<size_t>(dim / 32);
        const auto* row = reinterpret_cast<const BlockQ4_0*>(emb->data) + tid * rowBlocks;
        for (size_t b = 0; b < rowBlocks; ++b) {
            const float d = fp16ToFp32(row[b].d);
            for (int i = 0; i < 16; ++i) {
                const uint8_t packed = row[b].qs[i];
                dst[b * 32 + i] = d * static_cast<float>(static_cast<int32_t>(packed & 0x0Fu) - 8);
                dst[b * 32 + i + 16] = d * static_cast<float>(static_cast<int32_t>(packed >> 4) - 8);
            }
        }
    } else if (emb->type == kGgmlTypeQ4_1) {
        const size_t rowBlocks = static_cast<size_t>(dim / 32);
        const auto* row = reinterpret_cast<const BlockQ4_1*>(emb->data) + tid * rowBlocks;
        for (size_t b = 0; b < rowBlocks; ++b) {
            const float d = fp16ToFp32(row[b].d);
            const float m = fp16ToFp32(row[b].m);
            for (int i = 0; i < 16; ++i) {
                const uint8_t packed = row[b].qs[i];
                dst[b * 32 + i] = d * static_cast<float>(packed & 0x0Fu) + m;
                dst[b * 32 + i + 16] = d * static_cast<float>(packed >> 4) + m;
            }
        }
    } else if (emb->type == kGgmlTypeQ5_0) {
        const size_t rowBlocks = static_cast<size_t>(dim / 32);
        const auto* row = reinterpret_cast<const BlockQ5_0*>(emb->data) + tid * rowBlocks;
        for (size_t b = 0; b < rowBlocks; ++b) {
            const float d = fp16ToFp32(row[b].d);
            uint32_t qhBits = 0;
            std::memcpy(&qhBits, row[b].qh, sizeof(qhBits));
            for (int i = 0; i < 16; ++i) {
                const uint8_t packed = row[b].qs[i];
                const int32_t xh0 = static_cast<int32_t>(((qhBits >> i) & 1u) << 4);
                const int32_t xh1 = static_cast<int32_t>(((qhBits >> (i + 16)) & 1u) << 4);
                dst[b * 32 + i] = d * static_cast<float>(static_cast<int32_t>((packed & 0x0Fu) | xh0) - 16);
                dst[b * 32 + i + 16] = d * static_cast<float>(static_cast<int32_t>((packed >> 4) | xh1) - 16);
            }
        }
    } else if (emb->type == kGgmlTypeQ5_1) {
        const size_t rowBlocks = static_cast<size_t>(dim / 32);
        const auto* row = reinterpret_cast<const BlockQ5_1*>(emb->data) + tid * rowBlocks;
        for (size_t b = 0; b < rowBlocks; ++b) {
            const float d = fp16ToFp32(row[b].d);
            const float m = fp16ToFp32(row[b].m);
            uint32_t qhBits = 0;
            std::memcpy(&qhBits, row[b].qh, sizeof(qhBits));
            for (int i = 0; i < 16; ++i) {
                const uint8_t packed = row[b].qs[i];
                const uint32_t xh0 = ((qhBits >> i) & 1u) << 4;
                const uint32_t xh1 = ((qhBits >> (i + 16)) & 1u) << 4;
                dst[b * 32 + i] = d * static_cast<float>((packed & 0x0Fu) | xh0) + m;
                dst[b * 32 + i + 16] = d * static_cast<float>((packed >> 4) | xh1) + m;
            }
        }
    } else if (emb->type == kGgmlTypeQ4_K) {
        const size_t rowBlocks = static_cast<size_t>(dim / 256);
        const auto* row = reinterpret_cast<const BlockQ4_K*>(emb->data) + tid * rowBlocks;
        for (size_t sb = 0; sb < rowBlocks; ++sb) {
            const float d = fp16ToFp32(row[sb].d);
            const float minBase = fp16ToFp32(row[sb].dmin);
            const uint8_t* q = row[sb].qs;
            int is = 0;
            for (int j = 0; j < 256; j += 64) {
                uint8_t sc0 = 0, m0 = 0, sc1 = 0, m1 = 0;
                getScaleMinK4(is + 0, row[sb].scales, sc0, m0);
                getScaleMinK4(is + 1, row[sb].scales, sc1, m1);
                const float d1 = d * static_cast<float>(sc0);
                const float min1 = minBase * static_cast<float>(m0);
                const float d2 = d * static_cast<float>(sc1);
                const float min2 = minBase * static_cast<float>(m1);
                float* out = dst + sb * 256 + j;
                for (int l = 0; l < 32; ++l) {
                    out[l] = d1 * static_cast<float>(q[l] & 0x0Fu) - min1;
                    out[l + 32] = d2 * static_cast<float>(q[l] >> 4) - min2;
                }
                q += 32;
                is += 2;
            }
        }
    } else if (emb->type == kGgmlTypeQ5_K) {
        const size_t rowBlocks = static_cast<size_t>(dim / 256);
        const auto* row = reinterpret_cast<const BlockQ5_K*>(emb->data) + tid * rowBlocks;
        for (size_t sb = 0; sb < rowBlocks; ++sb) {
            const float d = fp16ToFp32(row[sb].d);
            const float minBase = fp16ToFp32(row[sb].dmin);
            const uint8_t* ql = row[sb].qs;
            const uint8_t* qh = row[sb].qh;
            int is = 0;
            uint8_t u1 = 1, u2 = 2;
            for (int j = 0; j < 256; j += 64) {
                uint8_t sc0 = 0, m0 = 0, sc1 = 0, m1 = 0;
                getScaleMinK4(is + 0, row[sb].scales, sc0, m0);
                getScaleMinK4(is + 1, row[sb].scales, sc1, m1);
                const float d1 = d * static_cast<float>(sc0);
                const float min1 = minBase * static_cast<float>(m0);
                const float d2 = d * static_cast<float>(sc1);
                const float min2 = minBase * static_cast<float>(m1);
                float* out = dst + sb * 256 + j;
                for (int l = 0; l < 32; ++l) {
                    const uint8_t packed = ql[l];
                    out[l] = d1 * static_cast<float>((packed & 0x0Fu) + ((qh[l] & u1) ? 16 : 0)) - min1;
                    out[l + 32] = d2 * static_cast<float>((packed >> 4) + ((qh[l] & u2) ? 16 : 0)) - min2;
                }
                ql += 32;
                is += 2;
                u1 <<= 2;
                u2 <<= 2;
            }
        }
    } else if (emb->type == kGgmlTypeQ6_K) {
        const size_t rowBlocks = static_cast<size_t>(dim / 256);
        const auto* row = reinterpret_cast<const BlockQ6_K*>(emb->data) + tid * rowBlocks;
        for (size_t sb = 0; sb < rowBlocks; ++sb) {
            const float d = fp16ToFp32(row[sb].d);
            const uint8_t* ql = row[sb].ql;
            const uint8_t* qh = row[sb].qh;
            const int8_t* sc = row[sb].scales;
            for (int n = 0; n < 256; n += 128) {
                float* out = dst + sb * 256 + n;
                for (int l = 0; l < 32; ++l) {
                    const int is = l / 16;
                    const int8_t q1 = static_cast<int8_t>((ql[l + 0] & 0x0Fu) | (((qh[l] >> 0) & 3u) << 4)) - 32;
                    const int8_t q2 = static_cast<int8_t>((ql[l + 32] & 0x0Fu) | (((qh[l] >> 2) & 3u) << 4)) - 32;
                    const int8_t q3 = static_cast<int8_t>((ql[l + 0] >> 4) | (((qh[l] >> 4) & 3u) << 4)) - 32;
                    const int8_t q4 = static_cast<int8_t>((ql[l + 32] >> 4) | (((qh[l] >> 6) & 3u) << 4)) - 32;
                    out[l + 0]  = d * static_cast<float>(sc[is + 0] * q1);
                    out[l + 32] = d * static_cast<float>(sc[is + 2] * q2);
                    out[l + 64] = d * static_cast<float>(sc[is + 4] * q3);
                    out[l + 96] = d * static_cast<float>(sc[is + 6] * q4);
                }
                ql += 64;
                qh += 32;
                sc += 8;
            }
        }
    } else if (emb->type == kGgmlTypeF16) {
        const auto* row = reinterpret_cast<const uint16_t*>(emb->data) + tid * static_cast<size_t>(dim);
        for (int i = 0; i < dim; ++i) dst[i] = fp16ToFp32(row[i]);
    } else if (emb->type == kGgmlTypeBF16) {
        const auto* row = reinterpret_cast<const uint16_t*>(emb->data) + tid * static_cast<size_t>(dim);
        for (int i = 0; i < dim; ++i) dst[i] = bf16ToFp32(row[i]);
    } else if (emb->type == kGgmlTypeF32) {
        const auto* row = reinterpret_cast<const float*>(emb->data) + tid * static_cast<size_t>(dim);
        std::memcpy(dst, row, static_cast<size_t>(dim) * sizeof(float));
    }
}

inline float rowDotDispatch(
    const GgufTensorView* w,
    int row,
    const float* x,
    const BlockQ8_0* aBlocks,
    int inDim
) {
    const size_t r = static_cast<size_t>(row);
    switch (w->type) {
        case kGgmlTypeQ8_0: {
            const size_t blocksPerRow = static_cast<size_t>(inDim / 32);
            const auto* wBlocks = reinterpret_cast<const BlockQ8_0*>(w->data);
            return q8DotDispatch(wBlocks + r * blocksPerRow, aBlocks, static_cast<int64_t>(blocksPerRow));
        }
        case kGgmlTypeQ4_0: {
            const size_t blocksPerRow = static_cast<size_t>(inDim / 32);
            const auto* wBlocks = reinterpret_cast<const BlockQ4_0*>(w->data);
            return q4DotDispatch(wBlocks + r * blocksPerRow, aBlocks, static_cast<int64_t>(blocksPerRow));
        }
        case kGgmlTypeQ4_1: {
            const int blocksPerRow = inDim / 32;
            const auto* wBlocks = reinterpret_cast<const BlockQ4_1*>(w->data);
            return dotRowQ4_1(wBlocks + r * static_cast<size_t>(blocksPerRow), x, blocksPerRow);
        }
        case kGgmlTypeQ5_0: {
            const int blocksPerRow = inDim / 32;
            const auto* wBlocks = reinterpret_cast<const BlockQ5_0*>(w->data);
            return dotRowQ5_0(wBlocks + r * static_cast<size_t>(blocksPerRow), x, blocksPerRow);
        }
        case kGgmlTypeQ5_1: {
            const int blocksPerRow = inDim / 32;
            const auto* wBlocks = reinterpret_cast<const BlockQ5_1*>(w->data);
            return dotRowQ5_1(wBlocks + r * static_cast<size_t>(blocksPerRow), x, blocksPerRow);
        }
        case kGgmlTypeQ4_K: {
            const int sbPerRow = inDim / 256;
            const auto* wBlocks = reinterpret_cast<const BlockQ4_K*>(w->data);
            return q4KDotDispatch(wBlocks + r * static_cast<size_t>(sbPerRow), aBlocks, x, static_cast<int64_t>(sbPerRow));
        }
        case kGgmlTypeQ5_K: {
            const int sbPerRow = inDim / 256;
            const auto* wBlocks = reinterpret_cast<const BlockQ5_K*>(w->data);
            return dotRowQ5_K(wBlocks + r * static_cast<size_t>(sbPerRow), x, sbPerRow);
        }
        case kGgmlTypeQ6_K: {
            const int sbPerRow = inDim / 256;
            const auto* wBlocks = reinterpret_cast<const BlockQ6_K*>(w->data);
            return q6KDotDispatch(wBlocks + r * static_cast<size_t>(sbPerRow), aBlocks, x, static_cast<int64_t>(sbPerRow));
        }
        case kGgmlTypeF16: {
            const auto* wF16 = reinterpret_cast<const uint16_t*>(w->data) + r * static_cast<size_t>(inDim);
            return f16DotDispatch(wF16, x, static_cast<int64_t>(inDim));
        }
        case kGgmlTypeBF16: {
            const auto* wBf16 = reinterpret_cast<const uint16_t*>(w->data) + r * static_cast<size_t>(inDim);
            float sum = 0.0f;
            for (int c = 0; c < inDim; ++c) sum += bf16ToFp32(wBf16[c]) * x[c];
            return sum;
        }
        case kGgmlTypeF32: {
            const auto* wF32 = reinterpret_cast<const float*>(w->data) + r * static_cast<size_t>(inDim);
            return f32DotDispatch(wF32, x, static_cast<int64_t>(inDim));
        }
        default:
            return 0.0f;
    }
}

void matmulAsm(
    float* out,
    const float* x,
    const GgufTensorView* w,
    int inDim,
    int outDim,
    std::vector<BlockQ8_0>& qActBuf,
    AsmThreadPool* threadPool
) {
    if (!w || !w->data) return;

    const BlockQ8_0* aBlocks = nullptr;
    if (w->type == kGgmlTypeQ8_0 || w->type == kGgmlTypeQ4_0 ||
        w->type == kGgmlTypeQ4_K || w->type == kGgmlTypeQ6_K) {
        const int blocksPerRow = inDim / 32;
        if (static_cast<int>(qActBuf.size()) < blocksPerRow) {
            qActBuf.resize(static_cast<size_t>(blocksPerRow));
        }
        quantizeRowQ8_0(x, qActBuf.data(), inDim);
        aBlocks = qActBuf.data();
    }

    if (threadPool == nullptr) {
        for (int r = 0; r < outDim; ++r) {
            out[r] = rowDotDispatch(w, r, x, aBlocks, inDim);
        }
        return;
    }

    threadPool->parallelFor(outDim, [=](int rStart, int rEnd) {
        for (int r = rStart; r < rEnd; ++r) {
            out[r] = rowDotDispatch(w, r, x, aBlocks, inDim);
        }
    });
}

void addBiasIfPresent(float* dst, const GgufTensorView* bias, int n) {
    if (!bias || !bias->data) return;
    if (bias->type == kGgmlTypeF32) {
        const auto* b = reinterpret_cast<const float*>(bias->data);
        for (int i = 0; i < n; ++i) dst[i] += b[i];
    } else if (bias->type == kGgmlTypeF16) {
        const auto* b = reinterpret_cast<const uint16_t*>(bias->data);
        for (int i = 0; i < n; ++i) dst[i] += fp16ToFp32(b[i]);
    } else if (bias->type == kGgmlTypeBF16) {
        const auto* b = reinterpret_cast<const uint16_t*>(bias->data);
        for (int i = 0; i < n; ++i) dst[i] += bf16ToFp32(b[i]);
    }
}

bool parseGgufQ8Model(LlmAsmHandle* h, const std::string& path) {
    h->fd = open(path.c_str(), O_RDONLY);
    if (h->fd < 0) {
        h->diagnosticError = "Failed to open GGUF file at " + path;
        return false;
    }
    struct stat st{};
    if (fstat(h->fd, &st) != 0 || st.st_size <= 64) {
        h->diagnosticError = "GGUF file is empty or unreadable.";
        return false;
    }
    h->fileSize = static_cast<size_t>(st.st_size);
    h->mapped = static_cast<uint8_t*>(mmap(nullptr, h->fileSize, PROT_READ, MAP_PRIVATE, h->fd, 0));
    if (h->mapped == MAP_FAILED) {
        h->mapped = nullptr;
        h->diagnosticError = "POSIX mmap() failed for GGUF file.";
        return false;
    }

    BinaryReader r(h->mapped, h->fileSize);
    uint32_t magic = 0;
    uint32_t version = 0;
    uint64_t tensorCount = 0;
    uint64_t kvCount = 0;
    if (!r.read(magic) || magic != kGgufMagic || !r.read(version) || version < 2 || version > 3 ||
        !r.read(tensorCount) || !r.read(kvCount)) {
        h->diagnosticError = "Invalid GGUF v2/v3 header.";
        return false;
    }

    auto endsWith = [](const std::string& str, const char* suffix) -> bool {
        const size_t sLen = std::strlen(suffix);
        return str.size() >= sLen && str.compare(str.size() - sLen, sLen, suffix) == 0;
    };

    auto readIntArray = [&](std::vector<int>& out) -> bool {
        uint32_t elemType = 0;
        uint64_t count = 0;
        if (!r.read(elemType) || !r.read(count)) return false;
        out.resize(static_cast<size_t>(count), 0);
        for (uint64_t idx = 0; idx < count; ++idx) {
            int64_t val = 0;
            if (!readGgufInt(r, elemType, val)) return false;
            out[static_cast<size_t>(idx)] = static_cast<int>(val);
        }
        return true;
    };

    uint64_t alignment = 32;
    for (uint64_t i = 0; i < kvCount; ++i) {
        std::string key;
        uint32_t vtype = 0;
        if (!r.readString(key) || !r.read(vtype)) {
            h->diagnosticError = "Corrupt GGUF metadata entry.";
            return false;
        }
        if (key == "general.architecture" && vtype == 8) {
            r.readString(h->arch);
        } else if (key == "general.alignment") {
            int64_t v = 32;
            readGgufInt(r, vtype, v);
            if (v > 0) alignment = static_cast<uint64_t>(v);
        } else if (endsWith(key, ".block_count")) {
            int64_t v = 0; readGgufInt(r, vtype, v); h->nLayers = static_cast<int>(v);
        } else if (endsWith(key, ".embedding_length_per_layer_input")) {
            int64_t v = 0; readGgufInt(r, vtype, v); h->pleDim = static_cast<int>(v);
        } else if (endsWith(key, ".embedding_length")) {
            int64_t v = 0; readGgufInt(r, vtype, v); h->dim = static_cast<int>(v);
        } else if (endsWith(key, ".feed_forward_length")) {
            if (vtype == 9) {
                if (!readIntArray(h->layerFfnLengths)) return false;
                for (int fl : h->layerFfnLengths) {
                    if (fl > h->hiddenDim) h->hiddenDim = fl;
                }
            } else {
                int64_t v = 0; readGgufInt(r, vtype, v); h->hiddenDim = static_cast<int>(v);
            }
        } else if (endsWith(key, ".attention.head_count")) {
            int64_t v = 0; readGgufInt(r, vtype, v); h->nHeads = static_cast<int>(v);
        } else if (endsWith(key, ".attention.head_count_kv")) {
            if (vtype == 9) {
                if (!readIntArray(h->layerKvHeadCounts)) return false;
                if (!h->layerKvHeadCounts.empty()) h->nKvHeads = h->layerKvHeadCounts[0];
            } else {
                int64_t v = 0; readGgufInt(r, vtype, v); h->nKvHeads = static_cast<int>(v);
            }
        } else if (endsWith(key, ".attention.key_length_swa")) {
            int64_t v = 0; readGgufInt(r, vtype, v); h->headDimSwa = static_cast<int>(v);
        } else if (endsWith(key, ".attention.key_length")) {
            int64_t v = 0; readGgufInt(r, vtype, v); h->headDim = static_cast<int>(v);
        } else if (endsWith(key, ".attention.sliding_window")) {
            int64_t v = 0; readGgufInt(r, vtype, v); h->slidingWindow = static_cast<int>(v);
        } else if (endsWith(key, ".attention.sliding_window_pattern") && vtype == 9) {
            uint32_t elemType = 0;
            uint64_t count = 0;
            if (!r.read(elemType) || !r.read(count)) return false;
            h->slidingPattern.resize(static_cast<size_t>(count), false);
            for (uint64_t idx = 0; idx < count; ++idx) {
                if (elemType == 7) {
                    uint8_t bv = 0;
                    if (!r.read(bv)) return false;
                    h->slidingPattern[static_cast<size_t>(idx)] = (bv != 0);
                } else {
                    int64_t iv = 0;
                    if (!readGgufInt(r, elemType, iv)) return false;
                    h->slidingPattern[static_cast<size_t>(idx)] = (iv != 0);
                }
            }
        } else if (endsWith(key, ".attention.shared_kv_layers")) {
            int64_t v = 0; readGgufInt(r, vtype, v); h->nSharedKvLayers = static_cast<int>(v);
        } else if (endsWith(key, ".attention.k_eq_v") && vtype == 7) {
            uint8_t b = 0;
            if (r.read(b)) h->kEqVGlobal = (b != 0);
        } else if (endsWith(key, ".attention.layer_norm_rms_epsilon")) {
            readGgufFloat(r, vtype, h->rmsEps);
        } else if (endsWith(key, ".rope.freq_base_swa")) {
            readGgufFloat(r, vtype, h->ropeThetaSwa);
        } else if (endsWith(key, ".rope.freq_base")) {
            readGgufFloat(r, vtype, h->ropeTheta);
        } else if (endsWith(key, ".rope.dimension_count_swa")) {
            int64_t v = 0; readGgufInt(r, vtype, v); h->ropeDimSwa = static_cast<int>(v);
        } else if (endsWith(key, ".rope.dimension_count")) {
            int64_t v = 0; readGgufInt(r, vtype, v); h->ropeDimGlobal = static_cast<int>(v);
        } else if (endsWith(key, ".final_logit_softcapping")) {
            readGgufFloat(r, vtype, h->finalLogitSoftcap);
        } else if (key == "tokenizer.ggml.model" && vtype == 8) {
            r.readString(h->tokenizerModel);
        } else if (key == "tokenizer.ggml.add_bos_token" && vtype == 7) {
            uint8_t b = 0;
            if (r.read(b)) h->addBosToken = (b != 0);
        } else if (key == "tokenizer.ggml.bos_token_id") {
            int64_t v = 0; readGgufInt(r, vtype, v); h->bosTokenId = static_cast<int>(v);
        } else if (key == "tokenizer.ggml.eos_token_id") {
            int64_t v = 0; readGgufInt(r, vtype, v); h->eosTokenId = static_cast<int>(v);
        } else if (key == "tokenizer.ggml.tokens" && vtype == 9) {
            uint32_t elemType = 0;
            uint64_t count = 0;
            if (!r.read(elemType) || !r.read(count) || elemType != 8) {
                h->diagnosticError = "Unsupported GGUF tokenizer.ggml.tokens encoding.";
                return false;
            }
            h->vocab.resize(static_cast<size_t>(count));
            h->tokenToId.reserve(static_cast<size_t>(count));
            for (uint64_t t = 0; t < count; ++t) {
                if (!r.readString(h->vocab[static_cast<size_t>(t)])) return false;
                const std::string& tok = h->vocab[static_cast<size_t>(t)];
                h->tokenToId[tok] = static_cast<int>(t);
                if (tok == "<|im_end|>") {
                    h->imEndTokenId = static_cast<int>(t);
                } else if (tok == "<|endoftext|>" || tok == "<|eot_id|>") {
                    h->eotTokenId = static_cast<int>(t);
                } else if (tok == "<end_of_turn>") {
                    h->endOfTurnTokenId = static_cast<int>(t);
                } else if (tok == "<turn|>") {
                    h->turnEndTokenId = static_cast<int>(t);
                }
            }
            h->vocabSize = static_cast<int>(count);
        } else if (key == "tokenizer.ggml.scores" && vtype == 9) {
            uint32_t elemType = 0;
            uint64_t count = 0;
            if (!r.read(elemType) || !r.read(count)) {
                h->diagnosticError = "Unsupported GGUF tokenizer.ggml.scores encoding.";
                return false;
            }
            h->tokenScores.resize(static_cast<size_t>(count), 0.0f);
            for (uint64_t t = 0; t < count; ++t) {
                float sc = 0.0f;
                if (!readGgufFloat(r, elemType, sc)) return false;
                h->tokenScores[static_cast<size_t>(t)] = sc;
            }
        } else if (key == "tokenizer.ggml.token_type" && vtype == 9) {
            uint32_t elemType = 0;
            uint64_t count = 0;
            if (!r.read(elemType) || !r.read(count)) {
                h->diagnosticError = "Unsupported GGUF tokenizer.ggml.token_type encoding.";
                return false;
            }
            h->tokenTypes.resize(static_cast<size_t>(count), 1);
            for (uint64_t t = 0; t < count; ++t) {
                int64_t tv = 1;
                if (!readGgufInt(r, elemType, tv)) return false;
                h->tokenTypes[static_cast<size_t>(t)] = static_cast<int32_t>(tv);
            }
        } else if (key == "tokenizer.ggml.merges" && vtype == 9) {
            uint32_t elemType = 0;
            uint64_t count = 0;
            if (!r.read(elemType) || !r.read(count) || elemType != 8) {
                h->diagnosticError = "Unsupported GGUF tokenizer.ggml.merges encoding.";
                return false;
            }
            h->mergeRanks.reserve(static_cast<size_t>(count));
            std::string entry;
            for (uint64_t m = 0; m < count; ++m) {
                if (!r.readString(entry)) return false;
                const size_t sp = entry.find(' ');
                if (sp != std::string::npos) {
                    std::string keyPair = entry.substr(0, sp);
                    keyPair.push_back('\x01');
                    keyPair.append(entry, sp + 1, entry.size() - (sp + 1));
                    h->mergeRanks.emplace(std::move(keyPair), static_cast<int>(m));
                }
            }
        } else {
            if (!skipGgufValue(r, vtype)) {
                h->diagnosticError = "Unsupported GGUF metadata value type for key " + key;
                return false;
            }
        }
    }

    if (h->nLayers <= 0 || h->dim <= 0 || h->nHeads <= 0 || h->vocabSize <= 0) {
        h->diagnosticError = "Missing core transformer hyperparameters in GGUF metadata.";
        return false;
    }
    if (h->nKvHeads <= 0) h->nKvHeads = h->nHeads;
    if (h->headDim <= 0) h->headDim = h->dim / h->nHeads;

    h->isGemma4 = (h->arch == "gemma4");
    h->isGemma = (h->arch == "gemma" || h->arch == "gemma2" || h->arch == "gemma3" || h->isGemma4);

    // Auto-detect prompt template from GGUF vocabulary (Gemma 4 uses <|turn>/<turn|>)
    if (h->tokenToId.find("<|turn>") != h->tokenToId.end() &&
        h->tokenToId.find("<turn|>") != h->tokenToId.end()) {
        h->promptFormat = kPromptGemma4;
    } else if (h->tokenToId.find("<|start_header_id|>") != h->tokenToId.end() &&
               h->tokenToId.find("<|eot_id|>") != h->tokenToId.end()) {
        h->promptFormat = kPromptLlama3;
    } else if (h->tokenToId.find("<start_of_turn>") != h->tokenToId.end() &&
               h->tokenToId.find("<end_of_turn>") != h->tokenToId.end()) {
        h->promptFormat = kPromptGemma;
    } else {
        h->promptFormat = kPromptChatMl;
    }

    // Index special/control tokens for exact pre-tokenization matching
    for (int t = 0; t < h->vocabSize; ++t) {
        const std::string& tok = h->vocab[static_cast<size_t>(t)];
        const bool isControlType =
            static_cast<size_t>(t) < h->tokenTypes.size() &&
            (h->tokenTypes[static_cast<size_t>(t)] == 3 || h->tokenTypes[static_cast<size_t>(t)] == 4);
        const bool isNamedSpecial =
            tok.size() >= 4 && tok[0] == '<' && tok.back() == '>' &&
            (tok == "<|im_start|>" || tok == "<|im_end|>" || tok == "<|endoftext|>" ||
             tok == "<|start_header_id|>" || tok == "<|end_header_id|>" ||
             tok == "<|eot_id|>" || tok == "<|begin_of_text|>" || tok == "<|end_of_text|>" ||
             tok == "<start_of_turn>" || tok == "<end_of_turn>" ||
             tok == "<|turn>" || tok == "<turn|>" ||
             tok == "<|channel>" || tok == "<channel|>" ||
             tok == "<|thought>" || tok == "</|thought>" || tok == "<|think|>" ||
             tok == "<bos>" || tok == "<eos>" ||
             tok == "<think>" || tok == "</think>");
        if ((isControlType || isNamedSpecial) && !tok.empty()) {
            h->specialTokens.emplace_back(tok, t);
        }
    }
    std::sort(
        h->specialTokens.begin(),
        h->specialTokens.end(),
        [](const auto& a, const auto& b) { return a.first.size() > b.first.size(); }
    );

    // Llama / Mistral / SmolLM2 use interleaved RoPE; Qwen2 / Qwen3 / Gemma / Phi3 use NeoX split-half RoPE
    h->useNeoxRope = (h->arch == "qwen2" || h->arch == "qwen3" || h->arch == "qwen35" ||
                      h->isGemma || h->arch == "phi3" || h->arch == "starcoder2");

    auto isSupportedType = [](uint32_t t) -> bool {
        return t == kGgmlTypeF32 || t == kGgmlTypeF16 || t == kGgmlTypeBF16 ||
               t == kGgmlTypeQ4_0 || t == kGgmlTypeQ4_1 || t == kGgmlTypeQ5_0 ||
               t == kGgmlTypeQ5_1 || t == kGgmlTypeQ8_0 || t == kGgmlTypeQ4_K ||
               t == kGgmlTypeQ5_K || t == kGgmlTypeQ6_K;
    };

    bool seenQ4K = false;
    bool seenQ4_0 = false;
    bool seenQ6K = false;
    bool seenQ8_0 = false;
    bool seenBF16 = false;

    std::vector<GgufTensorView> parsedTensors;
    parsedTensors.reserve(static_cast<size_t>(tensorCount));
    for (uint64_t i = 0; i < tensorCount; ++i) {
        GgufTensorView tv;
        uint32_t nDims = 0;
        if (!r.readString(tv.name) || !r.read(nDims)) {
            h->diagnosticError = "Corrupt tensor descriptor table in GGUF.";
            return false;
        }
        tv.dims.resize(nDims);
        for (uint32_t d = 0; d < nDims; ++d) {
            if (!r.read(tv.dims[d])) return false;
        }
        if (!r.read(tv.type) || !r.read(tv.offset)) return false;
        if (!isSupportedType(tv.type)) {
            h->diagnosticError =
                "Unsupported GGML tensor type " + std::to_string(tv.type) + " on " + tv.name +
                ". Supported: Q4_K, Q6_K, Q5_K, Q4_0, Q4_1, Q5_0, Q5_1, Q8_0, BF16, F16, F32.";
            return false;
        }
        if (tv.type == kGgmlTypeQ4_K) seenQ4K = true;
        else if (tv.type == kGgmlTypeQ4_0) seenQ4_0 = true;
        else if (tv.type == kGgmlTypeQ6_K) seenQ6K = true;
        else if (tv.type == kGgmlTypeQ8_0) seenQ8_0 = true;
        else if (tv.type == kGgmlTypeBF16) seenBF16 = true;

        parsedTensors.push_back(std::move(tv));
    }

    h->quantLabel = (seenQ4K || (seenQ4_0 && seenQ6K))
        ? "Q4_K_M"
        : (seenQ4_0 ? "Q4_0" : (seenQ8_0 ? "Q8_0" : (seenBF16 ? "BF16/F16" : "F16/F32")));

    const size_t dataStart = ((r.pos() + alignment - 1) / alignment) * alignment;
    for (auto& tv : parsedTensors) {
        const size_t absOff = dataStart + static_cast<size_t>(tv.offset);
        if (absOff >= h->fileSize) {
            h->diagnosticError = "Tensor offset out of file bounds: " + tv.name;
            return false;
        }
        tv.data = h->mapped + absOff;
        h->tensors[tv.name] = std::move(tv);
    }

    auto findTensor = [&](const std::string& name) -> const GgufTensorView* {
        auto it = h->tensors.find(name);
        return it != h->tensors.end() ? &it->second : nullptr;
    };

    h->tokenEmbd = findTensor("token_embd.weight");
    h->outputNorm = findTensor("output_norm.weight");
    h->outputWeight = findTensor("output.weight");
    if (!h->outputWeight) h->outputWeight = h->tokenEmbd; // Tied embeddings (Qwen3 / Gemma 4)

    if (!h->tokenEmbd || !h->outputNorm || !h->outputWeight) {
        h->diagnosticError = "Missing token_embd.weight or output_norm.weight in GGUF.";
        return false;
    }

    // Gemma 4 global Per-Layer Embedding (PLE) tensors — streamed zero-copy from mmap
    h->perLayerTokenEmbd = findTensor("per_layer_token_embd.weight");
    h->perLayerModelProj = findTensor("per_layer_model_proj.weight");
    h->perLayerProjNorm = findTensor("per_layer_proj_norm.weight");
    if (h->perLayerTokenEmbd != nullptr) {
        h->isGemma4 = true;
        h->isGemma = true;
        if (h->pleDim <= 0 && h->perLayerProjNorm != nullptr && !h->perLayerProjNorm->dims.empty()) {
            h->pleDim = static_cast<int>(h->perLayerProjNorm->dims[0]);
        }
    }

    h->layers.resize(static_cast<size_t>(h->nLayers));
    int slidingCount = 0;
    int globalCount = 0;
    int sharedKvCount = 0;
    int pleLayerCount = 0;
    int kEqVLayerCount = 0;
    int lastSwaSource = -1;
    int lastGlobalSource = -1;
    const int firstSharedIdx = (h->nSharedKvLayers > 0 && h->nSharedKvLayers < h->nLayers)
        ? (h->nLayers - h->nSharedKvLayers)
        : h->nLayers;

    h->maxHeadDim = h->headDim;
    h->maxHiddenDim = h->hiddenDim;
    size_t totalKvElems = 0;

    for (int l = 0; l < h->nLayers; ++l) {
        const std::string p = "blk." + std::to_string(l) + ".";
        auto& lw = h->layers[static_cast<size_t>(l)];
        lw.attnNorm = findTensor(p + "attn_norm.weight");
        lw.attnPostNorm = findTensor(p + "attn_post_norm.weight");
        lw.wq = findTensor(p + "attn_q.weight");
        lw.wk = findTensor(p + "attn_k.weight");
        lw.wv = findTensor(p + "attn_v.weight");
        lw.wo = findTensor(p + "attn_output.weight");
        lw.bq = findTensor(p + "attn_q.bias");
        lw.bk = findTensor(p + "attn_k.bias");
        lw.bv = findTensor(p + "attn_v.bias");
        lw.qNorm = findTensor(p + "attn_q_norm.weight");
        lw.kNorm = findTensor(p + "attn_k_norm.weight");
        lw.ffnNorm = findTensor(p + "ffn_norm.weight");
        lw.ffnPostNorm = findTensor(p + "ffn_post_norm.weight");
        lw.wGate = findTensor(p + "ffn_gate.weight");
        lw.wUp = findTensor(p + "ffn_up.weight");
        lw.wDown = findTensor(p + "ffn_down.weight");
        lw.inpGate = findTensor(p + "inp_gate.weight");
        lw.pleProj = findTensor(p + "proj.weight");
        lw.plePostNorm = findTensor(p + "post_norm.weight");
        lw.layerOutScale = findTensor(p + "layer_output_scale.weight");
        if (!lw.layerOutScale) lw.layerOutScale = findTensor(p + "layer_output_scale");

        if (!lw.attnNorm || !lw.wq || !lw.wo || !lw.ffnNorm || !lw.wGate || !lw.wUp || !lw.wDown) {
            h->diagnosticError = "Missing required layer tensors at blk." + std::to_string(l);
            return false;
        }

        if (l < static_cast<int>(h->slidingPattern.size())) {
            lw.isSliding = h->slidingPattern[static_cast<size_t>(l)];
        } else if (h->isGemma4) {
            lw.isSliding = ((l + 1) % 5 != 0) && (l != h->nLayers - 1);
        } else {
            lw.isSliding = false;
        }
        if (lw.isSliding) ++slidingCount;
        else ++globalCount;

        // Derive exact per-layer headDim from tensor shapes (handles Gemma 4 256 SWA vs 512 global)
        if (lw.qNorm != nullptr && !lw.qNorm->dims.empty() && lw.qNorm->dims[0] > 0) {
            lw.headDim = static_cast<int>(lw.qNorm->dims[0]);
        } else if (lw.wq->dims.size() >= 2 && lw.wq->dims[1] > 0) {
            lw.headDim = static_cast<int>(lw.wq->dims[1]) / h->nHeads;
        } else {
            lw.headDim = (lw.isSliding && h->headDimSwa > 0) ? h->headDimSwa : h->headDim;
        }
        if (lw.headDim <= 0) lw.headDim = h->headDim;
        if (lw.headDim > h->maxHeadDim) h->maxHeadDim = lw.headDim;

        // Derive exact per-layer FFN width (handles Gemma 4 use_double_wide_mlp on shared layers)
        if (lw.wGate->dims.size() >= 2 && lw.wGate->dims[1] > 0) {
            lw.ffnDim = static_cast<int>(lw.wGate->dims[1]);
        } else if (l < static_cast<int>(h->layerFfnLengths.size()) && h->layerFfnLengths[static_cast<size_t>(l)] > 0) {
            lw.ffnDim = h->layerFfnLengths[static_cast<size_t>(l)];
        } else {
            lw.ffnDim = h->hiddenDim;
        }
        if (lw.ffnDim > h->maxHiddenDim) h->maxHiddenDim = lw.ffnDim;

        // Shared KV layer detection (Gemma 4 layers 15..34 reuse last non-shared same-type KV)
        lw.isKvShared = (lw.wk == nullptr) || (h->isGemma4 && l >= firstSharedIdx);
        if (lw.isKvShared) {
            lw.kvSourceLayer = lw.isSliding ? lastSwaSource : lastGlobalSource;
            if (lw.kvSourceLayer < 0) {
                lw.kvSourceLayer = std::max(lastSwaSource, lastGlobalSource);
            }
            if (lw.kvSourceLayer < 0) {
                h->diagnosticError = "Shared KV layer blk." + std::to_string(l) + " has no preceding KV source.";
                return false;
            }
            const auto& src = h->layers[static_cast<size_t>(lw.kvSourceLayer)];
            lw.kvHeads = src.kvHeads;
            lw.kvCacheOffset = src.kvCacheOffset;
            ++sharedKvCount;
        } else {
            if (lw.wk == nullptr) {
                h->diagnosticError = "Missing attn_k.weight at non-shared blk." + std::to_string(l);
                return false;
            }
            if (lw.wk->dims.size() >= 2 && lw.wk->dims[1] > 0 && lw.headDim > 0) {
                lw.kvHeads = std::max(1, static_cast<int>(lw.wk->dims[1]) / lw.headDim);
            } else if (l < static_cast<int>(h->layerKvHeadCounts.size()) && h->layerKvHeadCounts[static_cast<size_t>(l)] > 0) {
                lw.kvHeads = h->layerKvHeadCounts[static_cast<size_t>(l)];
            } else {
                lw.kvHeads = h->nKvHeads;
            }
            lw.kEqV = (lw.wv == nullptr) || (h->kEqVGlobal && !lw.isSliding);
            if (!lw.kEqV && lw.wv == nullptr) {
                h->diagnosticError = "Missing attn_v.weight at blk." + std::to_string(l);
                return false;
            }
            if (lw.kEqV) ++kEqVLayerCount;

            lw.kvSourceLayer = l;
            lw.kvCacheOffset = totalKvElems;
            totalKvElems += static_cast<size_t>(h->nCtx) * static_cast<size_t>(lw.kvHeads * lw.headDim);
            if (lw.isSliding) lastSwaSource = l;
            else lastGlobalSource = l;
        }

        if (lw.inpGate && lw.pleProj) ++pleLayerCount;
    }

    const int maxQDim = h->nHeads * h->maxHeadDim;
    int maxKvDim = h->nKvHeads * h->maxHeadDim;
    for (const auto& lw : h->layers) {
        maxKvDim = std::max(maxKvDim, lw.kvHeads * lw.headDim);
    }

    h->x.assign(static_cast<size_t>(h->dim), 0.0f);
    h->xb.assign(static_cast<size_t>(std::max(h->dim, maxQDim)), 0.0f);
    h->xb2.assign(static_cast<size_t>(h->dim), 0.0f);
    h->q.assign(static_cast<size_t>(maxQDim), 0.0f);
    h->k.assign(static_cast<size_t>(maxKvDim), 0.0f);
    h->v.assign(static_cast<size_t>(maxKvDim), 0.0f);
    h->att.assign(static_cast<size_t>(h->nHeads) * static_cast<size_t>(h->nCtx), 0.0f);
    h->hb.assign(static_cast<size_t>(h->maxHiddenDim), 0.0f);
    h->hb2.assign(static_cast<size_t>(h->maxHiddenDim), 0.0f);
    h->logits.assign(static_cast<size_t>(h->vocabSize), 0.0f);
    h->normTmp.assign(static_cast<size_t>(std::max({h->dim, h->maxHeadDim, std::max(1, h->pleDim)})), 0.0f);
    h->qActBuf.resize(static_cast<size_t>(std::max({h->dim, h->maxHiddenDim, maxQDim}) / 32 + 2));

    if (h->pleDim > 0 && h->perLayerTokenEmbd != nullptr) {
        const size_t totalPle = static_cast<size_t>(h->nLayers) * static_cast<size_t>(h->pleDim);
        h->pleTokBuf.assign(totalPle, 0.0f);
        h->pleProjBuf.assign(totalPle, 0.0f);
        h->pleGateBuf.assign(static_cast<size_t>(h->pleDim), 0.0f);
    }

    h->keyCache.assign(totalKvElems, 0.0f);
    h->valueCache.assign(totalKvElems, 0.0f);
    h->cachedTokens.clear();
    h->threadPool = std::make_unique<AsmThreadPool>(h->nThreads);

    const char* fmtName =
        h->promptFormat == kPromptGemma4 ? "gemma4(<|turn>)" :
        h->promptFormat == kPromptGemma ? "gemma(<start_of_turn>)" :
        h->promptFormat == kPromptLlama3 ? "llama3(<|start_header_id|>)" : "chatml(<|im_start|>)";

    const size_t kvMb = (totalKvElems * sizeof(float) * 2) / (1024 * 1024);
    h->modelDiagSummary =
        "Arch: " + h->arch + " | Quant: " + h->quantLabel + " | Template: " + fmtName +
        " | Ctx: " + std::to_string(h->nCtx) + " | Threads: " + std::to_string(h->threadPool->size()) +
        "\nLayers: " + std::to_string(h->nLayers) + " (sliding=" + std::to_string(slidingCount) +
        ", global=" + std::to_string(globalCount) + ", sharedKV=" + std::to_string(sharedKvCount) +
        ", kEqV=" + std::to_string(kEqVLayerCount) + ", ple=" + std::to_string(pleLayerCount) + ")" +
        "\nDims: d=" + std::to_string(h->dim) + ", ffnMax=" + std::to_string(h->maxHiddenDim) +
        ", heads=" + std::to_string(h->nHeads) + "/" + std::to_string(h->nKvHeads) +
        ", headDim(swa/glob)=" + std::to_string(h->headDimSwa > 0 ? h->headDimSwa : h->headDim) +
        "/" + std::to_string(h->headDim) + ", pleDim=" + std::to_string(h->pleDim) +
        "\nRoPE: theta(swa/glob)=" + std::to_string(static_cast<int>(h->ropeThetaSwa)) + "/" +
        std::to_string(static_cast<int>(h->ropeTheta)) + ", swaWin=" + std::to_string(h->slidingWindow) +
        ", softcap=" + std::to_string(static_cast<int>(h->finalLogitSoftcap)) +
        ", KV_RAM=" + std::to_string(kvMb) + "MB, vocab=" + std::to_string(h->vocabSize) +
        ", merges=" + std::to_string(h->mergeRanks.size());

    ASM_LOGI(
        "ARM64 llm.asm loaded %s: %s",
        path.c_str(), h->modelDiagSummary.c_str()
    );
    return true;
}

void forwardTokenAsm(LlmAsmHandle* h, int tokenId, int pos, bool computeLogits) {
    const int dim = h->dim;
    AsmThreadPool* pool = h->threadPool.get();

    lookupEmbeddingRow(h->tokenEmbd, tokenId, h->x.data(), dim);
    if (h->isGemma) {
        const float embScale = std::sqrt(static_cast<float>(dim));
        for (int i = 0; i < dim; ++i) h->x[i] *= embScale;
    }

    // Gemma 4 Per-Layer Embeddings (PLE): mmap-streamed lookup + global model projection
    const bool hasPle = (h->pleDim > 0 && h->perLayerTokenEmbd != nullptr);
    if (hasPle) {
        const int totalPle = h->nLayers * h->pleDim;
        lookupEmbeddingRow(h->perLayerTokenEmbd, tokenId, h->pleTokBuf.data(), totalPle);
        const float pleScale = std::sqrt(static_cast<float>(h->pleDim));
        for (int i = 0; i < totalPle; ++i) h->pleTokBuf[i] *= pleScale;

        if (h->perLayerModelProj != nullptr) {
            matmulAsm(h->pleProjBuf.data(), h->x.data(), h->perLayerModelProj, dim, totalPle, h->qActBuf, pool);
            const float invSqrtDim = 1.0f / std::sqrt(static_cast<float>(dim));
            for (int i = 0; i < totalPle; ++i) h->pleProjBuf[i] *= invSqrtDim;
            if (h->perLayerProjNorm != nullptr) {
                loadVectorF32(h->perLayerProjNorm, h->normTmp.data(), h->pleDim);
                for (int l = 0; l < h->nLayers; ++l) {
                    float* slice = h->pleProjBuf.data() + l * h->pleDim;
                    rmsNormDispatch(slice, slice, h->normTmp.data(), h->pleDim, h->rmsEps);
                }
            }
            constexpr float kInvSqrt2 = 0.7071067811865475f;
            for (int i = 0; i < totalPle; ++i) {
                h->pleTokBuf[i] = (h->pleProjBuf[i] + h->pleTokBuf[i]) * kInvSqrt2;
            }
        }
    }

    for (int l = 0; l < h->nLayers; ++l) {
        const auto& lw = h->layers[static_cast<size_t>(l)];
        const int lHeadDim = lw.headDim;
        const int lKvHeads = lw.kvHeads;
        const int qDim = h->nHeads * lHeadDim;
        const int kvDim = lKvHeads * lHeadDim;
        const int kvMul = std::max(1, h->nHeads / std::max(1, lKvHeads));

        loadVectorF32(lw.attnNorm, h->normTmp.data(), dim);
        rmsNormDispatch(h->xb.data(), h->x.data(), h->normTmp.data(), dim, h->rmsEps);

        matmulAsm(h->q.data(), h->xb.data(), lw.wq, dim, qDim, h->qActBuf, pool);
        addBiasIfPresent(h->q.data(), lw.bq, qDim);

        if (lw.qNorm != nullptr) {
            loadVectorF32(lw.qNorm, h->normTmp.data(), lHeadDim);
            for (int hd = 0; hd < h->nHeads; ++hd) {
                float* qh = h->q.data() + hd * lHeadDim;
                rmsNormDispatch(qh, qh, h->normTmp.data(), lHeadDim, h->rmsEps);
            }
        }

        // Layer-aware RoPE (standard interleaved / NeoX split-half / Gemma 4 proportional RoPE)
        const float theta = (h->isGemma4 && lw.isSliding) ? h->ropeThetaSwa : h->ropeTheta;
        int rotDim = lHeadDim;
        if (h->isGemma4) {
            if (lw.isSliding) {
                if (h->ropeDimSwa > 0 && h->ropeDimSwa <= lHeadDim) rotDim = h->ropeDimSwa;
            } else {
                if (h->ropeDimGlobal > 0 && h->ropeDimGlobal < lHeadDim) {
                    rotDim = h->ropeDimGlobal;
                } else {
                    rotDim = std::max(2, lHeadDim / 4); // Proportional RoPE (partial_rotary_factor = 0.25)
                }
            }
        }
        const int rotHalf = rotDim / 2;
        const float freqDenom = static_cast<float>(h->isGemma4 ? lHeadDim : rotDim);

        auto applyRopeVec = [&](float* vec, int nHeadsVec) {
            for (int i = 0; i < rotHalf; ++i) {
                const float freq = 1.0f / std::pow(theta, static_cast<float>(2 * i) / freqDenom);
                const float val = static_cast<float>(pos) * freq;
                const float fcr = std::cos(val);
                const float fci = std::sin(val);
                const int i0 = h->useNeoxRope ? i : (2 * i);
                const int i1 = h->useNeoxRope ? (i + rotHalf) : (2 * i + 1);
                for (int hd = 0; hd < nHeadsVec; ++hd) {
                    float* vh = vec + hd * lHeadDim;
                    const float v0 = vh[i0];
                    const float v1 = vh[i1];
                    vh[i0] = v0 * fcr - v1 * fci;
                    vh[i1] = v0 * fci + v1 * fcr;
                }
            }
        };

        applyRopeVec(h->q.data(), h->nHeads);

        const size_t layerCacheOff = lw.kvCacheOffset;
        if (!lw.isKvShared) {
            matmulAsm(h->k.data(), h->xb.data(), lw.wk, dim, kvDim, h->qActBuf, pool);
            addBiasIfPresent(h->k.data(), lw.bk, kvDim);

            if (lw.wv != nullptr && !lw.kEqV) {
                matmulAsm(h->v.data(), h->xb.data(), lw.wv, dim, kvDim, h->qActBuf, pool);
                addBiasIfPresent(h->v.data(), lw.bv, kvDim);
            } else {
                // Gemma 4 global K=V projection sharing (before K-norm & RoPE)
                std::memcpy(h->v.data(), h->k.data(), static_cast<size_t>(kvDim) * sizeof(float));
            }

            if (lw.kNorm != nullptr) {
                loadVectorF32(lw.kNorm, h->normTmp.data(), lHeadDim);
                for (int hd = 0; hd < lKvHeads; ++hd) {
                    float* kh = h->k.data() + hd * lHeadDim;
                    rmsNormDispatch(kh, kh, h->normTmp.data(), lHeadDim, h->rmsEps);
                }
            }
            if (h->isGemma4) {
                // Gemma 4 applies weightless RMSNorm to V heads alongside Q/K norms
                for (int hd = 0; hd < lKvHeads; ++hd) {
                    float* vh = h->v.data() + hd * lHeadDim;
                    rmsNormUnitWeight(vh, vh, lHeadDim, h->rmsEps);
                }
            }

            applyRopeVec(h->k.data(), lKvHeads);

            float* kPos = h->keyCache.data() + layerCacheOff + static_cast<size_t>(pos) * static_cast<size_t>(kvDim);
            float* vPos = h->valueCache.data() + layerCacheOff + static_cast<size_t>(pos) * static_cast<size_t>(kvDim);
            std::memcpy(kPos, h->k.data(), static_cast<size_t>(kvDim) * sizeof(float));
            std::memcpy(vPos, h->v.data(), static_cast<size_t>(kvDim) * sizeof(float));
        }

        const int tStart = (lw.isSliding && h->slidingWindow > 0)
            ? std::max(0, pos - h->slidingWindow + 1)
            : 0;
        // Gemma 4 uses attention_scaling = 1.0 because Q/K/V are RMS-normalized
        const float attnScale = h->isGemma4 ? 1.0f : (1.0f / std::sqrt(static_cast<float>(lHeadDim)));

        for (int hd = 0; hd < h->nHeads; ++hd) {
            const float* qh = h->q.data() + hd * lHeadDim;
            float* attRow = h->att.data() + static_cast<size_t>(hd) * static_cast<size_t>(h->nCtx);
            const int kvHead = hd / kvMul;

            float maxScore = -1e30f;
            for (int t = tStart; t <= pos; ++t) {
                const float* kh =
                    h->keyCache.data() + layerCacheOff + static_cast<size_t>(t) * static_cast<size_t>(kvDim) + kvHead * lHeadDim;
                const float score = f32DotDispatch(qh, kh, static_cast<int64_t>(lHeadDim)) * attnScale;
                attRow[t] = score;
                if (score > maxScore) maxScore = score;
            }

            float sumExp = 0.0f;
            for (int t = tStart; t <= pos; ++t) {
                attRow[t] = std::exp(attRow[t] - maxScore);
                sumExp += attRow[t];
            }
            const float invSum = 1.0f / std::max(1e-20f, sumExp);
            for (int t = tStart; t <= pos; ++t) attRow[t] *= invSum;

            float* xbHead = h->xb.data() + hd * lHeadDim;
            std::memset(xbHead, 0, static_cast<size_t>(lHeadDim) * sizeof(float));
            for (int t = tStart; t <= pos; ++t) {
                const float a = attRow[t];
                const float* vh =
                    h->valueCache.data() + layerCacheOff + static_cast<size_t>(t) * static_cast<size_t>(kvDim) + kvHead * lHeadDim;
                for (int i = 0; i < lHeadDim; ++i) xbHead[i] += a * vh[i];
            }
        }

        matmulAsm(h->xb2.data(), h->xb.data(), lw.wo, qDim, dim, h->qActBuf, pool);
        if (lw.attnPostNorm != nullptr) {
            loadVectorF32(lw.attnPostNorm, h->normTmp.data(), dim);
            rmsNormDispatch(h->xb2.data(), h->xb2.data(), h->normTmp.data(), dim, h->rmsEps);
        }
        for (int i = 0; i < dim; ++i) h->x[i] += h->xb2[i];

        loadVectorF32(lw.ffnNorm, h->normTmp.data(), dim);
        rmsNormDispatch(h->xb.data(), h->x.data(), h->normTmp.data(), dim, h->rmsEps);

        const int lFfn = lw.ffnDim;
        matmulAsm(h->hb.data(), h->xb.data(), lw.wGate, dim, lFfn, h->qActBuf, pool);
        matmulAsm(h->hb2.data(), h->xb.data(), lw.wUp, dim, lFfn, h->qActBuf, pool);
        if (h->isGemma) {
            for (int i = 0; i < lFfn; ++i) h->hb[i] = geluTanh(h->hb[i]);
        } else {
            for (int i = 0; i < lFfn; ++i) {
                const float g = h->hb[i];
                h->hb[i] = g / (1.0f + std::exp(-g));
            }
        }
        vecMulDispatch(h->hb.data(), h->hb.data(), h->hb2.data(), lFfn);
        matmulAsm(h->xb2.data(), h->hb.data(), lw.wDown, lFfn, dim, h->qActBuf, pool);
        if (lw.ffnPostNorm != nullptr) {
            loadVectorF32(lw.ffnPostNorm, h->normTmp.data(), dim);
            rmsNormDispatch(h->xb2.data(), h->xb2.data(), h->normTmp.data(), dim, h->rmsEps);
        }
        for (int i = 0; i < dim; ++i) h->x[i] += h->xb2[i];

        // Gemma 4 Per-Layer Embedding (PLE) gated residual injection
        if (hasPle && lw.inpGate != nullptr && lw.pleProj != nullptr) {
            matmulAsm(h->pleGateBuf.data(), h->x.data(), lw.inpGate, dim, h->pleDim, h->qActBuf, pool);
            const float* pleSlice = h->pleTokBuf.data() + l * h->pleDim;
            for (int i = 0; i < h->pleDim; ++i) {
                h->pleGateBuf[i] = geluTanh(h->pleGateBuf[i]) * pleSlice[i];
            }
            matmulAsm(h->xb2.data(), h->pleGateBuf.data(), lw.pleProj, h->pleDim, dim, h->qActBuf, pool);
            if (lw.plePostNorm != nullptr) {
                loadVectorF32(lw.plePostNorm, h->normTmp.data(), dim);
                rmsNormDispatch(h->xb2.data(), h->xb2.data(), h->normTmp.data(), dim, h->rmsEps);
            }
            for (int i = 0; i < dim; ++i) h->x[i] += h->xb2[i];
        }

        if (lw.layerOutScale != nullptr) {
            const float outScale = loadScalarF32(lw.layerOutScale, 1.0f);
            for (int i = 0; i < dim; ++i) h->x[i] *= outScale;
        }
    }

    if (computeLogits) {
        loadVectorF32(h->outputNorm, h->normTmp.data(), dim);
        rmsNormDispatch(h->xb.data(), h->x.data(), h->normTmp.data(), dim, h->rmsEps);
        matmulAsm(h->logits.data(), h->xb.data(), h->outputWeight, dim, h->vocabSize, h->qActBuf, pool);
        if (h->finalLogitSoftcap > 0.0f) {
            const float cap = h->finalLogitSoftcap;
            const float invCap = 1.0f / cap;
            for (int i = 0; i < h->vocabSize; ++i) {
                h->logits[i] = cap * std::tanh(h->logits[i] * invCap);
            }
        }
    }
}

bool isSentencePieceModel(const LlmAsmHandle* h) {
    if (h->tokenizerModel == "llama" || h->isGemma) return true;
    const bool hasSpSpace = h->tokenToId.find("\xE2\x96\x81") != h->tokenToId.end();
    const bool hasGpt2Space = h->tokenToId.find("\xC4\xA0") != h->tokenToId.end();
    return hasSpSpace && !hasGpt2Space;
}

std::string decodeSentencePieceToken(const std::string& raw) {
    if (raw.size() == 6 && raw[0] == '<' && raw[1] == '0' && raw[2] == 'x' && raw[5] == '>') {
        auto hexVal = [](char c) -> int {
            if (c >= '0' && c <= '9') return c - '0';
            if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
            if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
            return -1;
        };
        const int hi = hexVal(raw[3]);
        const int lo = hexVal(raw[4]);
        if (hi >= 0 && lo >= 0) {
            return std::string(1, static_cast<char>((hi << 4) | lo));
        }
    }
    std::string out;
    out.reserve(raw.size());
    static const std::string kSpSpace = "\xE2\x96\x81";
    for (size_t i = 0; i < raw.size();) {
        if (i + 3 <= raw.size() && raw.compare(i, 3, kSpSpace) == 0) {
            out.push_back(' ');
            i += 3;
        } else {
            out.push_back(raw[i]);
            i += 1;
        }
    }
    return out;
}

std::string decodeGpt2Piece(const std::string& raw, const Gpt2ByteTables& tbl) {
    std::string out;
    out.reserve(raw.size());
    for (size_t i = 0; i < raw.size();) {
        const unsigned char c0 = static_cast<unsigned char>(raw[i]);
        size_t len = 1;
        if ((c0 & 0xE0) == 0xC0 && i + 1 < raw.size()) len = 2;
        else if ((c0 & 0xF0) == 0xE0 && i + 2 < raw.size()) len = 3;
        else if ((c0 & 0xF8) == 0xF0 && i + 3 < raw.size()) len = 4;

        auto it = tbl.utf8ToByte.find(raw.substr(i, len));
        if (it != tbl.utf8ToByte.end()) {
            out.push_back(static_cast<char>(it->second));
        } else {
            out.append(raw, i, len);
        }
        i += len;
    }
    return out;
}

std::vector<std::string> splitGpt2PreTokens(const std::string& text) {
    std::vector<std::string> chunks;
    auto isAsciiLetter = [](unsigned char c) -> bool {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    };
    auto isDigit = [](unsigned char c) -> bool {
        return c >= '0' && c <= '9';
    };
    auto isWordChar = [&](unsigned char c) -> bool {
        return isAsciiLetter(c) || (c & 0x80) != 0;
    };
    auto matchContraction = [&](size_t pos) -> size_t {
        if (pos >= text.size() || text[pos] != '\'') return 0;
        auto eqI = [](char a, char b) -> bool {
            return std::tolower(static_cast<unsigned char>(a)) == static_cast<unsigned char>(b);
        };
        if (pos + 2 < text.size()) {
            if ((eqI(text[pos + 1], 'r') && eqI(text[pos + 2], 'e')) ||
                (eqI(text[pos + 1], 'v') && eqI(text[pos + 2], 'e')) ||
                (eqI(text[pos + 1], 'l') && eqI(text[pos + 2], 'l'))) {
                return 3;
            }
        }
        if (pos + 1 < text.size()) {
            if (eqI(text[pos + 1], 's') || eqI(text[pos + 1], 't') ||
                eqI(text[pos + 1], 'm') || eqI(text[pos + 1], 'd')) {
                return 2;
            }
        }
        return 0;
    };

    size_t i = 0;
    const size_t n = text.size();
    while (i < n) {
        const unsigned char c = static_cast<unsigned char>(text[i]);
        if (const size_t cLen = matchContraction(i)) {
            chunks.push_back(text.substr(i, cLen));
            i += cLen;
            continue;
        }
        if (c == '\r' || c == '\n') {
            size_t j = i;
            while (j < n && (text[j] == '\r' || text[j] == '\n')) ++j;
            chunks.push_back(text.substr(i, j - i));
            i = j;
            continue;
        }
        if (c == ' ' || c == '\t') {
            size_t j = i;
            while (j < n && (text[j] == ' ' || text[j] == '\t')) ++j;
            if (j < n && text[j] != '\r' && text[j] != '\n' && text[i] == ' ') {
                if (j - i > 1) {
                    chunks.push_back(text.substr(i, j - i - 1));
                    i = j - 1;
                }
                const unsigned char nextC = static_cast<unsigned char>(text[j]);
                if (isWordChar(nextC)) {
                    size_t k = j;
                    while (k < n && isWordChar(static_cast<unsigned char>(text[k]))) ++k;
                    chunks.push_back(text.substr(i, k - i));
                    i = k;
                    continue;
                }
                if (!isDigit(nextC)) {
                    size_t k = j;
                    while (k < n) {
                        const unsigned char ck = static_cast<unsigned char>(text[k]);
                        if (ck == ' ' || ck == '\t' || ck == '\r' || ck == '\n' ||
                            isWordChar(ck) || isDigit(ck) || matchContraction(k) > 0) break;
                        ++k;
                    }
                    if (k > j) {
                        chunks.push_back(text.substr(i, k - i));
                        i = k;
                        continue;
                    }
                }
                chunks.push_back(" ");
                i += 1;
                continue;
            }
            chunks.push_back(text.substr(i, j - i));
            i = j;
            continue;
        }
        if (isWordChar(c)) {
            size_t j = i;
            while (j < n && isWordChar(static_cast<unsigned char>(text[j]))) ++j;
            chunks.push_back(text.substr(i, j - i));
            i = j;
            continue;
        }
        if (isDigit(c)) {
            size_t j = i;
            while (j < n && (j - i) < 3 && isDigit(static_cast<unsigned char>(text[j]))) ++j;
            chunks.push_back(text.substr(i, j - i));
            i = j;
            continue;
        }
        size_t j = i;
        while (j < n) {
            const unsigned char cj = static_cast<unsigned char>(text[j]);
            if (cj == ' ' || cj == '\t' || cj == '\r' || cj == '\n' ||
                isWordChar(cj) || isDigit(cj) || (j > i && matchContraction(j) > 0)) break;
            ++j;
        }
        chunks.push_back(text.substr(i, std::max<size_t>(1, j - i)));
        i = std::max(i + 1, j);
    }
    return chunks;
}

void encodeBpeChunk(const LlmAsmHandle* h, const std::string& rawChunk, std::vector<int>& out) {
    if (rawChunk.empty()) return;
    if (h->mergeRanks.empty()) {
        // Fallback longest-match when GGUF has no BPE merge list
        std::string encoded;
        encoded.reserve(rawChunk.size() * 2);
        for (unsigned char b : rawChunk) {
            encoded.append(h->gpt2Tables.byteToUtf8[b]);
        }
        size_t pos = 0;
        while (pos < encoded.size()) {
            int matchedId = -1;
            size_t matchedLen = 0;
            const size_t maxProbe = std::min<size_t>(24, encoded.size() - pos);
            for (size_t len = maxProbe; len >= 1; --len) {
                auto it = h->tokenToId.find(encoded.substr(pos, len));
                if (it != h->tokenToId.end()) {
                    matchedId = it->second;
                    matchedLen = len;
                    break;
                }
            }
            if (matchedId >= 0) {
                out.push_back(matchedId);
                pos += matchedLen;
            } else {
                pos += 1;
            }
        }
        return;
    }

    std::vector<std::string> syms;
    syms.reserve(rawChunk.size());
    for (unsigned char b : rawChunk) {
        syms.push_back(h->gpt2Tables.byteToUtf8[b]);
    }

    while (syms.size() > 1) {
        int bestRank = 0x7FFFFFFF;
        size_t bestIdx = syms.size();
        for (size_t i = 0; i + 1 < syms.size(); ++i) {
            std::string pairKey;
            pairKey.reserve(syms[i].size() + 1 + syms[i + 1].size());
            pairKey.append(syms[i]);
            pairKey.push_back('\x01');
            pairKey.append(syms[i + 1]);
            auto it = h->mergeRanks.find(pairKey);
            if (it != h->mergeRanks.end() && it->second < bestRank) {
                bestRank = it->second;
                bestIdx = i;
            }
        }
        if (bestIdx >= syms.size()) break;
        syms[bestIdx].append(syms[bestIdx + 1]);
        syms.erase(syms.begin() + static_cast<ptrdiff_t>(bestIdx + 1));
    }

    for (const auto& s : syms) {
        auto it = h->tokenToId.find(s);
        if (it != h->tokenToId.end()) {
            out.push_back(it->second);
        } else {
            // Byte-piece fallback if merged symbol is absent
            for (size_t k = 0; k < s.size();) {
                const unsigned char c0 = static_cast<unsigned char>(s[k]);
                size_t len = 1;
                if ((c0 & 0xE0) == 0xC0 && k + 1 < s.size()) len = 2;
                else if ((c0 & 0xF0) == 0xE0 && k + 2 < s.size()) len = 3;
                else if ((c0 & 0xF8) == 0xF0 && k + 3 < s.size()) len = 4;
                auto bit = h->tokenToId.find(s.substr(k, len));
                if (bit != h->tokenToId.end()) out.push_back(bit->second);
                k += len;
            }
        }
    }
}

void encodeSentencePieceSegment(
    const LlmAsmHandle* h,
    const std::string& segment,
    bool prependSpace,
    std::vector<int>& out
) {
    if (segment.empty()) return;
    static const std::string kSpSpace = "\xE2\x96\x81";
    std::string normalized;
    normalized.reserve(segment.size() + 16);
    if (prependSpace && segment[0] != '\n' && segment[0] != ' ') {
        normalized.append(kSpSpace);
    }
    for (char c : segment) {
        if (c == ' ') normalized.append(kSpSpace);
        else normalized.push_back(c);
    }

    std::vector<std::string> syms;
    syms.reserve(normalized.size());
    for (size_t i = 0; i < normalized.size();) {
        const unsigned char c0 = static_cast<unsigned char>(normalized[i]);
        size_t len = 1;
        if ((c0 & 0xE0) == 0xC0 && i + 1 < normalized.size()) len = 2;
        else if ((c0 & 0xF0) == 0xE0 && i + 2 < normalized.size()) len = 3;
        else if ((c0 & 0xF8) == 0xF0 && i + 3 < normalized.size()) len = 4;
        syms.push_back(normalized.substr(i, len));
        i += len;
    }

    const bool hasMerges = !h->mergeRanks.empty();
    const bool hasScores = h->tokenScores.size() == h->vocab.size();
    while (syms.size() > 1) {
        size_t bestIdx = syms.size();
        if (hasMerges) {
            int bestRank = 0x7FFFFFFF;
            for (size_t i = 0; i + 1 < syms.size(); ++i) {
                std::string pairKey;
                pairKey.reserve(syms[i].size() + 1 + syms[i + 1].size());
                pairKey.append(syms[i]);
                pairKey.push_back('\x01');
                pairKey.append(syms[i + 1]);
                auto mit = h->mergeRanks.find(pairKey);
                if (mit != h->mergeRanks.end() && mit->second < bestRank) {
                    bestRank = mit->second;
                    bestIdx = i;
                }
            }
        } else {
            float bestScore = -1e30f;
            for (size_t i = 0; i + 1 < syms.size(); ++i) {
                std::string merged;
                merged.reserve(syms[i].size() + syms[i + 1].size());
                merged.append(syms[i]);
                merged.append(syms[i + 1]);
                auto it = h->tokenToId.find(merged);
                if (it != h->tokenToId.end()) {
                    const float sc = hasScores
                        ? h->tokenScores[static_cast<size_t>(it->second)]
                        : -static_cast<float>(it->second);
                    if (sc > bestScore) {
                        bestScore = sc;
                        bestIdx = i;
                    }
                }
            }
        }
        if (bestIdx >= syms.size()) break;
        syms[bestIdx].append(syms[bestIdx + 1]);
        syms.erase(syms.begin() + static_cast<ptrdiff_t>(bestIdx + 1));
    }

    static const char kHexDigits[] = "0123456789ABCDEF";
    for (const auto& s : syms) {
        auto it = h->tokenToId.find(s);
        if (it != h->tokenToId.end()) {
            out.push_back(it->second);
        } else {
            for (unsigned char b : s) {
                std::string hexTok = "<0x00>";
                hexTok[3] = kHexDigits[(b >> 4) & 0x0Fu];
                hexTok[4] = kHexDigits[b & 0x0Fu];
                auto hit = h->tokenToId.find(hexTok);
                if (hit != h->tokenToId.end()) out.push_back(hit->second);
            }
        }
    }
}

std::vector<int> encodeTextBpeAsm(const LlmAsmHandle* h, const std::string& text) {
    std::vector<int> ids;
    const bool useSpm = isSentencePieceModel(h);
    auto encodeSegment = [&](const std::string& seg, bool atStart) {
        if (seg.empty()) return;
        if (useSpm) {
            const bool allowLeadingSp =
                atStart && h->promptFormat != kPromptGemma && h->promptFormat != kPromptGemma4;
            encodeSentencePieceSegment(h, seg, allowLeadingSp, ids);
        } else {
            for (const auto& chunk : splitGpt2PreTokens(seg)) {
                encodeBpeChunk(h, chunk, ids);
            }
        }
    };

    size_t pos = 0;
    size_t segStart = 0;
    while (pos < text.size()) {
        int matchedSpecialId = -1;
        size_t matchedSpecialLen = 0;
        if (text[pos] == '<') {
            for (const auto& sp : h->specialTokens) {
                if (pos + sp.first.size() <= text.size() &&
                    text.compare(pos, sp.first.size(), sp.first) == 0) {
                    matchedSpecialId = sp.second;
                    matchedSpecialLen = sp.first.size();
                    break;
                }
            }
        }
        if (matchedSpecialId >= 0) {
            if (pos > segStart) {
                encodeSegment(text.substr(segStart, pos - segStart), segStart == 0);
            }
            ids.push_back(matchedSpecialId);
            pos += matchedSpecialLen;
            segStart = pos;
        } else {
            pos += 1;
        }
    }
    if (text.size() > segStart) {
        encodeSegment(text.substr(segStart), segStart == 0);
    }
    return ids;
}

int sampleTokenAsm(
    const std::vector<float>& logits,
    const std::vector<int>& recentTokens,
    std::mt19937& rng,
    float temp = 0.45f,
    int topK = 40,
    float topP = 0.90f,
    float repeatPenalty = 1.12f
) {
    const int n = static_cast<int>(logits.size());
    if (n <= 0) return 0;

    std::vector<float> penalized(logits);
    const size_t windowStart = recentTokens.size() > 64 ? (recentTokens.size() - 64) : 0;
    for (size_t i = windowStart; i < recentTokens.size(); ++i) {
        const int tok = recentTokens[i];
        if (tok >= 0 && tok < n) {
            float& sc = penalized[static_cast<size_t>(tok)];
            sc = sc > 0.0f ? (sc / repeatPenalty) : (sc * repeatPenalty);
        }
    }

    std::vector<std::pair<float, int>> top;
    top.reserve(static_cast<size_t>(topK + 1));
    for (int i = 0; i < n; ++i) {
        const float val = penalized[static_cast<size_t>(i)];
        if (static_cast<int>(top.size()) < topK) {
            top.emplace_back(val, i);
            if (static_cast<int>(top.size()) == topK) {
                std::sort(top.begin(), top.end(), [](const auto& a, const auto& b) { return a.first > b.first; });
            }
        } else if (val > top.back().first) {
            top.back() = {val, i};
            std::sort(top.begin(), top.end(), [](const auto& a, const auto& b) { return a.first > b.first; });
        }
    }
    std::sort(top.begin(), top.end(), [](const auto& a, const auto& b) { return a.first > b.first; });

    const float maxL = top[0].first;
    std::vector<float> probs(top.size());
    float sum = 0.0f;
    for (size_t i = 0; i < top.size(); ++i) {
        probs[i] = std::exp((top[i].first - maxL) / std::max(0.05f, temp));
        sum += probs[i];
    }

    // Apply top-p nucleus cutoff over sorted candidates
    float cum = 0.0f;
    size_t keepCount = top.size();
    for (size_t i = 0; i < top.size(); ++i) {
        probs[i] /= sum;
        cum += probs[i];
        if (cum >= topP) {
            keepCount = i + 1;
            break;
        }
    }
    float keptSum = 0.0f;
    for (size_t i = 0; i < keepCount; ++i) keptSum += probs[i];

    std::uniform_real_distribution<float> dist(0.0f, keptSum);
    float r = dist(rng);
    for (size_t i = 0; i < keepCount; ++i) {
        r -= probs[i];
        if (r <= 0.0f) return top[i].second;
    }
    return top[0].second;
}

size_t utf8ValidPrefixLenAsm(const std::string& buf) {
    size_t i = 0;
    const size_t n = buf.size();
    while (i < n) {
        const unsigned char c = static_cast<unsigned char>(buf[i]);
        size_t need = 1;
        if ((c & 0x80) == 0x00) need = 1;
        else if ((c & 0xE0) == 0xC0) need = 2;
        else if ((c & 0xF0) == 0xE0) need = 3;
        else if ((c & 0xF8) == 0xF0) need = 4;
        else { i += 1; continue; }
        if (i + need > n) break;
        i += need;
    }
    return i;
}

std::vector<jchar> utf8ToUtf16Asm(const std::string& utf8) {
    std::vector<jchar> out;
    out.reserve(utf8.size());
    size_t i = 0;
    const size_t n = utf8.size();
    while (i < n) {
        uint32_t cp = 0;
        const unsigned char c0 = static_cast<unsigned char>(utf8[i]);
        if ((c0 & 0x80) == 0x00) { cp = c0; i += 1; }
        else if ((c0 & 0xE0) == 0xC0 && i + 1 < n) {
            cp = ((c0 & 0x1F) << 6) | (static_cast<unsigned char>(utf8[i + 1]) & 0x3F);
            i += 2;
        } else if ((c0 & 0xF0) == 0xE0 && i + 2 < n) {
            cp = ((c0 & 0x0F) << 12) | ((static_cast<unsigned char>(utf8[i + 1]) & 0x3F) << 6) |
                 (static_cast<unsigned char>(utf8[i + 2]) & 0x3F);
            i += 3;
        } else if ((c0 & 0xF8) == 0xF0 && i + 3 < n) {
            cp = ((c0 & 0x07) << 18) | ((static_cast<unsigned char>(utf8[i + 1]) & 0x3F) << 12) |
                 ((static_cast<unsigned char>(utf8[i + 2]) & 0x3F) << 6) |
                 (static_cast<unsigned char>(utf8[i + 3]) & 0x3F);
            i += 4;
        } else { cp = 0xFFFD; i += 1; }

        if (cp <= 0xFFFF) {
            out.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            out.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        }
    }
    return out;
}

void emitTokenUtf16Asm(JNIEnv* env, jobject callback, jmethodID onTokenMethod, const std::string& utf8Piece) {
    if (utf8Piece.empty()) return;
    std::vector<jchar> utf16 = utf8ToUtf16Asm(utf8Piece);
    if (utf16.empty()) return;
    jstring jTok = env->NewString(utf16.data(), static_cast<jsize>(utf16.size()));
    if (jTok != nullptr) {
        env->CallVoidMethod(callback, onTokenMethod, jTok);
        env->DeleteLocalRef(jTok);
    }
}

std::vector<int> buildBudgetedChatTokensAsm(
    const LlmAsmHandle* h,
    const std::string& systemPrompt,
    const std::vector<std::pair<std::string, std::string>>& turns,
    int maxGenTokens
) {
    const int reserveGen = std::min(std::max(32, maxGenTokens), std::max(32, h->nCtx / 3));
    const int budget = std::max(64, h->nCtx - reserveGen);

    std::vector<int> sysTokens;
    std::vector<int> asstTokens;
    std::vector<std::vector<int>> encodedTurns;
    encodedTurns.reserve(turns.size());

    if (h->promptFormat == kPromptLlama3) {
        const std::string sysText =
            "<|begin_of_text|><|start_header_id|>system<|end_header_id|>\n\n" +
            systemPrompt + "<|eot_id|>";
        sysTokens = encodeTextBpeAsm(h, sysText);
        asstTokens = encodeTextBpeAsm(h, "<|start_header_id|>assistant<|end_header_id|>\n\n");
        for (const auto& t : turns) {
            const std::string block =
                "<|start_header_id|>" + t.first + "<|end_header_id|>\n\n" +
                t.second + "<|eot_id|>";
            encodedTurns.push_back(encodeTextBpeAsm(h, block));
        }
    } else if (h->promptFormat == kPromptGemma4) {
        if (h->bosTokenId >= 0) {
            sysTokens.push_back(h->bosTokenId);
        }
        if (!systemPrompt.empty()) {
            const auto sysEncoded = encodeTextBpeAsm(h, "<|turn>system\n" + systemPrompt + "<turn|>\n");
            sysTokens.insert(sysTokens.end(), sysEncoded.begin(), sysEncoded.end());
        }
        asstTokens = encodeTextBpeAsm(h, "<|turn>model\n");
        for (size_t i = 0; i < turns.size(); ++i) {
            const std::string role = (turns[i].first == "assistant") ? "model" : "user";
            const std::string block = "<|turn>" + role + "\n" + turns[i].second + "<turn|>\n";
            encodedTurns.push_back(encodeTextBpeAsm(h, block));
        }
    } else if (h->promptFormat == kPromptGemma) {
        if (h->bosTokenId >= 0) {
            sysTokens.push_back(h->bosTokenId);
        }
        asstTokens = encodeTextBpeAsm(h, "<start_of_turn>model\n");
        for (size_t i = 0; i < turns.size(); ++i) {
            const std::string role = (turns[i].first == "assistant") ? "model" : "user";
            std::string body = turns[i].second;
            if (i == 0 && role == "user" && !systemPrompt.empty()) {
                body = systemPrompt + "\n\n" + body;
            }
            const std::string block = "<start_of_turn>" + role + "\n" + body + "<end_of_turn>\n";
            encodedTurns.push_back(encodeTextBpeAsm(h, block));
        }
    } else {
        const std::string sysText = "<|im_start|>system\n" + systemPrompt + "<|im_end|>\n";
        sysTokens = encodeTextBpeAsm(h, sysText);
        asstTokens = encodeTextBpeAsm(h, "<|im_start|>assistant\n");
        if (h->addBosToken && h->bosTokenId >= 0 &&
            (sysTokens.empty() || sysTokens[0] != h->bosTokenId)) {
            sysTokens.insert(sysTokens.begin(), h->bosTokenId);
        }
        for (const auto& t : turns) {
            const std::string block = "<|im_start|>" + t.first + "\n" + t.second + "<|im_end|>\n";
            encodedTurns.push_back(encodeTextBpeAsm(h, block));
        }
    }

    size_t used = sysTokens.size() + asstTokens.size();
    std::vector<size_t> keepIndices;
    for (size_t idx = encodedTurns.size(); idx > 0; --idx) {
        const size_t i = idx - 1;
        const size_t tLen = encodedTurns[i].size();
        if (keepIndices.empty() || used + tLen <= static_cast<size_t>(budget)) {
            keepIndices.push_back(i);
            used += tLen;
        } else {
            break;
        }
    }
    std::reverse(keepIndices.begin(), keepIndices.end());

    std::vector<int> all;
    all.reserve(std::min<size_t>(used, static_cast<size_t>(budget)));
    all.insert(all.end(), sysTokens.begin(), sysTokens.end());
    for (size_t idx : keepIndices) {
        const auto& tv = encodedTurns[idx];
        all.insert(all.end(), tv.begin(), tv.end());
    }
    all.insert(all.end(), asstTokens.begin(), asstTokens.end());

    if (all.empty() && h->bosTokenId >= 0) {
        all.push_back(h->bosTokenId);
    }
    if (static_cast<int>(all.size()) > budget) {
        all.erase(all.begin(), all.begin() + static_cast<ptrdiff_t>(all.size() - static_cast<size_t>(budget)));
    }
    return all;
}

bool isStopControlText(const std::string& tok) {
    return tok == "<|im_end|>" || tok == "<|im_start|>" ||
           tok == "<|endoftext|>" || tok == "<|eot_id|>" ||
           tok == "<|end_of_text|>" || tok == "<|start_header_id|>" ||
           tok == "<end_of_turn>" || tok == "<start_of_turn>" ||
           tok == "<turn|>" || tok == "<|turn>" ||
           tok == "<eos>";
}

std::string formatTopLogitsDiag(const LlmAsmHandle* handle, bool useSpm) {
    const int vocabSize = static_cast<int>(handle->logits.size());
    if (vocabSize <= 0) return "top5=(empty)";
    std::vector<std::pair<float, int>> top5;
    top5.reserve(6);
    for (int i = 0; i < vocabSize; ++i) {
        const float v = handle->logits[static_cast<size_t>(i)];
        if (top5.size() < 5) {
            top5.emplace_back(v, i);
            if (top5.size() == 5) {
                std::sort(top5.begin(), top5.end(), [](const auto& a, const auto& b) { return a.first > b.first; });
            }
        } else if (v > top5.back().first) {
            top5.back() = {v, i};
            std::sort(top5.begin(), top5.end(), [](const auto& a, const auto& b) { return a.first > b.first; });
        }
    }
    std::sort(top5.begin(), top5.end(), [](const auto& a, const auto& b) { return a.first > b.first; });

    std::string out = "top5=[";
    for (size_t i = 0; i < top5.size(); ++i) {
        if (i > 0) out += ", ";
        const int tid = top5[i].second;
        std::string piece;
        if (tid >= 0 && tid < static_cast<int>(handle->vocab.size())) {
            const std::string& raw = handle->vocab[static_cast<size_t>(tid)];
            piece = useSpm ? decodeSentencePieceToken(raw) : decodeGpt2Piece(raw, handle->gpt2Tables);
        }
        std::string safePiece;
        safePiece.reserve(std::min<size_t>(piece.size(), 18));
        for (size_t k = 0; k < piece.size() && safePiece.size() < 16; ++k) {
            const char c = piece[k];
            if (c == '\n') safePiece += "\\n";
            else if (c == '\r') safePiece += "\\r";
            else if (c == '\t') safePiece += "\\t";
            else if (static_cast<unsigned char>(c) >= 32 && static_cast<unsigned char>(c) < 127) {
                safePiece.push_back(c);
            } else {
                safePiece.push_back('?');
            }
        }
        char buf[96];
        std::snprintf(buf, sizeof(buf), "%d:'%s'(%.2f)", tid, safePiece.c_str(), top5[i].first);
        out += buf;
    }
    out += "]";
    return out;
}

int executePromptTokensAsm(
    JNIEnv* env,
    LlmAsmHandle* handle,
    const std::vector<int>& promptTokens,
    jint maxTokens,
    jfloat temperature,
    jfloat topP,
    jobject callback,
    jmethodID onTokenMethod
) {
    // Reuse matching KV prefix from prior turn (stopping 1 short so last prompt token computes logits)
    size_t reuseLen = 0;
    const size_t maxReuse = promptTokens.size() > 1
        ? std::min(promptTokens.size() - 1, handle->cachedTokens.size())
        : 0;
    while (reuseLen < maxReuse && promptTokens[reuseLen] == handle->cachedTokens[reuseLen]) {
        ++reuseLen;
    }

    handle->cachedTokens.resize(reuseLen);
    int pos = static_cast<int>(reuseLen);
    for (size_t i = reuseLen; i < promptTokens.size(); ++i) {
        if (handle->cancelRequested.load()) return 0;
        const bool isLast = (i + 1 == promptTokens.size());
        forwardTokenAsm(handle, promptTokens[i], pos, isLast);
        handle->cachedTokens.push_back(promptTokens[i]);
        pos++;
    }

    std::random_device rd;
    std::mt19937 rng(rd() ^ (static_cast<uint32_t>(pos) * 2654435761u));
    std::vector<int> recentTokens(promptTokens.begin(), promptTokens.end());
    std::string pendingUtf8;
    const int limit = std::min(static_cast<int>(maxTokens > 0 ? maxTokens : 768), handle->nCtx - pos - 1);
    const float clampedTemp = std::max(0.05f, std::min(1.50f, static_cast<float>(temperature)));
    const float clampedTopP = std::max(0.40f, std::min(1.00f, static_cast<float>(topP)));
    const bool useSpm = isSentencePieceModel(handle);
    int generated = 0;

    char samplerBuf[64];
    std::snprintf(samplerBuf, sizeof(samplerBuf), " temp=%.2f topP=%.2f", clampedTemp, clampedTopP);
    std::string turnDiag =
        "lastTurn: promptToks=" + std::to_string(promptTokens.size()) +
        " kvReuse=" + std::to_string(reuseLen) +
        " ctxCap=" + std::to_string(handle->nCtx) +
        std::string(samplerBuf) +
        " " + formatTopLogitsDiag(handle, useSpm);
    handle->lastGenDiag = turnDiag;

    for (int step = 0; step < limit; ++step) {
        if (handle->cancelRequested.load()) break;

        const int nextToken = sampleTokenAsm(handle->logits, recentTokens, rng, clampedTemp, 40, clampedTopP, 1.12f);
        if ((handle->eosTokenId >= 0 && nextToken == handle->eosTokenId) ||
            (handle->imEndTokenId >= 0 && nextToken == handle->imEndTokenId) ||
            (handle->eotTokenId >= 0 && nextToken == handle->eotTokenId) ||
            (handle->endOfTurnTokenId >= 0 && nextToken == handle->endOfTurnTokenId) ||
            (handle->turnEndTokenId >= 0 && nextToken == handle->turnEndTokenId)) {
            break;
        }
        if (nextToken >= 0 && nextToken < static_cast<int>(handle->vocab.size()) &&
            isStopControlText(handle->vocab[static_cast<size_t>(nextToken)])) {
            break;
        }

        if (nextToken >= 0 && nextToken < static_cast<int>(handle->vocab.size())) {
            const std::string& rawTok = handle->vocab[static_cast<size_t>(nextToken)];
            const std::string piece = useSpm
                ? decodeSentencePieceToken(rawTok)
                : decodeGpt2Piece(rawTok, handle->gpt2Tables);
            pendingUtf8.append(piece);
            const size_t validLen = utf8ValidPrefixLenAsm(pendingUtf8);
            if (validLen > 0) {
                emitTokenUtf16Asm(env, callback, onTokenMethod, pendingUtf8.substr(0, validLen));
                pendingUtf8.erase(0, validLen);
            }
        }

        recentTokens.push_back(nextToken);
        forwardTokenAsm(handle, nextToken, pos, true);
        handle->cachedTokens.push_back(nextToken);
        pos++;
        generated++;
    }

    if (!pendingUtf8.empty()) {
        emitTokenUtf16Asm(env, callback, onTokenMethod, pendingUtf8);
    }
    handle->lastGenDiag = turnDiag + " genToks=" + std::to_string(generated);
    return generated;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeLoadModel(
    JNIEnv* env,
    jobject /* thiz */,
    jstring jModelPath,
    jint nCtx,
    jint nThreads
) {
    const char* rawPath = env->GetStringUTFChars(jModelPath, nullptr);
    if (rawPath == nullptr) return 0L;
    std::string modelPath(rawPath);
    env->ReleaseStringUTFChars(jModelPath, rawPath);

    auto* handle = new LlmAsmHandle();
    handle->nCtx = std::max(256, std::min(4096, static_cast<int>(nCtx > 0 ? nCtx : 1536)));
    handle->nThreads = std::max(1, std::min(8, static_cast<int>(nThreads > 0 ? nThreads : 4)));

    if (!parseGgufQ8Model(handle, modelPath)) {
        ASM_LOGE("ARM64 llm.asm load warning: %s", handle->diagnosticError.c_str());
    }
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT jstring JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeGetLastError(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handlePtr
) {
    if (handlePtr == 0L) return env->NewStringUTF("Invalid handle");
    auto* handle = reinterpret_cast<LlmAsmHandle*>(handlePtr);
    return env->NewStringUTF(handle->diagnosticError.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeGetQuantLabel(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handlePtr
) {
    if (handlePtr == 0L) return env->NewStringUTF("Q8_0");
    auto* handle = reinterpret_cast<LlmAsmHandle*>(handlePtr);
    return env->NewStringUTF(handle->quantLabel.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeGetDiagnostics(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handlePtr
) {
    if (handlePtr == 0L) return env->NewStringUTF("No active llm.asm handle");
    auto* handle = reinterpret_cast<LlmAsmHandle*>(handlePtr);
    std::string report = handle->modelDiagSummary;
    if (!handle->lastGenDiag.empty()) {
        if (!report.empty()) report += "\n";
        report += handle->lastGenDiag;
    }
    if (!handle->diagnosticError.empty()) {
        if (!report.empty()) report += "\n";
        report += "error=" + handle->diagnosticError;
    }
    return env->NewStringUTF(report.c_str());
}

JNIEXPORT jint JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeGenerate(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handlePtr,
    jstring jSystemPrompt,
    jstring jUserPrompt,
    jint maxTokens,
    jfloat temperature,
    jfloat topP,
    jobject callback
) {
    if (handlePtr == 0L || callback == nullptr) return -1;
    auto* handle = reinterpret_cast<LlmAsmHandle*>(handlePtr);
    std::lock_guard<std::mutex> lock(handle->sessionMutex);
    handle->cancelRequested.store(false);

    jclass cbClass = env->GetObjectClass(callback);
    jmethodID onTokenMethod = env->GetMethodID(cbClass, "onToken", "(Ljava/lang/String;)V");
    if (onTokenMethod == nullptr) return -2;

    if (!handle->diagnosticError.empty()) {
        emitTokenUtf16Asm(env, callback, onTokenMethod, "ARM64 llm.asm diagnostic: " + handle->diagnosticError);
        return -3;
    }

    const char* rawSys = env->GetStringUTFChars(jSystemPrompt, nullptr);
    const char* rawUser = env->GetStringUTFChars(jUserPrompt, nullptr);
    std::string sysPrompt = rawSys ? rawSys : "You are Ferrite ASM, a helpful offline assistant.";
    std::string userPrompt = rawUser ? rawUser : "";
    if (rawSys) env->ReleaseStringUTFChars(jSystemPrompt, rawSys);
    if (rawUser) env->ReleaseStringUTFChars(jUserPrompt, rawUser);

    std::vector<std::pair<std::string, std::string>> turns;
    turns.emplace_back("user", std::move(userPrompt));
    const std::vector<int> promptTokens = buildBudgetedChatTokensAsm(
        handle,
        sysPrompt,
        turns,
        static_cast<int>(maxTokens > 0 ? maxTokens : 768)
    );
    return executePromptTokensAsm(env, handle, promptTokens, maxTokens, temperature, topP, callback, onTokenMethod);
}

JNIEXPORT jint JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeGenerateChat(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handlePtr,
    jstring jSystemPrompt,
    jobjectArray jRoles,
    jobjectArray jContents,
    jint maxTokens,
    jfloat temperature,
    jfloat topP,
    jobject callback
) {
    if (handlePtr == 0L || callback == nullptr) return -1;
    auto* handle = reinterpret_cast<LlmAsmHandle*>(handlePtr);
    std::lock_guard<std::mutex> lock(handle->sessionMutex);
    handle->cancelRequested.store(false);

    jclass cbClass = env->GetObjectClass(callback);
    jmethodID onTokenMethod = env->GetMethodID(cbClass, "onToken", "(Ljava/lang/String;)V");
    if (onTokenMethod == nullptr) return -2;

    if (!handle->diagnosticError.empty()) {
        emitTokenUtf16Asm(env, callback, onTokenMethod, "ARM64 llm.asm diagnostic: " + handle->diagnosticError);
        return -3;
    }

    const char* rawSys = env->GetStringUTFChars(jSystemPrompt, nullptr);
    std::string sysPrompt = rawSys ? rawSys : "You are Ferrite ASM, a helpful offline assistant.";
    if (rawSys) env->ReleaseStringUTFChars(jSystemPrompt, rawSys);

    std::vector<std::pair<std::string, std::string>> turns;
    if (jRoles != nullptr && jContents != nullptr) {
        const jsize nRoles = env->GetArrayLength(jRoles);
        const jsize nContents = env->GetArrayLength(jContents);
        const jsize n = std::min(nRoles, nContents);
        turns.reserve(static_cast<size_t>(n));
        for (jsize i = 0; i < n; ++i) {
            auto* jRole = static_cast<jstring>(env->GetObjectArrayElement(jRoles, i));
            auto* jContent = static_cast<jstring>(env->GetObjectArrayElement(jContents, i));
            std::string role = "user";
            std::string content;
            if (jRole != nullptr) {
                const char* rStr = env->GetStringUTFChars(jRole, nullptr);
                if (rStr) role = rStr;
                env->ReleaseStringUTFChars(jRole, rStr);
                env->DeleteLocalRef(jRole);
            }
            if (jContent != nullptr) {
                const char* cStr = env->GetStringUTFChars(jContent, nullptr);
                if (cStr) content = cStr;
                env->ReleaseStringUTFChars(jContent, cStr);
                env->DeleteLocalRef(jContent);
            }
            if (!content.empty()) {
                turns.emplace_back(std::move(role), std::move(content));
            }
        }
    }

    const std::vector<int> promptTokens = buildBudgetedChatTokensAsm(
        handle,
        sysPrompt,
        turns,
        static_cast<int>(maxTokens > 0 ? maxTokens : 768)
    );
    return executePromptTokensAsm(env, handle, promptTokens, maxTokens, temperature, topP, callback, onTokenMethod);
}

JNIEXPORT void JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeCancel(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handlePtr
) {
    if (handlePtr == 0L) return;
    reinterpret_cast<LlmAsmHandle*>(handlePtr)->cancelRequested.store(true);
}

JNIEXPORT void JNICALL
Java_com_example_floatingvolume_data_engine_LlmAsmEngineImpl_nativeFreeModel(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handlePtr
) {
    if (handlePtr == 0L) return;
    auto* handle = reinterpret_cast<LlmAsmHandle*>(handlePtr);
    handle->cancelRequested.store(true);
    {
        std::lock_guard<std::mutex> lock(handle->sessionMutex);
    }
    delete handle;
}

} // extern "C"
