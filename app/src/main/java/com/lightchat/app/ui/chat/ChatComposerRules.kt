package com.lightchat.app.ui.chat

import com.lightchat.app.data.AttachmentLimits

/** Pure composer rules shared by the ViewModel and UI. */
object ChatComposerRules {
    /** Text is optional when images are pending; neither text nor images cannot be sent. */
    fun canSend(text: String, pendingAttachmentCount: Int): Boolean =
        text.isNotBlank() || pendingAttachmentCount > 0

    fun canAddAttachment(pendingAttachmentCount: Int): Boolean =
        pendingAttachmentCount in 0 until AttachmentLimits.MAX_PENDING_IMAGES
}
