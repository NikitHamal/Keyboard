#!/usr/bin/env bash
# Refresh the bundled TinyLM text/config/lexicon assets from NikitHamal/transliterationlm (read-only upstream, web app = docs/).
# GGUF model weights (s2s.q8_0.gguf, ctx.q8_0.gguf) are shipped directly and updated separately;
# this script syncs the text/config/lexicon files and repacks lex_ne.tlx.
# Usage: tools/sync_tlm.sh /path/to/transliterationlm
set -euo pipefail
SRC=${1:-/tmp/tlm_ref}
M="$SRC/docs/model"
DST=app/src/main/assets/tlm
# v8 Compact has its own transducer, config and vocab. Context and dictionaries are shared.
# Note: config.json, lex_ne.tsv, and direct_ne.tsv carry Keyboard-specific keep_tiers and slang entries;
# review git diff after syncing so those additions are preserved before packing lex_ne.tlx.
cp "$M/v8_compact/config.json" "$M/v8_compact/vocab.json" "$M/lex_ne.tsv" "$M/direct_ne.tsv" "$M/ctx_vocab.txt" "$DST/"
"${PYTHON:-python3}" tools/pack_lexicon.py "$DST/lex_ne.tsv" "$DST/lex_ne.tlx"
echo "Assets synced from $(git -C "$SRC" rev-parse --short HEAD)."
echo "Regenerate prefixes.bin with GeneratePrefixes.kt (tools/tlm_jvm_check/README.md)."
