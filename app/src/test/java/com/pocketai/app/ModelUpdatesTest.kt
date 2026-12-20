package com.pocketai.app

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelUpdatesTest {
    private val seed = ModelRepository.catalogue.first()
    private lateinit var context: Context
    private lateinit var dir: File
    private val bytes = ByteArray(128).apply { "GGUF".toByteArray().copyInto(this); this[4] = 3 }
    private val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    @Before fun init() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("gguf-updates", 0).edit().clear().commit()
        dir = File(context.filesDir, "models").apply { deleteRecursively(); mkdirs() }
    }

    private fun metadata() = """{"id":"${PublishedModel.repo(seed)}","sha":"${"b".repeat(40)}",
        "siblings":[{"rfilename":"${seed.url.substringAfterLast('/')}","size":${seed.sizeBytes},
        "lfs":{"sha256":"$digest","size":${seed.sizeBytes}}}]}"""

    @Test fun resolvesExactFilenameAndLongSize() {
        val latest = PublishedModel.parse(seed, metadata())
        assertEquals(digest, latest.sha256)
        assertTrue(latest.sizeBytes > Int.MAX_VALUE)
        assertTrue(latest.url.contains("/resolve/${"b".repeat(40)}/"))
    }

    @Test fun rejectsWrongPublisherFileHashOrRevision() {
        for (invalid in listOf(metadata().replace("unsloth/", "other/"),
            metadata().replace("Q4_K_M.gguf", "Q8_0.gguf"), metadata().replace(digest, "bad"),
            metadata().replace("b".repeat(40), "main"), metadata().replaceFirst(seed.sizeBytes.toString(), "1"))) {
            assertTrue(runCatching { PublishedModel.parse(seed, invalid) }.isFailure)
        }
    }

    @Test fun periodicJobRequiresUnmeteredAndChargingAndCanBeCancelled() {
        val updates = ModelUpdates(context)
        val scheduler = context.getSystemService(JobScheduler::class.java)!!
        updates.schedule(true)
        val job = scheduler.getPendingJob(ModelUpdates.JOB_ID)!!
        assertTrue(job.isPeriodic && job.isPersisted && job.isRequireCharging)
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, job.networkType)
        updates.schedule(false)
        assertNull(scheduler.getPendingJob(ModelUpdates.JOB_ID))
    }

    @Test fun ignoresImportsAndDeletedModels() = runBlocking {
        val repo = ModelRepository(context)
        val file = File(dir, "local.gguf").apply { writeBytes(bytes) }
        repo.updates.refresh(repo, false) { fail("Unexpected request"); it }
        repo.updates.register(seed.copy(sizeBytes = 128), file)
        file.delete()
        repo.updates.refresh(repo, false) { fail("Unexpected request"); it }
        assertNull(repo.updates.current(seed))
    }

    @Test fun unchangedDigestSkipsTransfer() = runBlocking {
        val repo = ModelRepository(context) { _, _ -> error("network") }
        val file = File(dir, "old.gguf").apply { writeBytes(bytes) }
        repo.updates.register(seed.copy(sizeBytes = 128), file)
        assertTrue(repo.updates.refresh(repo, false) { it }.contains("1 vérifié"))
        assertEquals(file, repo.updates.current(seed))
    }

    private fun response(payload: ByteArray, offset: Long) = object : HttpsURLConnection(URL(seed.url)) {
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getCipherSuite() = "fake"
        override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null
        override fun getServerCertificates(): Array<java.security.cert.Certificate> = emptyArray()
        override fun getInputStream() = payload.inputStream()
        override fun getResponseCode() = if (offset > 0) 206 else 200
        override fun getContentLengthLong() = payload.size.toLong()
        override fun getHeaderField(name: String?) = "bytes $offset-127/128"
    }

    @Test fun resumesAndPreservesPreviousVersion() = runBlocking {
        val repo = ModelRepository(context) { _, offset ->
            assertEquals(25L, offset)
            response(bytes.copyOfRange(25, 128), offset)
        }
        val file = File(dir, "old.gguf").apply { writeBytes(bytes) }
        repo.updates.register(seed.copy(sizeBytes = 128), file)
        File(dir, ".sync-${seed.id}-$digest.part").writeBytes(bytes.copyOf(25))
        val result = repo.updates.refresh(repo, true) { it.copy(sha256 = digest, sizeBytes = 128) }
        assertTrue(result, result.contains("1 mis à jour"))
        assertTrue(file.exists())
        assertNotEquals(file, repo.updates.current(seed))
        assertArrayEquals(bytes, repo.updates.current(seed)!!.readBytes())
    }

    @Test fun invalidDownloadCannotReplaceWorkingFile() = runBlocking {
        val repo = ModelRepository(context) { _, offset -> response(bytes, offset) }
        val file = File(dir, "old.gguf").apply { writeBytes(bytes) }
        repo.updates.register(seed.copy(sizeBytes = 128), file)
        val result = repo.updates.refresh(repo, true) { it.copy(sha256 = "0".repeat(64), sizeBytes = 128) }
        assertTrue(result.contains("Échec"))
        assertEquals(file, repo.updates.current(seed))
        assertEquals(listOf(file), dir.listFiles()!!.toList())
    }

    @Test fun wrongRangeCannotBeAppended() {
        assertTrue(ModelRepository.validRange("bytes 12-127/128", 12, 128))
        assertFalse(ModelRepository.validRange("bytes 0-127/128", 12, 128))
        assertFalse(ModelRepository.validRange("bytes 12-127/129", 12, 128))
    }
}
