package com.lightchat.app.data.db

/** Test-only adapter; emits the actual additive migration, not a duplicate SQL definition. */
internal fun migrationFiveSix(): List<String> = LightChatSchema.MIGRATION_5_6
