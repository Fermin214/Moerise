package io.github.fermin214.moerise.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class AIToken(
    val id: String,
    val name: String,
    val scopes: List<String>,
    @SerialName("last_used_at") val lastUsedAt: String? = null,
    @SerialName("revoked_at") val revokedAt: String? = null,
)

@Serializable data class AITokens(val tokens: List<AIToken>)
@Serializable data class CreateAIToken(val name: String, val scopes: List<String>)
@Serializable data class CreatedAIToken(val token: String)

@Serializable
data class AIRevision(
    val id: Long,
    val name: String,
    val title: String,
    val operation: String,
    val reason: String = "",
    @SerialName("actor_id") val actorId: String,
    @SerialName("actor_name") val actorName: String,
    @SerialName("batch_id") val batchId: String = "",
    @SerialName("created_at") val createdAt: String,
    @SerialName("rolled_back_at") val rolledBackAt: String? = null,
)

@Serializable
data class AIRevisions(val revisions: List<AIRevision>, @SerialName("next_before") val nextBefore: Long = 0)

@Serializable
data class AIRollback(
    @SerialName("revision_id") val revisionId: Long = 0,
    @SerialName("actor_id") val actorId: String = "",
    @SerialName("batch_id") val batchId: String = "",
    @SerialName("known_revision_ids") val knownRevisionIds: List<Long> = emptyList(),
    @SerialName("force_conflicts") val forceConflicts: Boolean = false,
    @SerialName("confirmed_conflicts") val confirmedConflicts: List<AIConflictVersion> = emptyList(),
)

@Serializable data class AIConflictVersion(val id: Long, @SerialName("source_hash") val sourceHash: String)

@Serializable data class AIRollbackItem(val id: Long, val name: String = "", @SerialName("source_hash") val sourceHash: String = "")

@Serializable
data class AIRollbackResult(
    @SerialName("rolled_back") val rolledBack: List<AIRollbackItem>,
    @SerialName("skipped_deleted") val skippedDeleted: List<AIRollbackItem>,
    @SerialName("skipped_modified") val skippedModified: List<AIRollbackItem>,
)
