// Host C++17 unit test and abort-latency benchmark for tlm_gguf.hpp cancellation polling.
//
// Build & run from repo root:
//   g++ -std=c++17 -O3 -fno-math-errno -ffp-contract=fast -fno-exceptions -fno-rtti -Wall -Wextra -pthread -Iapp/src/main/cpp tools/test_tlm_gguf_cancel.cpp -o /tmp/test_tlm_gguf_cancel && /tmp/test_tlm_gguf_cancel

#include "tlm_gguf.hpp"

#include <atomic>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <string>
#include <thread>
#include <vector>

namespace {

#define CHECK(cond, msg)                                                           \
    do {                                                                           \
        if (!(cond)) {                                                             \
            std::fprintf(stderr, "FAIL [%s:%d]: %s\n", __FILE__, __LINE__, (msg)); \
            std::exit(1);                                                          \
        }                                                                          \
    } while (0)

std::vector<uint8_t> read_file(const std::string& path) {
    std::ifstream f(path, std::ios::binary | std::ios::ate);
    if (!f) return {};
    const auto sz = f.tellg();
    if (sz <= 0) return {};
    f.seekg(0, std::ios::beg);
    std::vector<uint8_t> buf(static_cast<size_t>(sz));
    f.read(reinterpret_cast<char*>(buf.data()), sz);
    return buf;
}

bool floats_bit_identical(const std::vector<float>& a, const std::vector<float>& b) {
    if (a.size() != b.size()) return false;
    return a.empty() || std::memcmp(a.data(), b.data(), a.size() * sizeof(float)) == 0;
}

bool enc_bit_identical(const tlm_gguf::EncState& a, const tlm_gguf::EncState& b) {
    if (a.src_ids != b.src_ids) return false;
    if (!floats_bit_identical(a.pad_bias, b.pad_bias)) return false;
    if (!floats_bit_identical(a.mem, b.mem)) return false;
    if (a.ck.size() != b.ck.size() || a.cv.size() != b.cv.size()) return false;
    for (size_t i = 0; i < a.ck.size(); ++i) {
        if (!floats_bit_identical(a.ck[i], b.ck[i])) return false;
        if (!floats_bit_identical(a.cv[i], b.cv[i])) return false;
    }
    return true;
}

bool beam_bit_identical(const std::vector<tlm_gguf::BeamResult>& a,
                        const std::vector<tlm_gguf::BeamResult>& b) {
    if (a.size() != b.size()) return false;
    for (size_t i = 0; i < a.size(); ++i) {
        if (a[i].ids != b[i].ids) return false;
        if (std::memcmp(&a[i].score, &b[i].score, sizeof(float)) != 0) return false;
    }
    return true;
}

}  // namespace

