# KEYBOARD_STATUS.md - NikitHamal/Keyboard

Single status file for the Android keyboard. Extend in place.

## Architecture (unchanged, see AGENTS.md)
Kotlin + Compose IME (`NepaliImeService`) + settings app. TinyLM inference is pure Kotlin
(`tlm/TlmNet.kt`, weights packed as `*.tlmw` by `tools/pack_tlm.py`), no onnxruntime, no network permission.
Assets track `NikitHamal/transliterationlm` artifacts (read-only upstream; model training is another agent's job).

## Done earlier (do not redo)
- IME opens: Compose lifecycle / ViewModelStore / SavedStateRegistry owners on the IME DecorView and ComposeView,
  `performAttach()` + `performRestore(null)` before RESUMED, fixed-height input frame, init-order NPE fix.
- TinyLM + lexicon load off the main thread (`ImeRuntime.ensureTlm/ensureLexicon`), LRU cache in `TlmEngine`,
  conflated candidate worker with generation tags.
- `CrashLog` global handler + Diagnostics screen (crash log viewer, test sandbox) in the settings app.

## This session
- BUG FIXED: words were typed twice (`Helloहेल्लो meroमेरो`). Cause: `commitComposition` called
  `finishComposingText()` and then `commitText()`, so the Latin composing text stayed in the field and the
  Devanagari word was appended. Now a single in-place `commitText`. Backspacing the last roman letter also clears
  the composing region instead of leaving one character behind.
- Composing region now shows Devanagari (rule-based preview instantly, upgraded in place to the TinyLM pick when the
  model answers, `CompositionController.applyBest`). Strip shows alternatives. Space/chip commit replaces it.
- Gboard-exact symbol pages: `?123` -> digits row + punctuation, `=\<` flips to page 2 (currency/maths/brackets,
  previously unreachable), `ABC` returns. Labels no longer truncate (`Sym...`).
- Fonts lighter: key caps Regular, strip Regular/Medium, settings SemiBold->Medium; Noto Sans Devanagari is now a
  single variable font (Light..Bold) replacing three static files.
- Slimmer chips: strip candidates are small 12dp tonal rectangles, chevron 32dp, toolbar buttons 30dp, strip 44dp,
  key gap 4dp / radius 9dp, zero shadows (preview bubble shadow removed).
- Settings: choice groups wrap (FlowRow) instead of truncating "System d..."/"AMOLED ...", palette picker is a 2x2
  grid of compact tiles, devanagari sample uses the Devanagari font.
- New launcher icon: flat teal tonal field, cream keycap with Devanagari ka + saffron "A" badge, themed monochrome layer.
- `direct_ne.tsv` synced from transliterationlm (slang table grew 431 -> more rows).

## Next ideas
- Byakaran (grammar) chip in the strip from the sentence layer.
- Per-key long-press hints for the Devanagari layout; trackpad scrub haptics tuning.


## Session: realtime typing pass (latency + upstream sync)
Upstream `transliterationlm` @ 106e9a0: assets (`lex_ne.tsv`, `direct_ne.tsv`, config, vocab, ctx vocab) were already identical;
the engine rules were not. Ported into `tlm/TlmEngine.kt`: sorry/सरी, उन्छु->उँछु, काठमाडौँ direct fix, पानी/पनि and बुबा
clause rules, छु/ला bias, short-nasal penalty, ब/व guard, extra honorific verbs, ctx skip for k/baba/paani.

Measured with the JVM harness (`tools/tlm_jvm_check/LatencyBench.kt`, 2 vCPU x86, warm): per-keystroke rank went from
~19.6 ms avg (77 ms max) to ~7 ms avg / 13 ms p90 with byte-identical output on 1200 roman inputs x 5 contexts
(`Parity.kt`: diff of old vs new engine = 0 lines).

Engine (`tlm/TlmNet.kt`): 4-accumulator matvec, table GELU, allocation-free decoder step with per-thread scratch,
candidate scoring split across up to 3 helper threads (own KV cache each), allocation-free beam search, context scorer skips
padding rows, cancellable beam (`TlmStale`), deep request reuses a shallow result when no beam was needed, Keys without
per-word Regex compilation (lexicon load ~2x faster), common-word warm-up on a background thread (`TlmLoader.warmup`).

Android pipeline:
- `CandidateEngine`: dedicated display-priority worker (`util/WorkerThreads`), results posted to main with a Handler (the
  worker never waits for the UI), beam search aborts when a newer key arrives, `awaitPublished()` for Space.
- Space never runs the model on the main thread any more (it used to block on the engine lock): it takes the worker's result
  for the current word (<=45 ms wait) and otherwise commits exactly what is on screen.
- `CompositionController` keeps a mirror of the text left of the caret, so `getTextBeforeCursor` (blocking binder call) is no
  longer made on word starts, shift refresh, backspace or prediction. Invalidated on focus change, caret jump, Enter action.
- Backspace inside a word re-shows the model spelling already computed for that prefix on the same frame.
- One UI state publish per key instead of two; suggestion strip hidden no longer disables model upgrade of the composing word.
- Settings Home shows rolling keystroke latency (`util/TlmStats`).
- New launcher icon: crimson flat field, cream keycap with real Noto Sans Devanagari na outline in front of a saffron keycap with
  Outfit "a" (glyphs cut out with even-odd fill, themed monochrome layer uses the same geometry).

## Next ideas
- On-device check of p95 latency (Home -> Engine card). If still high on low-end devices lower `TlmTuning.maxHelperThreads`.
- Baseline profile for the inference kernels.


## Session: realtime pass 3 (upstream check, ctx cache, non-blocking exact Space, baseline profile, new icon)
Upstream `transliterationlm` @ 794d9d1: re-packed `encoder/decoder/ctx.int8.onnx` with `tools/pack_tlm.py` and compared byte-for-byte with
`assets/tlm/{s2s,ctx}.tlmw` (identical), text assets identical, engine rules already ported -> nothing to sync.

Latency/precision changes (all behaviour-preserving):
- `KtCtx` caches the transformer output per context window (`hCache`, 96 entries). The window only depends on the words LEFT of the caret,
  so every extra letter of the same word skips the whole 2-layer pass and only does one dot product per candidate (identical scores).
- Space no longer blocks the main thread for up to 45 ms and no longer commits a pre-beam answer for unseen words. `CandidateEngine` tags each
  result `isFinal` (no beam pending). If the final result is not ready, Space is parked (`pendingSpaceGeneration`), the composing word stays on
  screen, and the space commit happens the instant the final result arrives (or after 160 ms, or when any other input comes - `flushPendingSpace()`).
- Warm-up thread no longer inverts priorities: it ran at BACKGROUND priority while holding the engine lock, so a keystroke could wait on a
  throttled thread. It now runs at default priority and yields while the user is typing (`TlmTuning.userIsTyping`).
- Hand-written baseline profile (`app/src/main/baseline-prof.txt`, wildcard rules for tlm/engine/ime/keyboard/util/data) + explicit
  `androidx.profileinstaller` so the kernels are AOT-compiled on sideloaded installs instead of running interpreted.
- New launcher icon: flat deep-teal field, cream squircle keycap with the Devanagari ka cut out, saffron badge with Roman A cut out
  (real glyph outlines, boolean-difference geometry, no fill-rule dependence, inside the 66dp safe zone, themed monochrome layer).


## Session: web-engine parity (session 42 ensemble), literal chip first, realtime tiers, new icon
Upstream `transliterationlm` @ 253a6b5 (web app = `docs/tlm.js`) had moved far past our port. Now mirrored in `tlm/TlmEngine.kt` + `tlm/TlmEnsemble.kt`:
- **Ensemble** `main + m2 + a4kd` (`config.json` -> `ensemble`): `EnsembleNeural` = web `Transliterator._score/_beam` (Dual-Core: base = main+m2 mean,
  specialist = a4kd (lower-case vocab), capped veto, single-word common protection, beam = union of member beams re-scored).
  `m2.tlmw` / `a4kd.tlmw` packed with `tools/pack_tlm.py` (`tools/sync_tlm.sh` now repacks them), vocab/config copied as `<name>_vocab.json` / `<name>_config.json`.
- **Layer 1/3 rules from the web engine**: informal-typing view (`normRoman`, `altRoman`, `alt_pen`), FSM filter for beam words, `dfloor` for curated entries,
  s35 shield (`sh_tau/sh_att/sh_beam/sh_lock`), `cap_common`, new `canon` rules (lagirahechha, खायेर->खाएर), new `agree` rules (म/मा, पारा, खान, पानी, 1s/1p/2 agreement),
  `सक्नु` joining, `हुनुभयो`/`पर्छ` joining, `सँगै`/`तिर` exceptions, `!` definitive entries in `direct_ne.tsv`.
- **Stage 1.5 stem-bigram LM** (`CompactLM`, `subword_lm.tsv`): Viterbi over consecutive roman words; on the keyboard the already committed word left of the caret seeds the chain.
- Assets synced: `config.json` (new hybrid params), `lex_ne.tsv`, `direct_ne.tsv`, `ctx.tlmw` (re-packed, differed), `subword_lm.tsv`.
- Intentional deviation: `canon` no longer rewrites काठमाडौँ (web does not either).

Strip order: the **letters as typed are now the FIRST chip** (Gboard order), the TinyLM pick is the highlighted chip right behind it, alternatives follow.
The composing text and Space still use the model pick (first non-literal chip; Latin for English/keep words).

Realtime design (two tiers, nothing blocks the UI):
1. keystroke -> `CandidateEngine` worker runs the **fast tier** (main model only, same ~7 ms path as before) and publishes immediately;
2. then the **deep tier** (full ensemble + LM) runs on the same worker, aborts the moment a newer key arrives (`TlmStale` between members), and upgrades the strip/composing word in place.
   If the ensemble answer is already cached the fast request returns it directly. Space parks (<=160 ms) until the deep answer exists, as before.
3. Loading is staged: main model first (typing works), then `TlmLoader.attachExtras` attaches ensemble + LM in the background. Settings -> Engine tile shows Warming up / Ensemble.
Home screen latency line now also reports ensemble p50/p95.

New launcher icon (flat, no gradients/shadows): crimson tonal field, cream keycap (face + lip) with a hand-drawn stroke Devanagari ka, saffron keycap with Roman a,
all inside the 66dp safe zone; themed monochrome layer is outline/stroke only.

Not compiled locally (no JDK/kotlinc in the sandbox, CI only). CI run 43714642665 @ 25cc5cc: green, APK `nepali-keyboard-25cc5cc.apk` (15.0 MB) published as artifact. Not yet measured on a device.

## Next ideas
- Byakaran (grammar) chip in the strip (the joins/agree results are used already, no separate chip yet).
- On-device p95 check of the ensemble tier; if high lower `TlmTuning.maxHelperThreads` or score members in parallel.

## Engine Upgrade (v6 Pro)

- Upgraded on-device neural weights from the legacy 3-model ensemble (`s2s` + `m2` + `a4kd` + `subword_lm.tsv`, 21 MB) to unified `v6_pro` (`s2s.tlmw` 5.9 MB + `ctx.tlmw` 3.6 MB + `lex_ne.tsv` 3.9 MB = 14 MB total).
- Single-pass ARM64 NEON inference with zero background ensemble lag.
- Full 1:1 harness parity with `model/hybrid.py` and `docs/tlm.js`: ZWJ half-ra FSM, direct-stem vibhakti morphology, broadened `ये -> ए` canonicalization, `_ctx` JOIN-disambiguation & caching, and Padayog guards (`प्रति`, `सँगै`, `भन्दा`, `मा`).

## v6 Pro prefix rankings and upstream sync

The keyboard now ships 3,999 precomputed Roman prefix rankings from its own dictionaries, warm-up words and English keep list. `TlmPrefixTable` checks the model fingerprint and checksum on load. Unknown keys and unavailable tables use live inference. Sentence context, agreement and Padayog still run for each request. The table is 1,605,017 bytes before APK compression. Regeneration and replay instructions are in `tools/tlm_jvm_check/README.md`.

`tools/sync_tlm.sh` now selects `docs/model/v6_pro` and the shared context and dictionary files. An isolated sync from `TransliterationLM` at `a0e2ed32` reproduced all seven model assets byte for byte. The Kotlin tokenizer preserves quoted words, mixed-case links and Unicode identifiers. Only one ordinary space allows a Padayog join.

The JVM replay used 47 upstream Byakaran sentences and 887 incremental suggestion requests. The table covered 863 requests. Against `825d881`, the median of three runs per version gave mean latency of 13.97 → 1.25 ms and p95 of 39.87 → 1.15 ms. A separate 291-distinct-prefix run averaged 34.08 → 10.94 ms on the initial pass. Both comparisons matched every ordered suggestion and join flag. These are host JVM engine timings. Device latency and the release build still need Android verification.

## Engine Upgrade (v8 Compact)

- Upgraded the single bundled on-device character transducer from `v6_pro` (6 enc / 2 dec, 5.9 MB) to `v8_compact` (5 enc / 3 dec, 6.1 MB `s2s.tlmw`) from `NikitHamal/transliterationlm` @ `6f2abf20`, keeping `ctx.tlmw` (3.7 MB) and single-pass native C++ NEON inference without multi-model ensemble overhead.
- Synced `tools/pack_tlm.py`, `tools/sync_tlm.sh`, `config.json` (calibrated `v8_compact` hybrid parameters and 52 suffixes while preserving Keyboard's `keep_tiers` and merged `keep` list), and `direct_ne.tsv` (upstream PR #46 lock cleanup plus Keyboard's slang and Layer-1 informal entries).
- Synced `TlmEngine.kt` with upstream `model/hybrid.py` / `docs/tlm.js`: added `ctx_temp`, `ctx_min_lp`, and `join_hon` config support, and fixed `ctxPass()` OOV floor to use `min` (not `max`) of known candidate log-probs.
- Regenerated `app/src/main/assets/tlm/prefixes.bin` (1,618,601 bytes) for `v8_compact` and verified with `LexiconCheckKt`, `RuntimeCheckKt`, `HarnessKt`, `tools/pack_tlm.py --check`, `tools/verify_transliteration.py --coverage`, and Gradle unit/release/native builds.

## Engine v11 Tiny
- `s2s.q8_0.gguf` 6.4 -> 3.2 MB, plus `freq_ne.bin` (how common a spelling is, 2.4 MB) read by `TlmFreqTab`. All engine assets together 16.8 -> 15.7 MB.
- A word typed on its own keeps its curated spelling (`garye` गरेँ). Numbers and Latin words next to a word count as context (`6:30 baje` बजे).
- `ali`, `baje` and `ki` suggest the common word first (अलि, बजे, कि).
- `prefixes.bin` regenerated (fingerprint version 3). `tools/sync_tlm.sh` copies the new files and leaves the keyboard's own `lex_ne.tsv` alone.
- Compared with the previous engine: short chat 77.0 -> 87.6 % exact, chat sentences 53.8 -> 60.1 %, JVM word ranking 66 -> 31 ms median. Long formal paragraphs are slightly worse (word error 6.1 -> 6.6 %).
- iOS `NepaliKeyboardTLM` mirrors `TlmFreqTab` with memory-mapped `freq_ne.bin` (`.mappedIfSafe`) and fingerprint version 3 validation.
