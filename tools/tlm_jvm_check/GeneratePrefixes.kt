import np.com.nepalikeyboard.tlm.*
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32

/** Generate the optional lookup table from the shipped dictionaries and the actual JVM model. */
fun main(args: Array<String>) {
    val assets = File("app/src/main/assets")
    val dir = File(assets, "tlm")
    val keys = sortedSetOf<String>()
    fun add(roman: String) {
        for (i in 1..roman.length) keys.add(normRoman(roman.take(i).lowercase()))
    }
    File(dir, "direct_ne.tsv").forEachLine { if ('\t' in it) add(it.substringBefore('\t')) }
    TlmLoader.WARMUP_WORDS.forEach(::add)
    val keep = JSONObject(File(dir, "config.json").readText()).getJSONArray("keep")
    for (i in 0 until keep.length()) {
        val token = keep.getString(i)
        if (token.all { it in 'a'..'z' || it == '\'' }) add(token)
    }
    val words = JSONObject(File(assets, "lexicon/nepali_lexicon.json").readText()).getJSONArray("words")
    for (i in 0 until words.length()) {
        val word = words.getJSONObject(i)
        add(word.getString("k"))
        val alts = word.optJSONArray("alts") ?: continue
        for (j in 0 until alts.length()) add(alts.getString(j))
    }
    val engine = TlmLoader.load({ name -> File(dir, name).readBytes() }, full = false, usePrefixes = false)
    val bytes = ByteArrayOutputStream()
    val out = DataOutputStream(bytes)
    out.writeLong(engine.modelFingerprint)
    out.writeInt(keys.size)
    val expected = ArrayList<Pair<TlmRanked, TlmRanked>>()
    for (key in keys) {
        val single = engine.rankWord(key, 12, sent = false)
        val sentence = engine.rankWord(key, 12, sent = true)
        expected.add(single to sentence)
        val record = ByteArrayOutputStream()
        val data = DataOutputStream(record)
        fun writeRank(rank: TlmRanked) {
            data.writeByte(rank.size)
            for ((word, score, kind) in rank) {
                data.writeUTF(word)
                data.writeDouble(score)
                data.writeUTF(kind)
            }
        }
        data.writeBoolean(single != sentence)
        writeRank(single)
        if (single != sentence) writeRank(sentence)
        out.writeUTF(key)
        check(record.size() <= 65535)
        out.writeShort(record.size())
        record.writeTo(out)
    }
    out.writeInt(CRC32().apply { update(bytes.toByteArray()) }.value.toInt())
    val table = TlmPrefixTable(bytes.toByteArray(), engine.modelFingerprint)
    for ((i, key) in keys.withIndex()) {
        check(table.lookup(key, false) == expected[i].first) { "Mismatch for $key" }
        check(table.lookup(key, true) == expected[i].second) { "Mismatch for $key in sentence" }
    }
    val dest = args.firstOrNull()?.let { File(it) } ?: File(dir, "prefixes.bin")
    dest.writeBytes(bytes.toByteArray())
    println("Verified ${keys.size} prefixes in both contexts, ${bytes.size()} bytes")
}