int main(int argc, char** argv) {
    const std::string asset_dir = (argc > 1) ? argv[1] : "app/src/main/assets/tlm";
    const std::string s2s_path = asset_dir + "/s2s.q8_0.gguf";
    const std::string ctx_path = asset_dir + "/ctx.q8_0.gguf";

    auto s2s_buf = read_file(s2s_path);
    CHECK(!s2s_buf.empty(), "failed to read s2s.q8_0.gguf");
    tlm_gguf::Seq2SeqModel s2s;
    std::string err;
    CHECK(s2s.load_from_buffer(s2s_buf.data(), s2s_buf.size(), err), err.c_str());

    auto ctx_buf = read_file(ctx_path);
    CHECK(!ctx_buf.empty(), "failed to read ctx.q8_0.gguf");
    tlm_gguf::CtxModel ctx;
    CHECK(ctx.load_from_buffer(ctx_buf.data(), ctx_buf.size(), err), err.c_str());

    std::printf("Loaded s2s (D=%d enc=%d dec=%d) and ctx (D=%d layers=%d win=%d)\n",
                s2s.D, s2s.n_enc, s2s.n_dec, ctx.D, ctx.n_layers, ctx.win_len);

    // Prepare realistic test inputs.
    const std::vector<int32_t> src = {3, 14, 5, 16, 5, 12, 9, 11, 5, 18};
    const int M = 48;
    std::vector<int32_t> flat;
    std::vector<int32_t> offsets(M + 1, 0);
    std::vector<std::vector<int32_t>> seqs(M);
    for (int i = 0; i < M; ++i) {
        seqs[i].push_back(1);
        int len = 8 + (i % 7);
        for (int j = 0; j < len; ++j) {
            seqs[i].push_back(3 + ((i * 7 + j * 13) % (s2s.n_tgt - 4)));
        }
        seqs[i].push_back(2);
        flat.insert(flat.end(), seqs[i].begin(), seqs[i].end());
        offsets[i + 1] = static_cast<int32_t>(flat.size());
    }

    std::vector<int32_t> ctx_win(static_cast<size_t>(ctx.win_len), 0);
    for (int t = 0; t < ctx.win_len; ++t) {
        ctx_win[t] = (t == ctx.win_len / 2) ? 1 : (10 + t * 17);
    }
    std::vector<int32_t> ctx_cands(32);
    for (size_t i = 0; i < ctx_cands.size(); ++i) {
        ctx_cands[i] = static_cast<int32_t>(50 + i * 29);
    }

    // ------------------------------------------------------------------------
    // 1. Bit-identical uncancelled outputs (default null token vs active token)
    // ------------------------------------------------------------------------
    std::atomic<int64_t> flag{42};
    const tlm_gguf::CancelToken active_tok{&flag, 42};
    const tlm_gguf::CancelToken stale_tok{&flag, 41};

    auto enc_base = s2s.encode(src.data(), static_cast<int>(src.size()));
    bool enc_cancelled = true;
    auto enc_tok = s2s.encode(src.data(), static_cast<int>(src.size()), active_tok, &enc_cancelled);
    CHECK(!enc_cancelled, "active encode must not be cancelled");
    CHECK(enc_bit_identical(enc_base, enc_tok), "encode output differs with active CancelToken");

    std::vector<float> score_base(M, -1e9f);
    CHECK(s2s.score_flat(enc_base, flat.data(), offsets.data(), M, score_base.data()),
          "default score_flat must succeed");
    std::vector<float> score_tok(M, -1e9f);
    CHECK(s2s.score_flat(enc_base, flat.data(), offsets.data(), M, score_tok.data(), active_tok),
          "active score_flat must succeed");
    CHECK(floats_bit_identical(score_base, score_tok), "score_flat output differs with active CancelToken");

    // Verify CLI/test wrappers remain bit-identical.
    auto score_vec = s2s.score(enc_base, seqs);
    CHECK(floats_bit_identical(score_base, score_vec), "Seq2SeqModel::score wrapper mismatch");
    auto dec_full = s2s.decode_full(enc_base, seqs[0].data(), static_cast<int>(seqs[0].size()) - 1);
    CHECK(dec_full.size() == (seqs[0].size() - 1) * static_cast<size_t>(s2s.n_tgt),
          "decode_full size mismatch");

    auto beam_base = s2s.beam(enc_base, 8, 34);
    CHECK(!beam_base.empty(), "beam_base should be non-empty");
    bool beam_cancelled = true;
    auto beam_tok = s2s.beam(enc_base, 8, 34, active_tok, &beam_cancelled);
    CHECK(!beam_cancelled, "active beam must not be cancelled");
    CHECK(beam_bit_identical(beam_base, beam_tok), "beam output differs with active CancelToken");

    std::vector<float> ctx_base(ctx_cands.size(), 0.0f);
    CHECK(ctx.score(ctx_win.data(), ctx_cands.data(), static_cast<int>(ctx_cands.size()), ctx_base.data()),
          "default CtxModel::score must succeed");
    std::vector<float> ctx_tok(ctx_cands.size(), 0.0f);
    CHECK(ctx.score(ctx_win.data(), ctx_cands.data(), static_cast<int>(ctx_cands.size()), ctx_tok.data(), active_tok),
          "active CtxModel::score must succeed");
    CHECK(floats_bit_identical(ctx_base, ctx_tok), "CtxModel::score output differs with active CancelToken");

    std::printf("PASS: bit-identical uncancelled outputs\n");

    // ------------------------------------------------------------------------
    // 2. Pre-cancelled immediate abort
    // ------------------------------------------------------------------------
    {
        bool c = false;
        auto e = s2s.encode(src.data(), static_cast<int>(src.size()), stale_tok, &c);
        CHECK(c && e.mem.empty(), "pre-cancelled encode must abort");

        std::vector<float> tmp_sc(M, -1e9f);
        CHECK(!s2s.score_flat(enc_base, flat.data(), offsets.data(), M, tmp_sc.data(), stale_tok),
              "pre-cancelled score_flat must abort");

        c = false;
        auto b = s2s.beam(enc_base, 8, 34, stale_tok, &c);
        CHECK(c && b.empty(), "pre-cancelled beam must abort");

        std::vector<float> tmp_ctx(ctx_cands.size(), 0.0f);
        CHECK(!ctx.score(ctx_win.data(), ctx_cands.data(), static_cast<int>(ctx_cands.size()), tmp_ctx.data(), stale_tok),
              "pre-cancelled CtxModel::score must abort");
    }
    std::printf("PASS: pre-cancelled immediate aborts\n");

    // ------------------------------------------------------------------------
    // 3. Mid-loop cancellation & clean scratch reuse across all 4 entry points
    // ------------------------------------------------------------------------
    using clock = std::chrono::steady_clock;

    // 3a. Mid-loop encode cancellation (use a longer 28-token source so encode spans >1ms)
    {
        std::vector<int32_t> long_src(28);
        for (size_t i = 0; i < long_src.size(); ++i) long_src[i] = 3 + static_cast<int32_t>(i % 20);
        bool aborted_mid = false;
        for (int attempt = 0; attempt < 20 && !aborted_mid; ++attempt) {
            std::atomic<int64_t> f{1};
            std::atomic<bool> go{false};
            std::thread t([&]() {
                while (!go.load(std::memory_order_acquire)) {}
                std::this_thread::sleep_for(std::chrono::microseconds(200));
                f.store(2, std::memory_order_release);
            });
            bool c = false;
            go.store(true, std::memory_order_release);
            auto e = s2s.encode(long_src.data(), static_cast<int>(long_src.size()), {&f, 1}, &c);
            t.join();
            if (c) {
                CHECK(e.mem.empty(), "cancelled encode must return empty EncState");
                aborted_mid = true;
            }
        }
        CHECK(aborted_mid, "encode did not cancel mid-loop");
        // Verify scratch reuse after aborted encode
        auto enc_after = s2s.encode(src.data(), static_cast<int>(src.size()));
        CHECK(enc_bit_identical(enc_base, enc_after), "encode scratch corrupted after abort");
    }

    // 3b. Mid-loop score_flat cancellation + scratch reuse
    {
        std::atomic<int64_t> f{1};
        std::atomic<bool> go{false};
        std::thread t([&]() {
            while (!go.load(std::memory_order_acquire)) {}
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
            f.store(2, std::memory_order_release);
        });
        std::vector<float> tmp_sc(M, -1e9f);
        go.store(true, std::memory_order_release);
        bool ok = s2s.score_flat(enc_base, flat.data(), offsets.data(), M, tmp_sc.data(), {&f, 1});
        t.join();
        CHECK(!ok, "score_flat must abort mid-loop");

        std::vector<float> sc_after(M, -1e9f);
        CHECK(s2s.score_flat(enc_base, flat.data(), offsets.data(), M, sc_after.data()),
              "post-abort score_flat must succeed");
        CHECK(floats_bit_identical(score_base, sc_after), "score_flat scratch corrupted after abort");
    }

    // 3c. Mid-loop beam cancellation + scratch reuse
    {
        std::atomic<int64_t> f{1};
        std::atomic<bool> go{false};
        std::thread t([&]() {
            while (!go.load(std::memory_order_acquire)) {}
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
            f.store(2, std::memory_order_release);
        });
        bool c = false;
        go.store(true, std::memory_order_release);
        auto b = s2s.beam(enc_base, 8, 34, {&f, 1}, &c);
        t.join();
        CHECK(c && b.empty(), "beam must abort mid-loop");

        auto beam_after = s2s.beam(enc_base, 8, 34);
        CHECK(beam_bit_identical(beam_base, beam_after), "beam scratch corrupted after abort");
    }

    // 3d. Mid-loop CtxModel::score cancellation + scratch reuse
    {
        bool aborted_mid = false;
        for (int attempt = 0; attempt < 50 && !aborted_mid; ++attempt) {
            std::atomic<int64_t> f{1};
            std::atomic<bool> go{false};
            std::thread t([&]() {
                while (!go.load(std::memory_order_acquire)) {}
                std::this_thread::sleep_for(std::chrono::microseconds(50));
                f.store(2, std::memory_order_release);
            });
            std::vector<float> tmp_ctx(ctx_cands.size(), 0.0f);
            go.store(true, std::memory_order_release);
            bool ok = ctx.score(ctx_win.data(), ctx_cands.data(), static_cast<int>(ctx_cands.size()), tmp_ctx.data(), {&f, 1});
            t.join();
            if (!ok) aborted_mid = true;
        }
        CHECK(aborted_mid, "CtxModel::score did not cancel mid-loop");

        std::vector<float> ctx_after(ctx_cands.size(), 0.0f);
        CHECK(ctx.score(ctx_win.data(), ctx_cands.data(), static_cast<int>(ctx_cands.size()), ctx_after.data()),
              "post-abort CtxModel::score must succeed");
        CHECK(floats_bit_identical(ctx_base, ctx_after), "CtxModel scratch corrupted after abort");
    }

    std::printf("PASS: mid-loop cancellation and clean scratch reuse\n");

    // ------------------------------------------------------------------------
    // 4. Abort-latency benchmark (score_flat & beam)
    // ------------------------------------------------------------------------
    const int runs = 10;
    double score_total = 0.0, score_abort = 0.0;
    double beam_total = 0.0, beam_abort = 0.0;

    for (int r = 0; r < runs; ++r) {
        // score_flat
        {
            std::atomic<int64_t> f{1};
            std::atomic<bool> go{false};
            clock::time_point cancel_tp;
            std::thread t([&]() {
                while (!go.load(std::memory_order_acquire)) {}
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
                cancel_tp = clock::now();
                f.store(2, std::memory_order_release);
            });
            std::vector<float> tmp_sc(M, -1e9f);
            auto t0 = clock::now();
            go.store(true, std::memory_order_release);
            bool ok = s2s.score_flat(enc_base, flat.data(), offsets.data(), M, tmp_sc.data(), {&f, 1});
            auto t1 = clock::now();
            t.join();
            CHECK(!ok, "benchmark score_flat should cancel");
            score_total += std::chrono::duration<double, std::milli>(t1 - t0).count();
            score_abort += std::chrono::duration<double, std::milli>(t1 - cancel_tp).count();
        }
        // beam
        {
            std::atomic<int64_t> f{1};
            std::atomic<bool> go{false};
            clock::time_point cancel_tp;
            std::thread t([&]() {
                while (!go.load(std::memory_order_acquire)) {}
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
                cancel_tp = clock::now();
                f.store(2, std::memory_order_release);
            });
            bool c = false;
            auto t0 = clock::now();
            go.store(true, std::memory_order_release);
            auto res = s2s.beam(enc_base, 8, 34, {&f, 1}, &c);
            auto t1 = clock::now();
            t.join();
            CHECK(c && res.empty(), "benchmark beam should cancel");
            beam_total += std::chrono::duration<double, std::milli>(t1 - t0).count();
            beam_abort += std::chrono::duration<double, std::milli>(t1 - cancel_tp).count();
        }
    }

    std::printf("AFTER score_flat (M=%d): avg_total=%.3f ms, avg_abort_latency=%.3f ms\n",
                M, score_total / runs, score_abort / runs);
    std::printf("AFTER beam (K=8, max_steps=34): avg_total=%.3f ms, avg_abort_latency=%.3f ms\n",
                beam_total / runs, beam_abort / runs);

    CHECK(score_abort / runs < 15.0, "score_flat abort latency unexpectedly high");
    CHECK(beam_abort / runs < 15.0, "beam abort latency unexpectedly high");
    std::printf("ALL TESTS PASSED\n");
    return 0;
}
