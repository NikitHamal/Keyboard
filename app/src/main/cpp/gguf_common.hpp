#pragma once
// Shared header-only GGUF v3 parsing, 32-byte aligned buffer, LinearI8 loading,
// and SIMD horizontal-sum utilities for Shrota ASR and TransliterationLM.
// Compatible with C++17, -fno-exceptions, and -fno-rtti.

#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <string>
#include <unordered_map>
#include <utility>
#include <vector>

#if defined(_WIN32)
#include <malloc.h>
#endif

#if defined(__AVX2__) || (defined(__AVX512F__) && defined(__AVX512BW__))
#include <immintrin.h>
#endif

#if defined(__wasm_simd128__)
#include <wasm_simd128.h>
#endif

#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

namespace gguf_common {

constexpr uint32_t GGUF_MAGIC = 0x46554747u; // "GGUF"
constexpr uint32_t GGML_TYPE_F32 = 0;
constexpr uint32_t GGML_TYPE_F16 = 1;
constexpr uint32_t GGML_TYPE_Q4_0 = 2;
constexpr uint32_t GGML_TYPE_Q8_0 = 8;
constexpr uint32_t GGML_TYPE_I8 = 24;
constexpr int QK_BLOCK = 32;

// Standard GGML Q8_0 (34 bytes / 32 weights) & Q4_0 (18 bytes / 32 weights) blocks
struct BlockQ8_0 {
    uint16_t d;      // IEEE-754 binary16 scale
    int8_t qs[32];   // symmetric int8 weights
};
static_assert(sizeof(BlockQ8_0) == 34, "BlockQ8_0 must be 34 bytes");

struct BlockQ4_0 {
    uint16_t d;      // IEEE-754 binary16 scale
    uint8_t qs[16];  // lo nibbles = [0..15] + 8, hi nibbles = [16..31] + 8
};
static_assert(sizeof(BlockQ4_0) == 18, "BlockQ4_0 must be 18 bytes");

inline float fp16_to_f32(uint16_t h) noexcept {
    const uint32_t sign = static_cast<uint32_t>(h & 0x8000u) << 16;
    const uint32_t exp = (h >> 10) & 0x1Fu;
    const uint32_t mant = h & 0x03FFu;
    uint32_t bits = 0;
    if (exp == 0) {
        if (mant == 0) {
            bits = sign;
        } else {
            uint32_t m = mant;
            uint32_t e = 127 - 14;
            while ((m & 0x0400u) == 0) { m <<= 1; --e; }
            m &= 0x03FFu;
            bits = sign | (e << 23) | (m << 13);
        }
    } else if (exp == 31) {
        bits = sign | 0x7F800000u | (mant << 13);
    } else {
        bits = sign | ((exp + (127 - 15)) << 23) | (mant << 13);
    }
    float out = 0.0f;
    std::memcpy(&out, &bits, 4);
    return out;
}

inline uint16_t f32_to_fp16(float f) noexcept {
    uint32_t x = 0;
    std::memcpy(&x, &f, 4);
    const uint32_t sign = (x >> 16) & 0x8000u;
    const int32_t exp = static_cast<int32_t>((x >> 23) & 0xFFu) - 127 + 15;
    uint32_t mant = x & 0x007FFFFFu;
    if (exp <= 0) {
        if (exp < -10) return static_cast<uint16_t>(sign);
        mant |= 0x00800000u;
        const uint32_t shift = static_cast<uint32_t>(14 - exp);
        uint32_t round_bit = 1u << (shift - 1);
        return static_cast<uint16_t>(sign | ((mant + round_bit) >> shift));
    }
    if (exp >= 31) {
        if (exp == 128 + 15 && mant != 0) return static_cast<uint16_t>(sign | 0x7E00u | (mant >> 13));
        return static_cast<uint16_t>(sign | 0x7C00u);
    }
    const uint32_t rounded = mant + 0x00001000u;
    if (rounded & 0x00800000u) {
        return static_cast<uint16_t>(sign | (static_cast<uint32_t>(exp + 1) << 10));
    }
    return static_cast<uint16_t>(sign | (static_cast<uint32_t>(exp) << 10) | (rounded >> 13));
}

inline void quantize_row_q8_0(const float* x, BlockQ8_0* out, int K) noexcept {
    const int nb = K / QK_BLOCK;
    for (int b = 0; b < nb; ++b) {
        const float* xb = x + static_cast<size_t>(b) * QK_BLOCK;
        float amax = 0.0f;
        for (int i = 0; i < QK_BLOCK; ++i) {
            float v = std::fabs(xb[i]);
            if (v > amax) amax = v;
        }
        const float d = amax / 127.0f;
        const float id = (d > 0.0f) ? (1.0f / d) : 0.0f;
        out[b].d = f32_to_fp16(d);
        for (int i = 0; i < QK_BLOCK; ++i) {
            int32_t q = static_cast<int32_t>(std::nearbyintf(xb[i] * id));
            if (q < -127) q = -127;
            if (q > 127) q = 127;
            out[b].qs[i] = static_cast<int8_t>(q);
        }
    }
}

inline void quantize_row_q4_0(const float* x, BlockQ4_0* out, int K) noexcept {
    const int nb = K / QK_BLOCK;
    for (int b = 0; b < nb; ++b) {
        const float* xb = x + static_cast<size_t>(b) * QK_BLOCK;
        float amax = 0.0f;
        float maxv = 0.0f;
        for (int i = 0; i < QK_BLOCK; ++i) {
            float av = std::fabs(xb[i]);
            if (av > amax) { amax = av; maxv = xb[i]; }
        }
        const float d = maxv / -8.0f;
        const float id = (d != 0.0f) ? (1.0f / d) : 0.0f;
        out[b].d = f32_to_fp16(d);
        for (int i = 0; i < 16; ++i) {
            int32_t q0 = static_cast<int32_t>(std::truncf(xb[i] * id + 8.5f));
            int32_t q1 = static_cast<int32_t>(std::truncf(xb[i + 16] * id + 8.5f));
            if (q0 < 0) q0 = 0; else if (q0 > 15) q0 = 15;
            if (q1 < 0) q1 = 0; else if (q1 > 15) q1 = 15;
            out[b].qs[i] = static_cast<uint8_t>((q0 & 0x0F) | ((q1 & 0x0F) << 4));
        }
    }
}

constexpr uint32_t GGUF_TYPE_UINT32 = 4;
constexpr uint32_t GGUF_TYPE_INT32 = 5;
constexpr uint32_t GGUF_TYPE_FLOAT32 = 6;
constexpr uint32_t GGUF_TYPE_STRING = 8;

// ============================================================================
// Hardened GGUF v3 parser (zero-copy views into backing buffer)
// ============================================================================
struct TensorInfo {
    std::string name;
    std::vector<int64_t> dims;
    uint32_t type = 0;
    uint64_t offset = 0;
    size_t nbytes = 0;
    const uint8_t* ptr = nullptr;

