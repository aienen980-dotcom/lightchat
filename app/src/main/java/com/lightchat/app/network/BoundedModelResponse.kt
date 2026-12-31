package com.lightchat.app.network

import java.io.IOException
import okhttp3.ResponseBody

/** Applied to the decoded OkHttp source, including gzip and chunked replies. */
internal const val MAX_MODEL_JSON_BYTES = 4L * 1024 * 1024

internal fun ResponseBody.readBoundedModelJson(): String = use { body ->
    if (body.contentLength() > MAX_MODEL_JSON_BYTES || body.source().request(MAX_MODEL_JSON_BYTES + 1)) {
        throw IOException("Model JSON response exceeded the 4 MiB limit.")
    }
    body.string()
}
