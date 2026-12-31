package com.lightchat.app.ui.chat

/** Availability is based on the original real usage formatter; this stores no usage/content. */
internal data class TechnicalDetailsVisibility(val showToggle: Boolean, val expanded: Boolean)

/** Bounded per-owner interaction state. New owners start collapsed; no hidden raw text is cached. */
internal class TechnicalDetailsExpansion<K>(maxExpanded: Int = 200) {
    private val limit = maxExpanded.coerceIn(1, 512)
    private val expandedKeys = LinkedHashSet<K>()

    fun present(key: K, available: Boolean): TechnicalDetailsVisibility =
        TechnicalDetailsVisibility(showToggle = available, expanded = available && key in expandedKeys)

    /** Returns the new expansion state; unavailable content cannot be expanded. */
    fun toggle(key: K, available: Boolean): Boolean {
        if (!available) return false
        if (expandedKeys.remove(key)) return false
        expandedKeys.add(key)
        while (expandedKeys.size > limit) {
            val iterator = expandedKeys.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        return true
    }

    fun clear() { expandedKeys.clear() }
}
