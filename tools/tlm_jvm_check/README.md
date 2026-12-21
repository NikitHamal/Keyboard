# TinyLM JVM checks

Run from the repository root with JDK 21, Kotlin 2.1+ and `org.json:json:20231013`.
These checks exercise the Kotlin engine with the bundled weights. Android uses different math kernels, so measure device latency separately.

```bash
kotlinc -cp json-20231013.jar app/src/main/java/np/com/nepalikeyboard/tlm/Tlm*.kt \
  tools/tlm_jvm_check/{Harness,LatencyBench,Replay,Parity,RuntimeCheck,GeneratePrefixes,GenerateLexicon,LexiconCheck}.kt -d out
CP="out:<kotlin-stdlib.jar>:json-20231013.jar"
java -Dfile.encoding=UTF-8 -cp "$CP" LexiconCheckKt
java -Dfile.encoding=UTF-8 -cp "$CP" RuntimeCheckKt
java -Dfile.encoding=UTF-8 -cp "$CP" HarnessKt
java -Dfile.encoding=UTF-8 -cp "$CP" LatencyBenchKt /tmp/current
java -Dfile.encoding=UTF-8 -cp "$CP" ReplayKt /path/to/transliterationlm/data/gold/byakaran_benchmark.json /tmp/current-replay.txt
```

Replace `<kotlin-stdlib.jar>` with its path. Use `;` between classpath entries on Windows. `RuntimeCheckKt` checks
text boundaries and compares live inference with table lookups, including fallback after a checksum failure.
`LatencyBenchKt` measures distinct prefixes at sentence start, then the same keys after `मेरो `, then a repeat edit.
`ReplayKt` types each word from the supplied `ne_sentences` array one letter at a time, accepting the first suggestion
or the literal for English keep words. It starts with an empty left context for each sentence, ignoring punctuation.
The timers cover `suggest()` through the final result. They exclude model loading, UI dispatch and output formatting.
Compare the optional output files across runs to verify every ordered suggestion and join flag. `ParityKt output.txt romans.txt`
accepts an arbitrary list with one Roman word per line.

## Regenerating the binary lexicon index

`app/src/main/assets/tlm/lex_ne.tlx` is a versioned (`TLX1`), CRC32-verified binary compilation of `lex_ne.tsv` that stores
the pre-sorted word table, frequencies, `full`, `nn`, `snap`, and `sortedKeys` structures. `tools/sync_tlm.sh` regenerates
it automatically via `tools/pack_lexicon.py`, and `GenerateLexiconKt` produces byte-identical output from the Kotlin engine:

```bash
java -Dfile.encoding=UTF-8 -cp "$CP" GenerateLexiconKt
java -Dfile.encoding=UTF-8 -cp "$CP" LexiconCheckKt
```

## Regenerating the prefix table

`app/src/main/assets/tlm/prefixes.bin` contains first-word and sentence rankings for prefixes of the bundled direct
entries, curated Roman keys and aliases, warm-up words and alphabetic English keep words. It stores the model's scores
and candidate kinds. The keyboard still evaluates context, agreement and joins at the caret. The generator reads only
bundled assets and the warm-up list. No benchmark or user input goes into the table.

After syncing the v8 Compact model with `tools/sync_tlm.sh` or changing these dictionaries, run the following with the
classes compiled above. For changes to ranking logic, first bump the version byte in `TlmPrefixTable.Fingerprint`
and recompile. The generator bypasses the old table and verifies every decoded ranking before saving the file.

```bash
java -Dfile.encoding=UTF-8 -cp "$CP" GeneratePrefixesKt
java -Dfile.encoding=UTF-8 -cp "$CP" RuntimeCheckKt
```

The loader checks the ranking version, model and dictionary bytes, and the table checksum. It falls back to live
inference if the table is missing, stale or damaged. Changes to the warm-up list or curated Roman keys only affect
coverage. The context model runs separately, so a context-only refresh needs no new table.

## Writing tools

Writing tools (`tlm/TextTools.kt`) have their own check against the vectors shared with the reference engine and the
web, extension, npm and desktop ports. It needs only the Kotlin stdlib:

```
kotlinc app/src/main/java/np/com/nepalikeyboard/tlm/TextTools.kt tools/tlm_jvm_check/TextToolsCheck.kt -d out
java -Dfile.encoding=UTF-8 -cp "out:<kotlin-stdlib.jar>" TextToolsCheckKt
```
