package com.lightchat.app.data.document

sealed interface DocumentExtraction {
    data class Text(val text: String, val truncated: Boolean) : DocumentExtraction

    data class Failure(val error: DocumentError) : DocumentExtraction
}

enum class DocumentError {
    UNSUPPORTED_TYPE,
    TOO_LARGE,
    EMPTY,
    ENCRYPTED,
    SCANNED_NO_TEXT,
    CORRUPT,
    IO_FAILURE,
}
