package com.lightchat.app.data.document

/** Fixed, bounded limits for document extraction. */
object DocumentLimits {
    const val MAX_INPUT_BYTES = 25 * 1024 * 1024
    const val MAX_EXTRACTED_CHARS = 200_000
    const val MAX_ZIP_ENTRIES = 2_000
    const val MAX_ZIP_ENTRY_BYTES = 20 * 1024 * 1024
    const val MAX_TOTAL_UNCOMPRESSED_BYTES = 60 * 1024 * 1024
}
