package com.lightchat.app.domain

import com.lightchat.app.data.document.DocumentKind

/** Extracted text of one document attachment, ready to inject into a request. */
data class DocumentContent(
    val displayName: String,
    val kind: DocumentKind,
    val text: String,
)
