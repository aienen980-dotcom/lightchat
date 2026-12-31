package com.lightchat.app.data.db

import android.content.ContentValues
import android.database.Cursor
import com.lightchat.app.data.db.LightChatSchema.ApiProfiles
import com.lightchat.app.data.db.LightChatSchema.Attachments
import com.lightchat.app.data.db.LightChatSchema.Conversations
import com.lightchat.app.data.db.LightChatSchema.MessageNodes
import com.lightchat.app.data.db.LightChatSchema.Models

/**
 * Android-specific glue between rows ([ApiProfileRecord] ...) and
 * Cursor/ContentValues. Kept apart from DataMapping.kt so the mapping logic
 * stays unit-testable on a host JVM.
 */

internal fun ContentValues.putNullable(key: String, value: String?) {
    if (value == null) putNull(key) else put(key, value)
}

internal fun ContentValues.putNullable(key: String, value: Int?) {
    if (value == null) putNull(key) else put(key, value)
}

internal fun ApiProfileRecord.toContentValues(): ContentValues = ContentValues().apply {
    put(ApiProfiles.ID, id)
    put(ApiProfiles.NAME, name)
    put(ApiProfiles.PROTOCOL, protocol)
    put(ApiProfiles.BASE_URL, baseUrl)
    putNullable(ApiProfiles.API_KEY_CIPHERTEXT, apiKeyCiphertext)
    put(ApiProfiles.ALLOW_INSECURE_HTTP, if (allowInsecureHttp) 1 else 0)
    put(ApiProfiles.CUSTOM_HEADERS, customHeadersJson)
    putNullable(ApiProfiles.DEFAULT_MODEL_ID, defaultModelId)
    put(ApiProfiles.TIMEOUT_SECONDS, timeoutSeconds)
    put(ApiProfiles.CREATED_AT, createdAt)
    put(ApiProfiles.UPDATED_AT, updatedAt)
}

internal fun ModelRecord.toContentValues(): ContentValues = ContentValues().apply {
    put(Models.PROFILE_ID, profileId)
    put(Models.MODEL_ID, modelId)
    putNullable(Models.DISPLAY_NAME, displayName)
    putNullable(Models.CONTEXT_WINDOW, contextWindow)
    putNullable(Models.MAX_OUTPUT_TOKENS, maxOutputTokens)
    putNullable(Models.CAPABILITIES_JSON, capabilitiesJson)
    put(Models.SOURCE, source)
    put(Models.UPDATED_AT, updatedAt)
}

internal fun ConversationRecord.toContentValues(): ContentValues = ContentValues().apply {
    put(Conversations.ID, id)
    put(Conversations.TITLE, title)
    put(Conversations.CREATED_AT, createdAt)
    put(Conversations.UPDATED_AT, updatedAt)
    putNullable(Conversations.ACTIVE_LEAF_ID, activeLeafId)
    putNullable(Conversations.PROFILE_ID, profileId)
    putNullable(Conversations.MODEL_ID, modelId)
}

internal fun MessageRecord.toContentValues(): ContentValues = ContentValues().apply {
    put(MessageNodes.ID, id)
    put(MessageNodes.CONVERSATION_ID, conversationId)
    putNullable(MessageNodes.PARENT_ID, parentId)
    put(MessageNodes.ROLE, role)
    put(MessageNodes.CONTENT, content)
    putNullable(MessageNodes.REASONING_CONTENT, reasoningContent)
    putNullable(MessageNodes.MODEL_ID, modelId)
    putNullable(MessageNodes.PROFILE_ID, profileId)
    put(MessageNodes.STATUS, status)
    put(MessageNodes.CREATED_AT, createdAt)
    put(MessageNodes.UPDATED_AT, updatedAt)
    putNullable(MessageNodes.USAGE_JSON, usageJson)
    putNullable(MessageNodes.FINISH_REASON, finishReason)
    putNullable(MessageNodes.ERROR_INFO, errorInfo)
    put(MessageNodes.ATTACHMENT_IDS, attachmentIdsJson)
}

internal fun AttachmentRecord.toContentValues(): ContentValues = ContentValues().apply {
    put(Attachments.ID, id)
    put(Attachments.CONVERSATION_ID, conversationId)
    put(Attachments.MESSAGE_ID, messageId)
    put(Attachments.DISPLAY_NAME, displayName)
    put(Attachments.MIME_TYPE, mimeType)
    put(Attachments.SIZE_BYTES, sizeBytes)
    put(Attachments.LOCAL_PATH, localPath)
    put(Attachments.CREATED_AT, createdAt)
}

