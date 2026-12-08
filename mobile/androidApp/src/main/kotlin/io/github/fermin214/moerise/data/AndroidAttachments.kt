package io.github.fermin214.moerise.data

import java.io.File
import java.security.MessageDigest
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class AttachmentFiles constructor(private val root: String) {
    private fun file(id: String): File {
        require(Regex("^[a-f0-9-]{36}$").matches(id))
        return File(root, id)
    }
    suspend fun stage(filename: String, type: String, content: ByteArray): StagedAttachment =
        stage(filename, type, content.inputStream())

    suspend fun stage(filename: String, type: String, input: InputStream): StagedAttachment = withContext(Dispatchers.IO) {
        require(validFilename(filename)) { "INVALID_FILENAME" }
        require(Regex("^[a-z0-9!#&^_.+-]+/[a-z0-9!#&^_.+-]+$").matches(type)) { "INVALID_FILE_TYPE" }
        File(root).mkdirs()
        val id = newLocalId()
        val temporary = File(root, "$id.part")
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        try {
            temporary.outputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    digest.update(buffer, 0, count)
                    size += count
                }
                require(size > 0) { "ATTACHMENT_EMPTY" }
                output.fd.sync()
            }
            ensureActive()
            check(temporary.renameTo(file(id))) { "LOCAL_WRITE_FAILED" }
        } finally { temporary.delete() }
        StagedAttachment(id, filename, type, size, digest.digest().hexDigest())
    }

    internal fun original(attachment: StagedAttachment): File = file(attachment.id).also { source ->
        require(source.isFile && attachment.size > 0 && source.length() == attachment.size) { "ATTACHMENT_MISSING" }
    }

    suspend fun remove(file: StagedAttachment) = remove(file.id)
    internal suspend fun remove(id: String) = withContext(Dispatchers.IO) {
        java.nio.file.Files.deleteIfExists(file(id).toPath())
        Unit
    }
    suspend fun collect(referenced: Set<String>, minimumAgeMillis: Long = 24 * 60 * 60 * 1000L) = withContext(Dispatchers.IO) {
        val cutoff = System.currentTimeMillis() - minimumAgeMillis
        File(root).listFiles()?.filter { it.name !in referenced && it.lastModified() <= cutoff }?.forEach { it.delete() }
        Unit
    }
}

fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).hexDigest()

internal fun ByteArray.hexDigest(): String = joinToString("") { "%02x".format(it) }