    int64_t numel() const {
        int64_t n = 1;
        for (int64_t d : dims) n *= d;
        return n;
    }
};

struct AlignedByteBuffer {
    uint8_t* ptr = nullptr;
    size_t len = 0;

    AlignedByteBuffer() = default;
    ~AlignedByteBuffer() { reset(); }
    AlignedByteBuffer(const AlignedByteBuffer&) = delete;
    AlignedByteBuffer& operator=(const AlignedByteBuffer&) = delete;
    AlignedByteBuffer(AlignedByteBuffer&& o) noexcept : ptr(o.ptr), len(o.len) {
        o.ptr = nullptr;
        o.len = 0;
    }
    AlignedByteBuffer& operator=(AlignedByteBuffer&& o) noexcept {
        if (this != &o) {
            reset();
            ptr = o.ptr;
            len = o.len;
            o.ptr = nullptr;
            o.len = 0;
        }
        return *this;
    }

    void reset() {
        if (ptr) {
#if defined(_WIN32)
            _aligned_free(ptr);
#else
            std::free(ptr);
#endif
            ptr = nullptr;
            len = 0;
        }
    }

    bool allocate(size_t n) {
        reset();
        if (n == 0) return true;
        void* p = nullptr;
#if defined(_WIN32)
        p = _aligned_malloc(n, 32);
#else
        if (posix_memalign(&p, 32, n) != 0) p = nullptr;
#endif
        if (!p) return false;
        ptr = static_cast<uint8_t*>(p);
        len = n;
        return true;
    }

