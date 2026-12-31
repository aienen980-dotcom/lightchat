package com.lightchat.app.data

import com.lightchat.app.model.ApiProfile
import com.lightchat.app.model.Attachment
import com.lightchat.app.model.Conversation
import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.network.RemoteModel

interface ApiProfileRepository {
    suspend fun listProfiles(): List<ApiProfile>

    /** Returns metadata for the profile; [ApiProfile.apiKey] is null. */
    suspend fun getProfile(id: String): ApiProfile?

    /** Returns the profile with its decrypted API key for a network request. */
    suspend fun getProfileForNetwork(id: String): ApiProfile?

    /**
     * Persists the profile. Null [newApiKey] retains the old ciphertext only for
     * the same protocol and origin; changed bindings require replacement or an
     * explicit [clearApiKey]. Failed writes leave the original record intact.
     * [defaultModelExplicitlySelected] is only relevant when changing a binding.
     */
    suspend fun saveProfile(
        profile: ApiProfile,
        newApiKey: String? = null,
        clearApiKey: Boolean = false,
        defaultModelExplicitlySelected: Boolean = false,
    ): ApiProfile

    suspend fun deleteProfile(id: String)

    suspend fun listModels(profileId: String): List<ModelInfo>

    /**
     * Commits fetched models and an optional first default atomically, only if
     * [expected] is still the exact saved metadata snapshot. Null means stale;
     * neither the model list nor default was changed. Manual rows are kept.
     */
    suspend fun saveFetchedModels(expected: ApiProfile, models: List<RemoteModel>): ApiProfile?

    suspend fun saveModel(model: ModelInfo)

    suspend fun deleteModel(profileId: String, modelId: String)
}

interface ConversationRepository {
    suspend fun listConversations(): List<Conversation>

    suspend fun getConversation(id: String): Conversation?

    suspend fun createConversation(
        title: String,
        profileId: String?,
        modelId: String?,
    ): Conversation

    suspend fun deleteConversation(id: String)

    suspend fun renameConversation(id: String, title: String)

    suspend fun updateConversationModel(id: String, profileId: String?, modelId: String?)

    suspend fun setActiveLeaf(conversationId: String, messageId: String?)

    suspend fun messages(conversationId: String): List<MessageNode>

    suspend fun message(id: String): MessageNode?

    suspend fun insertMessage(message: MessageNode)

    /**
     * Inserts [message] and its [attachments] in one transaction so a failure
     * never leaves attachment rows pointing at a message that was not saved.
     * Attachment rows must already carry [message]'s conversation and id.
     */
    suspend fun insertMessageWithAttachments(message: MessageNode, attachments: List<Attachment>)

    suspend fun updateMessage(message: MessageNode)

    /** Any persisted PENDING/STREAMING message left by a killed process becomes INTERRUPTED. */
    suspend fun markStaleStreamingAsInterrupted(now: Long = System.currentTimeMillis()): Int
}

/** Persistence for image attachment metadata (never the image bytes). */
interface AttachmentRepository {
    suspend fun saveAttachments(attachments: List<Attachment>)

    /** All attachments of a conversation, ordered by creation time then id. */
    suspend fun attachmentsForConversation(conversationId: String): List<Attachment>

    /** Attachments belonging to any of [messageIds], ordered by creation time then id. */
    suspend fun attachmentsForMessages(messageIds: Collection<String>): List<Attachment>

    suspend fun deleteAttachment(id: String)

    suspend fun deleteAttachmentsForConversation(conversationId: String)
}
