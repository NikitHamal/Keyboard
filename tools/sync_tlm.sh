#!/usr/bin/env bash
# Refresh the bundled TinyLM models from NikitHamal/transliterationlm (read-only upstream, web app = docs/).
# ONNX is NOT shipped: tools/pack_tlm.py converts the int8 ONNX files into tiny *.tlmw weight files
# for the pure-Kotlin core (tlm/TlmNet.kt), which removes ~60 MB of onnxruntime native libraries from the APK.
# Needs: pip install numpy onnx.   Usage: tools/sync_tlm.sh /path/to/transliterationlm
set -euo pipefail
SRC=${1:-/tmp/tlm_ref}
M="$SRC/docs/model"
DST=app/src/main/assets/tlm
# v8 Compact has its own transducer, config and vocab. Context and dictionaries are shared.
# Note: config.json, lex_ne.tsv, and direct_ne.tsv carry Keyboard-specific keep_tiers and slang entries;
# review git diff after syncing so those additions are preserved before packing lex_ne.tlx.
cp "$M/v8_compact/config.json" "$M/v8_compact/vocab.json" "$M/lex_ne.tsv" "$M/direct_ne.tsv" "$M/ctx_vocab.txt" "$DST/"
"${PYTHON:-python3}" - "$M" "$DST" <<'PY'
import sys
sys.path.insert(0, "tools")
import pack_tlm as pk
M, D = sys.argv[1], sys.argv[2]
pk.pack_seq2seq(f"{M}/v8_compact/encoder.int8.onnx", f"{M}/v8_compact/decoder.int8.onnx", f"{D}/s2s.tlmw")
pk.pack_ctx(f"{M}/ctx.int8.onnx", f"{D}/ctx.tlmw")
PY
"${PYTHON:-python3}" tools/pack_lexicon.py "$DST/lex_ne.tsv" "$DST/lex_ne.tlx"
echo "Assets synced from $(git -C "$SRC" rev-parse --short HEAD)."
echo "Regenerate prefixes.bin with GeneratePrefixes.kt (tools/tlm_jvm_check/README.md)."
