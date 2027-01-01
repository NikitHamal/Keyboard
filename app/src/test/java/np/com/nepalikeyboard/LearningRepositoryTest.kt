package np.com.nepalikeyboard

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import np.com.nepalikeyboard.data.KeyboardJson
import np.com.nepalikeyboard.data.LearningPayloadDto
import np.com.nepalikeyboard.data.LearningRepository
import np.com.nepalikeyboard.data.LearningStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LearningRepositoryTest {

    private class FakeLearningStorage(initialPayload: String? = null) : LearningStorage {
        private val stored = AtomicReference(initialPayload)
        val writeCount = AtomicInteger(0)

        override suspend fun readPayload(): String? = stored.get()

        override suspend fun writePayload(encoded: String) {
            stored.set(encoded)
            writeCount.incrementAndGet()
        }

        fun raw(): String? = stored.get()
    }

    @Test
    fun recordWordPromotesAutomaticallyAtPromotionHits() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = LearningRepository(storage = null, scope = scope)

            repo.recordWord("नमस्ते", "namaste")
            repo.flush()
            assertEquals(1, repo.hitCount("नमस्ते"))
            assertFalse(repo.isPersonal("नमस्ते"))
            assertEquals(3, repo.personalBoost("नमस्ते"))
            assertTrue(repo.personalState.value.isEmpty())

            repo.recordWord("नमस्ते", "namaste")
            repo.flush()
            assertEquals(2, repo.hitCount("नमस्ते"))
            assertTrue(repo.isPersonal("नमस्ते"))
            assertEquals(LearningRepository.PERSONAL_BASE + 4, repo.personalBoost("नमस्ते"))
            assertEquals(1, repo.personalState.value.size)
            assertEquals("नमस्ते", repo.personalState.value.first().word)
            assertEquals("namaste", repo.personalState.value.first().roman)
            assertEquals(1, repo.learnedCountState.value)

            // 3rd hit increments wordCounts without duplicating personal entry
            repo.recordWord("नमस्ते", "namaste")
            repo.flush()
            assertEquals(3, repo.hitCount("नमस्ते"))
            assertEquals(1, repo.personalState.value.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun bigramHeadStorageEnforcesLruCapInO1() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = LearningRepository(storage = null, scope = scope)
            val cap = LearningRepository.MAX_BIGRAM_HEADS

            // Fill exactly to cap: head_0 .. head_2999
            for (i in 0 until cap) {
                repo.recordBigram("head_$i", "next_$i")
            }
            repo.flush()
            assertEquals(cap, repo.currentSnapshot().bigramsByFirst.size)

            // Touch head_0 so it becomes most-recently-used before triggering eviction
            repo.recordBigram("head_0", "next_0")

            // Insert 200 new heads beyond cap; head_1..head_200 should be evicted, head_0 retained
            for (i in cap until cap + 200) {
                repo.recordBigram("head_$i", "next_$i")
            }
            repo.flush()

            val snap = repo.currentSnapshot()
            assertEquals(cap, snap.bigramsByFirst.size)
            assertEquals(2, repo.bigramScore("head_0", "next_0"))
            assertEquals(0, repo.bigramScore("head_1", "next_1"))
            assertEquals(0, repo.bigramScore("head_200", "next_200"))
            assertEquals(1, repo.bigramScore("head_201", "next_201"))
            assertEquals(1, repo.bigramScore("head_${cap + 199}", "next_${cap + 199}"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun singleWriteDebounceCoalescesBurstAndSkipsUnchangedFlushes() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storage = FakeLearningStorage()
        try {
            val repo = LearningRepository(
                storage = storage,
                scope = scope,
                flushDebounceMs = 80L,
            )

            // Typing burst: 40 words + 39 bigrams
            for (i in 0 until 40) {
                repo.recordWord("word_$i", "roman_$i")
                if (i > 0) repo.recordBigram("word_${i - 1}", "word_$i")
            }

            // Wait past 2x debounce window to confirm only one debounced write occurs
            delay(260L)
            assertEquals(1, storage.writeCount.get())

            // Explicit flush with no new mutations must skip writing
            repo.flush()
            repo.flush()
            assertEquals(1, storage.writeCount.get())

            // Settings edit + explicit flush writes once and subsequent debounce skips
            repo.addPersonalWord("काठमाडौं", "kathmandu")
            repo.flush()
            assertEquals(2, storage.writeCount.get())

            delay(200L)
            assertEquals(2, storage.writeCount.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun explicitFlushWaitsForQueuedCommandsAndPreservesPayloadFormat() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storage = FakeLearningStorage()
        try {
            val repo = LearningRepository(
                storage = storage,
                scope = scope,
                flushDebounceMs = 10_000L,
            )

            repo.recordWord("नेपाल", "nepal")
            repo.recordWord("नेपाल", "nepal")
            repo.recordBigram("मेरो", "नेपाल")
            repo.recordBigram("मेरो", "नेपाल")
            repo.recordBigram("मेरो", "एकपटक") // count = 1, below MIN_PERSISTED_BIGRAM
            repo.recordLatinSelection("docker")
            repo.recordLatinSelection("docker")

            // Immediate flush must wait for all queued commands to apply before encoding
            repo.flush()

            assertEquals(1, storage.writeCount.get())
            val raw = storage.raw()
            assertNotNull(raw)

            val payload = KeyboardJson.decodeFromString(LearningPayloadDto.serializer(), raw!!)
            assertTrue(payload.words.any { it.word == "नेपाल" && it.personal })
            assertEquals(1, payload.bigrams.size)
            assertEquals("मेरो", payload.bigrams[0].first)
            assertEquals("नेपाल", payload.bigrams[0].second)
            assertEquals(2, payload.bigrams[0].count)
            assertEquals(listOf("docker"), payload.latinWords)

            // Restoring into a new repository should not trigger a redundant write on flush
            val restoredScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val restoreStorage = FakeLearningStorage(raw)
            try {
                val restored = LearningRepository(
                    storage = restoreStorage,
                    scope = restoredScope,
                    flushDebounceMs = 10_000L,
                )
                // Give init restore coroutine time to read storage and enqueue Restore command
                val deadline = System.currentTimeMillis() + 2_000L
                while (restored.hitCount("नेपाल") == 0 && System.currentTimeMillis() < deadline) {
                    delay(10L)
                }
                restored.flush()
                assertTrue(restored.isPersonal("नेपाल"))
                assertEquals(2, restored.bigramScore("मेरो", "नेपाल"))
                assertTrue(restored.keepsLatin("docker"))
                assertEquals(0, restoreStorage.writeCount.get())
            } finally {
                restoredScope.cancel()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun lockFreeConcurrentReadsUnderHeavyWritesAndFlushes() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storage = FakeLearningStorage()
        val executor = Executors.newFixedThreadPool(4)
        try {
            val repo = LearningRepository(
                storage = storage,
                scope = scope,
                flushDebounceMs = 50L,
            )

            val running = AtomicBoolean(true)
            val failure = AtomicReference<Throwable?>(null)
            val readsCompleted = AtomicInteger(0)
            val readersDone = CountDownLatch(3)

            // 3 concurrent reader threads calling all read APIs continuously
            repeat(3) { readerIdx ->
                executor.submit {
                    try {
                        var i = 0
                        while (running.get()) {
                            val word = "w_${i % 200}"
                            val next = "w_${(i + 1) % 200}"
                            assertTrue(repo.personalBoost(word) >= 0)
                            assertTrue(repo.bigramScore(word, next) >= 0)
                            assertTrue(repo.hitCount(word) >= 0)
                            repo.isPersonal(word)
                            repo.keepsLatin("latin_${i % 10}")
                            if (i % 25 == 0) {
                                repo.nextWords(word, 5)
                                repo.learnedWordsSnapshot(10)
                            }
                            readsCompleted.incrementAndGet()
                            i++
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        readersDone.countDown()
                    }
                }
            }

            // Writer bursts interleaved with explicit flushes
            for (round in 0 until 20) {
                for (i in 0 until 100) {
                    val word = "w_${(round * 10 + i) % 200}"
                    val next = "w_${(round * 10 + i + 1) % 200}"
                    repo.recordWord(word, "r_$i")
                    repo.recordBigram(word, next)
                }
                if (round % 5 == 0) {
                    repo.flush()
                }
            }
            repo.flush()

            running.set(false)
            assertTrue(readersDone.await(10, TimeUnit.SECONDS))
            assertNull("Concurrent reader threw exception: ${failure.get()}", failure.get())
            assertTrue("Expected substantial concurrent reads", readsCompleted.get() > 1_000)
            assertEquals(200, repo.learnedCountState.value)
        } finally {
            executor.shutdownNow()
            scope.cancel()
        }
    }

    @Test
    fun structuralSharingReusesUnchangedMapsAcrossSnapshots() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = LearningRepository(storage = null, scope = scope)
            repo.recordWord("नेपाल", "nepal")
            repo.recordBigram("मेरो", "नेपाल")
            repo.flush()

            val snap1 = repo.currentSnapshot()

            // Bigram-only update should reuse wordCounts and personalWords maps
            repo.recordBigram("मेरो", "देश")
            repo.flush()
            val snap2 = repo.currentSnapshot()
            assertSame(snap1.wordCounts, snap2.wordCounts)
            assertSame(snap1.personalWords, snap2.personalWords)
            assertSame(snap1.keptLatinWords, snap2.keptLatinWords)
            assertEquals(snap1.version + 1L, snap2.version)

            // Word-only update (without promotion/pruning) should reuse bigramsByFirst
            repo.recordWord("देश", "desh")
            repo.flush()
            val snap3 = repo.currentSnapshot()
            assertSame(snap2.bigramsByFirst, snap3.bigramsByFirst)
            assertSame(snap2.personalWords, snap3.personalWords)
            assertEquals(snap2.version + 1L, snap3.version)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun prunesLearnedWordsAtMaxCapRetainingStrongestEntries() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = LearningRepository(storage = null, scope = scope)
            val cap = LearningRepository.MAX_LEARNED_WORDS

            // Record a high-frequency word first
            repeat(10) { repo.recordWord("strong_word", "strong") }
            repo.recordBigram("strong_word", "strong_word")

            // Fill past MAX_LEARNED_WORDS with single-hit words
            for (i in 0 until cap + 5) {
                repo.recordWord("weak_$i", "")
            }
            repo.flush()

            val expectedAfterPrune = (cap * LearningRepository.KEEP_RATIO).toInt() + 5
            assertTrue(
                "Expected pruned word count <= $expectedAfterPrune, got ${repo.learnedCountState.value}",
                repo.learnedCountState.value <= expectedAfterPrune,
            )
            assertEquals(10, repo.hitCount("strong_word"))
            assertEquals(1, repo.bigramScore("strong_word", "strong_word"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun forgetWordPurgesAllLearnedSignalsAndPersistsSuppressionAcrossRestore() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val storage = FakeLearningStorage()
        try {
            val repo = LearningRepository(
                storage = storage,
                scope = scope,
                flushDebounceMs = 10_000L,
            )

            // Seed learned state for both a target word and an unrelated survivor word.
            repo.recordWord("नमस्ते", "namaste")
            repo.recordWord("नमस्ते", "namaste")
            repo.recordBigram("मेरो", "नमस्ते")
            repo.recordBigram("मेरो", "नमस्ते")
            repo.recordBigram("नमस्ते", "साथी")
            repo.recordBigram("नमस्ते", "साथी")
            repo.recordRomanPick("namaste", "नमस्ते")
            repo.recordLatinSelection("Docker")
            repo.recordLatinSelection("Docker")
            repo.recordWord("Docker", "docker")
            repo.recordWord("Docker", "docker")

            // Unrelated vocabulary must stay intact.
            repo.recordWord("नेपाल", "nepal")
            repo.recordWord("नेपाल", "nepal")
            repo.recordBigram("मेरो", "नेपाल")
            repo.recordBigram("मेरो", "नेपाल")
            repo.flush()

            assertTrue(repo.isPersonal("नमस्ते"))
            assertEquals(2, repo.bigramScore("मेरो", "नमस्ते"))
            assertEquals(2, repo.bigramScore("नमस्ते", "साथी"))
            assertEquals("नमस्ते", repo.preferredRomanOverride("namaste"))
            assertTrue(repo.keepsLatin("docker"))

            // Forget Devanagari word and Latin word (different case).
            repo.forgetWord("नमस्ते")
            repo.forgetWord("docker")

            // Wait-free immediate check should reflect suppression right away.
            assertTrue(repo.isSuppressed("नमस्ते"))
            assertTrue(repo.isSuppressed("DOCKER"))
            assertTrue(repo.isSuppressed("docker"))

            repo.flush()

            assertEquals(0, repo.hitCount("नमस्ते"))
            assertFalse(repo.isPersonal("नमस्ते"))
            assertEquals(0, repo.bigramScore("मेरो", "नमस्ते"))
            assertEquals(0, repo.bigramScore("नमस्ते", "साथी"))
            assertNull(repo.preferredRomanOverride("namaste"))

            assertEquals(0, repo.hitCount("Docker"))
            assertFalse(repo.isPersonal("Docker"))
            assertFalse(repo.keepsLatin("docker"))

            // Unrelated learned vocabulary remains untouched.
            assertEquals(2, repo.hitCount("नेपाल"))
            assertTrue(repo.isPersonal("नेपाल"))
            assertEquals(2, repo.bigramScore("मेरो", "नेपाल"))
            assertFalse(repo.isSuppressed("नेपाल"))

            // Persisted payload includes suppressedWords and restores cleanly.
            val raw = storage.raw()
            assertNotNull(raw)
            val payload = KeyboardJson.decodeFromString(LearningPayloadDto.serializer(), raw!!)
            assertTrue("नमस्ते" in payload.suppressedWords)
            assertTrue("docker" in payload.suppressedWords)

            val restoredScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val restored = LearningRepository(
                    storage = FakeLearningStorage(raw),
                    scope = restoredScope,
                    flushDebounceMs = 10_000L,
                )
                restored.awaitRestore()
                assertTrue(restored.isSuppressed("नमस्ते"))
                assertTrue(restored.isSuppressed("Docker"))
                assertFalse(restored.isSuppressed("नेपाल"))
                assertTrue(restored.isPersonal("नेपाल"))

                // Re-adding via addPersonalWord un-suppresses the word.
                restored.addPersonalWord("नमस्ते", "namaste")
                restored.flush()
                assertFalse(restored.isSuppressed("नमस्ते"))
                assertTrue(restored.isPersonal("नमस्ते"))
                assertTrue(restored.isSuppressed("docker"))

                // clearLearning clears remaining suppressed words as well.
                restored.clearLearning()
                restored.flush()
                assertFalse(restored.isSuppressed("docker"))
            } finally {
                restoredScope.cancel()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun suppressedWordsRespectsCapWhenForgottenExceedsMax() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = LearningRepository(storage = null, scope = scope)
            val cap = LearningRepository.MAX_SUPPRESSED_WORDS
            for (i in 0 until cap + 25) {
                repo.forgetWord("word_$i")
            }
            repo.flush()
            val suppressed = repo.currentSnapshot().suppressedWords
            assertEquals(cap, suppressed.size)
            assertFalse(repo.isSuppressed("word_0"))
            assertTrue(repo.isSuppressed("word_${cap + 24}"))
        } finally {
            scope.cancel()
        }
    }
}
