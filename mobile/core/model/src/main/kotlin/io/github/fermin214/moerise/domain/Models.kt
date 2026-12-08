package io.github.fermin214.moerise.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class SessionUser(val name: String, @SerialName("display_name") val displayName: String = "")

@Serializable
data class SessionIdentity(
    @SerialName("instance_id") val instanceId: String,
    val user: SessionUser,
    val timezone: String,
    @SerialName("expires_at") val expiresAt: String,
    @SerialName("csrf_token") val csrfToken: String,
    @SerialName("stargazing_enabled") val stargazingEnabled: Boolean = true,
) {
    fun accountKey(origin: String): String = "$origin\u0000$instanceId\u0000${user.name}"
}

@Serializable
data class Capabilities(@SerialName("login_methods") val loginMethods: List<String>, val notes: String,
    val version: String = "unknown",
    val telemetry: TelemetryCapability = TelemetryCapability(),
    @SerialName("setup_required") val setupRequired: Boolean = false)

@Serializable
data class DataImportConflict(val name: String, val reason: String)

@Serializable
data class DataImportReport(
    @SerialName("preview_id") val previewId: String = "",
    val notes: Int = 0,
    val attachments: Int = 0,
    val created: Int = 0,
    val skipped: Int = 0,
    val conflicts: List<DataImportConflict> = emptyList(),
    val warnings: List<String> = emptyList(),
)

@Serializable data class TelemetryCapability(val schema: Int = 0, val allowed: Boolean = false)

@Serializable
data class AttachmentReceipt(
    val name: String,
    val position: Int,
    @SerialName("content_sha256") val contentSha256: String,
    @SerialName("receipt_digest") val receiptDigest: String,
)

@Serializable
data class Note(
    @SerialName("instance_id") val instanceId: String,
    val name: String,
    val content: String,
    val state: String,
    @SerialName("source_hash") val sourceHash: String,
    @SerialName("create_time") val createTime: String = "",
    @SerialName("update_time") val updateTime: String = "",
    val tags: List<String> = emptyList(),
    val attachments: List<JsonObject> = emptyList(),
    @SerialName("attachment_receipts") val attachmentReceipts: List<AttachmentReceipt> = emptyList(),
    val revision: Long = 0,
    val pinned: Boolean = false,
)

@Serializable
data class NotePage(val notes: List<Note>, @SerialName("next_page_token") val nextPageToken: String = "")

@Serializable
data class SyncNotesResponse(
    val mode: String,
    val items: List<Note> = emptyList(),
    val deleted: List<String> = emptyList(),
    @SerialName("next_cursor") val nextCursor: String = "",
    @SerialName("has_more") val hasMore: Boolean = false,
    @SerialName("sync_generation") val syncGeneration: String = "",
)

@Serializable
data class ApiError(val code: String, val message: String = "", val retryable: Boolean = false,
    @SerialName("request_id") val requestId: String = "", @SerialName("changed_names") val changedNames: List<String> = emptyList(),
    val positions: List<Int> = emptyList())

@Serializable
data class ErrorEnvelope(val error: ApiError)

class CoreException(val status: Int, val detail: ApiError) : Exception(detail.code)
class IdentityChangedException : Exception("ACCOUNT_CHANGED")
