package com.lightchat.app.data.document

enum class DocumentKind(val mimeType: String) {
    TXT("text/plain"),
    MARKDOWN("text/markdown"),
    DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    PDF("application/pdf");

    companion object {
        private const val WORD_MIME_TYPE =
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

        /** Accepts parameters and mixed case, e.g. `text/plain; charset=utf-8`. */
        fun fromMimeType(raw: String?): DocumentKind? {
            val mime = raw
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
                ?: return null
            return when (mime) {
                "text/plain" -> TXT
                "text/markdown", "text/x-markdown" -> MARKDOWN
                WORD_MIME_TYPE -> DOCX
                "application/pdf" -> PDF
                else -> null
            }
        }

        /** Recognizes `.txt`, `.md`, `.markdown`, `.docx` and `.pdf`, case-insensitively. */
        fun fromFileName(name: String?): DocumentKind? {
            val baseName = name
                ?.trim()
                ?.substringAfterLast('/')
                ?.substringAfterLast('\\')
                ?: return null
            val dot = baseName.lastIndexOf('.')
            if (dot <= 0 || dot == baseName.length - 1) return null
            return when (baseName.substring(dot + 1).lowercase()) {
                "txt" -> TXT
                "md", "markdown" -> MARKDOWN
                "docx" -> DOCX
                "pdf" -> PDF
                else -> null
            }
        }
    }
}