    bool assign(const uint8_t* src, size_t n) {
        if (n > 0 && !src) {
            reset();
            return false;
        }
        if (!allocate(n)) return false;
        if (n > 0) std::memcpy(ptr, src, n);
        return true;
    }

    uint8_t* data() { return ptr; }
    const uint8_t* data() const { return ptr; }
    size_t size() const { return len; }
};

struct GGUFFile {
    std::unordered_map<std::string, uint32_t> kv_u32;
    std::unordered_map<std::string, int32_t> kv_i32;
    std::unordered_map<std::string, float> kv_f32;
    std::unordered_map<std::string, std::string> kv_str;
    std::unordered_map<std::string, TensorInfo> tensors;
    AlignedByteBuffer owned_buf;
    std::unordered_map<std::string, bool> claimed;  // tensors rewritten in place
    const uint8_t* data_base = nullptr;
    size_t data_size = 0;

    bool claim(const std::string& name) { return claimed.emplace(name, true).second; }

    static size_t type_size(uint32_t t) {
        switch (t) {
            case GGML_TYPE_F32: return 4;
            case GGML_TYPE_F16: return 2;
            case GGML_TYPE_I8:  return 1;
            default: return 0;
        }
    }

    static bool checked_read(const uint8_t* buf, size_t len, size_t& pos, void* dst, size_t n) {
        if (n > len || pos > len - n) return false;
        if (n > 0) std::memcpy(dst, buf + pos, n);
        pos += n;
        return true;
    }

    static bool read_str(const uint8_t* buf, size_t len, size_t& pos, std::string& out) {
        uint64_t slen = 0;
        if (!checked_read(buf, len, pos, &slen, 8)) return false;
        if (slen > (1u << 24) || slen > len - pos) return false;
        out.assign(reinterpret_cast<const char*>(buf + pos), static_cast<size_t>(slen));
        pos += static_cast<size_t>(slen);
        return true;
    }

