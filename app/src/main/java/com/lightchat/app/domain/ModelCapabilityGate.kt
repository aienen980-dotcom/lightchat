package com.lightchat.app.domain

import com.lightchat.app.model.MessageNode
import com.lightchat.app.model.ModelCapabilities
import com.lightchat.app.model.ModelInfo
import com.lightchat.app.model.Role
import com.lightchat.app.model.capabilities
import com.lightchat.app.model.toJson

/**
 * Per-model capability rules for image input.
 *
 * Unknown capability metadata (`null`) is permissive: only an explicit
 * `vision == false` blocks image input. This keeps models listed by providers
 * that expose no capability metadata usable exactly as before.
 */
object ModelCapabilityGate {

    /** True only when the model explicitly declares no vision support and the context has images. */
    fun blocksImageInput(capabilities: ModelCapabilities?, hasImages: Boolean): Boolean =
        hasImages && capabilities?.vision == false

    fun blocksImageInput(model: ModelInfo?, hasImages: Boolean): Boolean =
        blocksImageInput(model?.capabilities(), hasImages)

    /** True when a user message on the path carries at least one attachment. */
    fun hasImagesInPath(messages: List<MessageNode>): Boolean =
        messages.any { it.role == Role.USER && it.attachmentIds.isNotEmpty() }

    /**
     * Initial checkbox state: explicitly unsupported is unchecked; supported or
     * unknown (no metadata, no selected model) defaults to checked.
     */
    fun defaultImageSupport(capabilities: ModelCapabilities?): Boolean =
        capabilities?.vision != false

    /**
     * Returns a copy of [model] with `vision` set, keeping its other capability
     * fields, source, and every other column intact.
     */
    fun withVision(model: ModelInfo, supported: Boolean): ModelInfo {
        val updated = model.capabilities().copy(vision = supported)
        return model.copy(capabilitiesJson = updated.toJson())
    }
}
