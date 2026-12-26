#!/usr/bin/env bash
# Refresh the bundled typing model from NikitHamal/transliterationlm (docs/model).
# The int8 ONNX files become GGUF files for the native core (cpp/tlm_gguf.hpp) and the pure-Kotlin fallback (tlm/TlmNet.kt).
# Needs: pip install numpy.   Usage: tools/sync_tlm.sh /path/to/transliterationlm
set -euo pipefail
SRC=${1:-/tmp/tlm_ref}
M="$SRC/docs/model"
DST=app/src/main/assets/tlm
PY=${PYTHON:-python3}
"$PY" "$SRC/scripts/convert_tlm_gguf.py" --src "$M/v11_tiny" --out "$DST/s2s.q8_0.gguf"
"$PY" "$SRC/scripts/convert_tlm_gguf.py" --ctx "$M/ctx.int8.onnx" --out "$DST/ctx.q8_0.gguf"
cp "$M/v11_tiny/vocab.json" "$M/direct_ne.tsv" "$M/ctx_vocab.txt" "$M/freq_ne.bin" "$DST/"
# lex_ne.tsv is not copied: the keyboard has its own extra words in it.
# config.json keeps the keyboard's own keep words and chat tiers; only the model shape and scoring values come from upstream.
"$PY" - "$M/v11_tiny/config.json" "$DST/config.json" <<'PY'
import json, sys
new, old = (json.load(open(p, encoding="utf-8")) for p in sys.argv[1:])
for k in ("model_name", "cfg", "d", "suffixes", "join"):
    old[k] = new[k]
old["hybrid"] = {k: v for k, v in new["hybrid"].items() if k not in ("sw_w", "sw_temp")}
open(sys.argv[2], "w", encoding="utf-8").write(json.dumps(old, ensure_ascii=False, separators=(",", ":")) + "\n")
PY
"$PY" tools/pack_lexicon.py "$DST/lex_ne.tsv" "$DST/lex_ne.tlx"
echo "Assets synced from $(git -C "$SRC" rev-parse --short HEAD)."
echo "Regenerate prefixes.bin with GeneratePrefixes.kt (tools/tlm_jvm_check/README.md)."