    bool parse(const uint8_t* buf, size_t len, std::string& err) {
        kv_u32.clear();
        kv_i32.clear();
        kv_f32.clear();
        kv_str.clear();
        tensors.clear();
        claimed.clear();
        data_base = nullptr;
        data_size = 0;

        if (!buf || len < 24) { err = "buffer too small for GGUF header"; return false; }
        size_t pos = 0;
        uint32_t magic = 0, version = 0;
        uint64_t n_tensors = 0, n_kv = 0;
        if (!checked_read(buf, len, pos, &magic, 4) ||
            !checked_read(buf, len, pos, &version, 4) ||
            !checked_read(buf, len, pos, &n_tensors, 8) ||
            !checked_read(buf, len, pos, &n_kv, 8)) {
            err = "truncated GGUF header"; return false;
        }
        if (magic != GGUF_MAGIC) { err = "invalid GGUF magic"; return false; }
        if (version != 3) { err = "unsupported GGUF version"; return false; }
        if (n_tensors > 100000 || n_kv > 100000) { err = "excessive GGUF counts"; return false; }

        uint32_t alignment = 32;
        for (uint64_t i = 0; i < n_kv; ++i) {
            std::string key;
            uint32_t vtype = 0;
            if (!read_str(buf, len, pos, key) || !checked_read(buf, len, pos, &vtype, 4)) {
                err = "truncated KV entry"; return false;
            }
            if (vtype == GGUF_TYPE_UINT32) {
                uint32_t v = 0;
                if (!checked_read(buf, len, pos, &v, 4)) { err = "truncated u32"; return false; }
                kv_u32[key] = v;
                if (key == "general.alignment" && v > 0 && (v & (v - 1)) == 0) alignment = v;
            } else if (vtype == GGUF_TYPE_INT32) {
                int32_t v = 0;
                if (!checked_read(buf, len, pos, &v, 4)) { err = "truncated i32"; return false; }
                kv_i32[key] = v;
            } else if (vtype == GGUF_TYPE_FLOAT32) {
                float v = 0.0f;
                if (!checked_read(buf, len, pos, &v, 4)) { err = "truncated f32"; return false; }
                kv_f32[key] = v;
            } else if (vtype == GGUF_TYPE_STRING) {
                std::string v;
                if (!read_str(buf, len, pos, v)) { err = "truncated str"; return false; }
                kv_str[key] = std::move(v);
            } else {
                err = "unsupported GGUF KV type: " + std::to_string(vtype);
                return false;
            }
        }

        std::vector<TensorInfo> infos;
        infos.reserve(static_cast<size_t>(n_tensors));
        for (uint64_t i = 0; i < n_tensors; ++i) {
            TensorInfo ti;
            uint32_t n_dims = 0;
            if (!read_str(buf, len, pos, ti.name) || !checked_read(buf, len, pos, &n_dims, 4)) {
                err = "truncated tensor header"; return false;
            }
            if (n_dims == 0 || n_dims > 8) { err = "bad tensor n_dims"; return false; }
            ti.dims.resize(n_dims);
            for (uint32_t d = 0; d < n_dims; ++d) {
                uint64_t dv = 0;
                if (!checked_read(buf, len, pos, &dv, 8)) { err = "truncated tensor dim"; return false; }
                if (dv == 0 || dv > (1ull << 32)) { err = "bad tensor dim"; return false; }
                ti.dims[d] = static_cast<int64_t>(dv);
            }
            if (!checked_read(buf, len, pos, &ti.type, 4) || !checked_read(buf, len, pos, &ti.offset, 8)) {
                err = "truncated tensor meta"; return false;
            }
            uint64_t nel = 1;
            for (int64_t d : ti.dims) {
                if (d > 0 && nel > (std::numeric_limits<uint64_t>::max() / static_cast<uint64_t>(d))) {
                    err = "tensor numel overflow"; return false;
                }
                nel *= static_cast<uint64_t>(d);
            }
            if (ti.type == GGML_TYPE_Q8_0 || ti.type == GGML_TYPE_Q4_0) {
                if ((ti.dims[0] % QK_BLOCK) != 0) {
                    err = "quantized tensor dim[0] not multiple of 32: " + ti.name;
                    return false;
                }
                const size_t blk_sz = (ti.type == GGML_TYPE_Q8_0) ? sizeof(BlockQ8_0) : sizeof(BlockQ4_0);
                const uint64_t nblk = nel / QK_BLOCK;
                if (nblk > (std::numeric_limits<size_t>::max() / blk_sz)) {
                    err = "tensor byte size overflow"; return false;
                }
                ti.nbytes = static_cast<size_t>(nblk) * blk_sz;
            } else {
                size_t tsz = type_size(ti.type);
                if (tsz == 0) { err = "unsupported tensor type: " + std::to_string(ti.type); return false; }
                if (nel > (std::numeric_limits<size_t>::max() / tsz)) {
                    err = "tensor byte size overflow"; return false;
                }
                ti.nbytes = static_cast<size_t>(nel) * tsz;
            }
            infos.push_back(std::move(ti));
        }

        size_t align_sz = alignment;
        if (pos > std::numeric_limits<size_t>::max() - (align_sz - 1)) {
            err = "truncated GGUF data alignment"; return false;
        }
        size_t data_start = (pos + align_sz - 1) & ~(align_sz - 1);
        if (data_start > len) { err = "truncated GGUF data alignment"; return false; }
        data_base = buf + data_start;
        data_size = len - data_start;

        for (auto& ti : infos) {
            if (ti.offset % 8 != 0 || ti.offset > data_size || ti.nbytes > data_size - ti.offset) {
                err = "tensor out of bounds: " + ti.name;
                return false;
            }
            ti.ptr = data_base + ti.offset;
            tensors[ti.name] = std::move(ti);
        }
        return true;
    }

    bool load_file(const std::string& path, std::string& err) {
        FILE* f = std::fopen(path.c_str(), "rb");
        if (!f) { err = "cannot open file: " + path; return false; }
        std::fseek(f, 0, SEEK_END);
        long sz = std::ftell(f);
        std::fseek(f, 0, SEEK_SET);
        if (sz <= 0) { std::fclose(f); err = "empty file"; return false; }
        if (!owned_buf.allocate(static_cast<size_t>(sz))) {
            std::fclose(f); err = "out of memory allocating GGUF buffer"; return false;
        }
        size_t got = std::fread(owned_buf.data(), 1, owned_buf.size(), f);
        std::fclose(f);
        if (got != owned_buf.size()) { err = "short read"; return false; }
        return parse(owned_buf.data(), owned_buf.size(), err);
    }