internal fun Cursor.readApiProfileRecord(): ApiProfileRecord = ApiProfileRecord(
    id = requiredString(ApiProfiles.ID),
    name = requiredString(ApiProfiles.NAME),
    protocol = requiredString(ApiProfiles.PROTOCOL),
    baseUrl = requiredString(ApiProfiles.BASE_URL),
    apiKeyCiphertext = nullableString(ApiProfiles.API_KEY_CIPHERTEXT),
    allowInsecureHttp = boolean(ApiProfiles.ALLOW_INSECURE_HTTP),
    customHeadersJson = requiredString(ApiProfiles.CUSTOM_HEADERS),
    defaultModelId = nullableString(ApiProfiles.DEFAULT_MODEL_ID),
    timeoutSeconds = requiredInt(ApiProfiles.TIMEOUT_SECONDS),
    createdAt = requiredLong(ApiProfiles.CREATED_AT),
    updatedAt = requiredLong(ApiProfiles.UPDATED_AT),
)

internal fun Cursor.readModelRecord(): ModelRecord = ModelRecord(
    profileId = requiredString(Models.PROFILE_ID),
    modelId = requiredString(Models.MODEL_ID),
    displayName = nullableString(Models.DISPLAY_NAME),
    contextWindow = nullableInt(Models.CONTEXT_WINDOW),
    maxOutputTokens = nullableInt(Models.MAX_OUTPUT_TOKENS),
    capabilitiesJson = nullableString(Models.CAPABILITIES_JSON),
    source = requiredString(Models.SOURCE),
    updatedAt = requiredLong(Models.UPDATED_AT),
)

internal fun Cursor.readConversationRecord(): ConversationRecord = ConversationRecord(
    id = requiredString(Conversations.ID),
    title = requiredString(Conversations.TITLE),
    createdAt = requiredLong(Conversations.CREATED_AT),
    updatedAt = requiredLong(Conversations.UPDATED_AT),
    activeLeafId = nullableString(Conversations.ACTIVE_LEAF_ID),
    profileId = nullableString(Conversations.PROFILE_ID),
    modelId = nullableString(Conversations.MODEL_ID),
)

internal fun Cursor.readMessageRecord(): MessageRecord = MessageRecord(
    id = requiredString(MessageNodes.ID),
    conversationId = requiredString(MessageNodes.CONVERSATION_ID),
    role = requiredString(MessageNodes.ROLE),
    content = requiredString(MessageNodes.CONTENT),
    status = requiredString(MessageNodes.STATUS),
    createdAt = requiredLong(MessageNodes.CREATED_AT),
    updatedAt = requiredLong(MessageNodes.UPDATED_AT),
    parentId = nullableString(MessageNodes.PARENT_ID),
    reasoningContent = nullableString(MessageNodes.REASONING_CONTENT),
    modelId = nullableString(MessageNodes.MODEL_ID),
    profileId = nullableString(MessageNodes.PROFILE_ID),
    usageJson = nullableString(MessageNodes.USAGE_JSON),
    finishReason = nullableString(MessageNodes.FINISH_REASON),
    errorInfo = nullableString(MessageNodes.ERROR_INFO),
    attachmentIdsJson = requiredString(MessageNodes.ATTACHMENT_IDS),
)

internal fun Cursor.readAttachmentRecord(): AttachmentRecord = AttachmentRecord(
    id = requiredString(Attachments.ID),
    conversationId = requiredString(Attachments.CONVERSATION_ID),
    messageId = requiredString(Attachments.MESSAGE_ID),
    displayName = requiredString(Attachments.DISPLAY_NAME),
    mimeType = requiredString(Attachments.MIME_TYPE),
    sizeBytes = requiredLong(Attachments.SIZE_BYTES),
    localPath = requiredString(Attachments.LOCAL_PATH),
    createdAt = requiredLong(Attachments.CREATED_AT),
)

private fun Cursor.requiredString(column: String): String {
    val index = getColumnIndexOrThrow(column)
    return if (isNull(index)) "" else getString(index) ?: ""
}

private fun Cursor.nullableString(column: String): String? {
    val index = getColumnIndexOrThrow(column)
    return if (isNull(index)) null else getString(index)
}

private fun Cursor.requiredLong(column: String): Long {
    val index = getColumnIndexOrThrow(column)
    return if (isNull(index)) 0L else getLong(index)
}

private fun Cursor.requiredInt(column: String): Int {
    val index = getColumnIndexOrThrow(column)
    return if (isNull(index)) 0 else getInt(index)
}

private fun Cursor.nullableInt(column: String): Int? {
    val index = getColumnIndexOrThrow(column)
    return if (isNull(index)) null else getInt(index)
}

private fun Cursor.boolean(column: String): Boolean {
    val index = getColumnIndexOrThrow(column)
    return if (isNull(index)) false else getInt(index) != 0
}
