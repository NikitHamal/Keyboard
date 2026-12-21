package np.com.nepalikeyboard

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import np.com.nepalikeyboard.data.LearningRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Latency and heap-allocation benchmarks at full steady-state capacity:
 * 4,000 learned words ([LearningRepository.MAX_LEARNED_WORDS]) and
 * 3,000 bigram heads ([LearningRepository.MAX_BIGRAM_HEADS]).
 */
class LearningRepositoryBenchmarkTest {

    private fun currentThreadAllocatedBytes(): Long {
        return try {
            val mgmtFactory = Class.forName("java.lang.management.ManagementFactory")
            val bean = mgmtFactory.getMethod("getThreadMXBean").invoke(null) ?: return -1L
            val sunBeanClass = Class.forName("com.sun.management.ThreadMXBean")
            if (!sunBeanClass.isInstance(bean)) return -1L
            val supported = sunBeanClass.getMethod("isThreadAllocatedMemorySupported").invoke(bean) as Boolean
            if (!supported) return -1L
            val enabled = sunBeanClass.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) as Boolean
            if (!enabled) {
                sunBeanClass.getMethod("setThreadAllocatedMemoryEnabled", Boolean::class.javaPrimitiveType)
                    .invoke(bean, true)
            }
            val tid = Thread.currentThread().id
            sunBeanClass.getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
                .invoke(bean, tid) as Long
        } catch (_: Throwable) {
            -1L
        }
    }

    @Test
    fun benchmarkReadsEnqueuesAndBurstCoalescingAtFullCapacity() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val repo = LearningRepository(storage = null, scope = scope)
            val wordCap = LearningRepository.MAX_LEARNED_WORDS
            val headCap = LearningRepository.MAX_BIGRAM_HEADS

            // Populate to full steady-state capacity: 4,000 learned words + 3,000 bigram heads (4 successors each)
            for (i in 0 until wordCap) {
                repo.recordWord("word_$i", "r_$i")
            }
            for (h in 0 until headCap) {
                val head = "word_$h"
                for (s in 0 until 4) {
                    repo.recordBigram(head, "word_${(h + s + 1) % wordCap}")
                }
            }
            repo.flush()

            val initialSnap = repo.currentSnapshot()
            assertEquals(wordCap, initialSnap.wordCounts.size)
            assertEquals(headCap, initialSnap.bigramsByFirst.size)

            // Warmup JIT
            repeat(5_000) { i ->
                val w = "word_${i % wordCap}"
                val h = "word_${i % headCap}"
                val s = "word_${(i + 1) % wordCap}"
                repo.personalBoost(w)
                repo.bigramScore(h, s)
            }

            // 1. Measure wait-free read latency & allocation rate (personalBoost + bigramScore)
            val readIterations = 100_000
            val readKeys = Array(65) { "word_$it" }
            var checksum = 0L
            val readAllocBefore = currentThreadAllocatedBytes()
            val readStartNs = System.nanoTime()
            for (i in 0 until readIterations) {
                val idx = i and 63
                val w = readKeys[idx]
                val s = readKeys[idx + 1]
                checksum += repo.personalBoost(w)
                checksum += repo.bigramScore(w, s)
            }
            val readElapsedNs = System.nanoTime() - readStartNs
            val readAllocAfter = currentThreadAllocatedBytes()
            val readNsPerPair = readElapsedNs.toDouble() / readIterations
            val readBytesPerPair = if (readAllocBefore >= 0 && readAllocAfter >= 0) {
                (readAllocAfter - readAllocBefore).toDouble() / readIterations
            } else {
                -1.0
            }

            // 2. Measure main-thread enqueue latency & allocation rate at 3,000-head LRU cap
            val enqueueIterations = 2_000
            val enqueueWords = Array(enqueueIterations) { "word_${it % wordCap}" }
            val enqueueHeads = Array(enqueueIterations) { "evict_head_$it" }
            val enqueueAllocBefore = currentThreadAllocatedBytes()
            val enqueueStartNs = System.nanoTime()
            for (i in 0 until enqueueIterations) {
                repo.recordWord(enqueueWords[i], "")
                repo.recordBigram(enqueueHeads[i], enqueueWords[i])
            }
            val enqueueElapsedNs = System.nanoTime() - enqueueStartNs
            val enqueueAllocAfter = currentThreadAllocatedBytes()
            val enqueueNsPerPair = enqueueElapsedNs.toDouble() / enqueueIterations
            val enqueueBytesPerPair = if (enqueueAllocBefore >= 0 && enqueueAllocAfter >= 0) {
                (enqueueAllocAfter - enqueueAllocBefore).toDouble() / enqueueIterations
            } else {
                -1.0
            }

            // Wait for actor to drain burst and verify coalescing & LRU cap
            val versionBeforeDrain = initialSnap.version
            repo.flush()
            val finalSnap = repo.currentSnapshot()
            val snapshotPublications = finalSnap.version - versionBeforeDrain

            println(
                "BENCHMARK[4000 words, 3000 bigram heads]: " +
                    "read(personalBoost+bigramScore)=${"%.1f".format(readNsPerPair)} ns/op, " +
                    "readAlloc=${"%.1f".format(readBytesPerPair)} B/op | " +
                    "enqueue(recordWord+recordBigram)=${"%.1f".format(enqueueNsPerPair)} ns/op, " +
                    "enqueueAlloc=${"%.1f".format(enqueueBytesPerPair)} B/op | " +
                    "coalescedPublications=$snapshotPublications for ${enqueueIterations * 2} commands " +
                    "(checksum=$checksum)",
            )

            // Verify invariants & generous CI-safe upper bounds
            assertEquals(headCap, finalSnap.bigramsByFirst.size)
            assertTrue("Expected positive checksum", checksum > 0)
            assertTrue(
                "Expected burst coalescing (publications $snapshotPublications < ${enqueueIterations * 2})",
                snapshotPublications < enqueueIterations * 2,
            )
            assertTrue(
                "Expected wait-free reads under 50,000 ns/op, got $readNsPerPair",
                readNsPerPair < 50_000.0,
            )
            assertTrue(
                "Expected main-thread enqueues under 50,000 ns/op, got $enqueueNsPerPair",
                enqueueNsPerPair < 50_000.0,
            )
        } finally {
            scope.cancel()
        }
    }
}