    bool load_buffer(const uint8_t* ptr, size_t len, std::string& err) {
        if (!owned_buf.assign(ptr, len)) { err = "out of memory allocating GGUF buffer"; return false; }
        return parse(owned_buf.data(), owned_buf.size(), err);
    }

    bool parse_copy(const uint8_t* buf, size_t len, std::string& err) {
        return load_buffer(buf, len, err);
    }

    bool parse_move(std::vector<uint8_t>&& buf, std::string& err) {
        return load_buffer(buf.data(), buf.size(), err);
    }

    std::string get_str(const std::string& k, const std::string& def = "") const {
        auto it = kv_str.find(k);
        return it == kv_str.end() ? def : it->second;
    }
    uint32_t get_u32(const std::string& k, uint32_t def = 0) const {
        auto it = kv_u32.find(k);
        return it == kv_u32.end() ? def : it->second;
    }
    float get_f32(const std::string& k, float def = 0.0f) const {
        auto it = kv_f32.find(k);
        return it == kv_f32.end() ? def : it->second;
    }

    const TensorInfo* find(const std::string& name) const {
        auto it = tensors.find(name);
        return it == tensors.end() ? nullptr : &it->second;
    }
};

// ============================================================================
// Shared LinearI8 row-sum precomputation and weight-loading core
// ============================================================================
inline void compute_row_sums(const int8_t* w, int N, int K, std::vector<int32_t>& row_sum) {
    row_sum.resize(static_cast<size_t>(N));
    for (int n = 0; n < N; ++n) {
        const int8_t* wr = w + static_cast<size_t>(n) * static_cast<size_t>(K);
        int32_t s = 0;
        for (int k = 0; k < K; ++k) s += static_cast<int32_t>(wr[k]);
        row_sum[static_cast<size_t>(n)] = s;
    }
}

struct LinearI8Core {
    const int8_t* w = nullptr;        // [N, K] row-major (when qtype == GGML_TYPE_I8)
    const float* wf = nullptr;        // [N, K] row-major (when qtype == GGML_TYPE_F32)
    const BlockQ8_0* wq8 = nullptr;   // [N, K/32] (when qtype == GGML_TYPE_Q8_0)
    const BlockQ4_0* wq4 = nullptr;   // [N, K/32] (when qtype == GGML_TYPE_Q4_0)
    const float* b = nullptr;         // [N] (nullable)
    std::vector<int32_t> row_sum;     // [N] sum_k w[n, k] for u8 zero-point correction
    float scale = 1.0f;
    int N = 0;
    int K = 0;
    uint32_t qtype = GGML_TYPE_I8;
    bool is_f32 = false;

    bool load_core(
        const GGUFFile& g,
        const std::string& prefix,
        int expected_n_out,
        int expected_n_in,
        bool require_bias,
        bool allow_f32,
        std::string& err,
        const TensorInfo** out_weight_tensor = nullptr
    ) {
        const auto* tw = g.find(prefix + ".weight");
        if (!tw || tw->dims.size() != 2) {
            err = "missing/bad weight: " + prefix + ".weight";
            return false;
        }
        if (expected_n_out > 0 || expected_n_in > 0) {
            if (expected_n_out <= 0 || expected_n_in <= 0 ||
                tw->dims[0] != expected_n_in || tw->dims[1] != expected_n_out) {
                err = "bad shape: " + prefix + ".weight";
                return false;
            }
        }
        K = static_cast<int>(tw->dims[0]);
        N = static_cast<int>(tw->dims[1]);
        if (K <= 0 || N <= 0) {
            err = "bad shape: " + prefix + ".weight";
            return false;
        }

        const auto* tb = g.find(prefix + ".bias");
        b = nullptr;
        if (require_bias) {
            if (!tb || tb->type != GGML_TYPE_F32 || tb->numel() != N) {
                err = "missing/bad bias: " + prefix + ".bias";
                return false;
            }
            b = reinterpret_cast<const float*>(tb->ptr);
        } else if (tb && tb->type == GGML_TYPE_F32 && tb->numel() == N) {
            b = reinterpret_cast<const float*>(tb->ptr);
        }

        qtype = tw->type;
        w = nullptr;
        wf = nullptr;
        wq8 = nullptr;
        wq4 = nullptr;

        if (allow_f32 && tw->type == GGML_TYPE_F32) {
            is_f32 = true;
            wf = reinterpret_cast<const float*>(tw->ptr);
            scale = 1.0f;
            row_sum.clear();
            if (out_weight_tensor) *out_weight_tensor = tw;
            return true;
        }

        if (tw->type == GGML_TYPE_Q8_0) {
            if ((K % QK_BLOCK) != 0) {
                err = "Q8_0 K not multiple of 32: " + prefix + ".weight";
                return false;
            }
            is_f32 = false;
            wq8 = reinterpret_cast<const BlockQ8_0*>(tw->ptr);
            scale = 1.0f;
            row_sum.clear();
            if (out_weight_tensor) *out_weight_tensor = tw;
            return true;
        }

        if (tw->type == GGML_TYPE_Q4_0) {
            if ((K % QK_BLOCK) != 0) {
                err = "Q4_0 K not multiple of 32: " + prefix + ".weight";
                return false;
            }
            is_f32 = false;
            wq4 = reinterpret_cast<const BlockQ4_0*>(tw->ptr);
            scale = 1.0f;
            row_sum.clear();
            if (out_weight_tensor) *out_weight_tensor = tw;
            return true;
        }

        if (tw->type != GGML_TYPE_I8) {
            err = "missing/bad I8 weight: " + prefix + ".weight";
            return false;
        }
        const auto* ts = g.find(prefix + ".scale");
        if (!ts || ts->type != GGML_TYPE_F32 || ts->numel() < 1) {
            err = "missing/bad scale: " + prefix + ".scale";
            return false;
        }

        is_f32 = false;
        w = reinterpret_cast<const int8_t*>(tw->ptr);
        std::memcpy(&scale, ts->ptr, sizeof(float));
        compute_row_sums(w, N, K, row_sum);
        if (out_weight_tensor) *out_weight_tensor = tw;
        return true;
    }
};

// ============================================================================
// Shared SIMD horizontal-sum helpers
// ============================================================================
#if defined(__AVX2__) || (defined(__AVX512F__) && defined(__AVX512BW__))
inline int32_t hsum_epi32_256(__m256i v) {
    __m128i s = _mm_add_epi32(_mm256_castsi256_si128(v), _mm256_extracti128_si256(v, 1));
    s = _mm_add_epi32(s, _mm_shuffle_epi32(s, _MM_SHUFFLE(2, 3, 0, 1)));
    s = _mm_add_epi32(s, _mm_shuffle_epi32(s, _MM_SHUFFLE(1, 0, 3, 2)));
    return _mm_cvtsi128_si32(s);
}

inline float hsum_ps_256(__m256 v) {
    __m128 s = _mm_add_ps(_mm256_castps256_ps128(v), _mm256_extractf128_ps(v, 1));
    s = _mm_add_ps(s, _mm_movehl_ps(s, s));
    s = _mm_add_ss(s, _mm_shuffle_ps(s, s, 1));
    return _mm_cvtss_f32(s);
}
#endif

#if defined(__wasm_simd128__)
inline int32_t hsum_i32x4(v128_t v) {
    return wasm_i32x4_extract_lane(v, 0) + wasm_i32x4_extract_lane(v, 1) +
           wasm_i32x4_extract_lane(v, 2) + wasm_i32x4_extract_lane(v, 3);
}
#endif

#if defined(__ARM_NEON)
inline int32_t hsum_s32_neon(int32x4_t v) {
#if defined(__aarch64__)
    return vaddvq_s32(v);
#else
    int32x2_t s = vadd_s32(vget_low_s32(v), vget_high_s32(v));
    s = vpadd_s32(s, s);
    return vget_lane_s32(s, 0);
#endif
}

inline float hsum_f32_neon(float32x4_t v) {
#if defined(__aarch64__)
    return vaddvq_f32(v);
#else
    float32x2_t s = vadd_f32(vget_low_f32(v), vget_high_f32(v));
    s = vpadd_f32(s, s);
    return vget_lane_f32(s, 0);
#endif
}
#endif

} // namespace gguf_common
