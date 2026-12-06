package com.jev.probe.capture

/**
 * Combines the two passive sources that can identify a WeChat/QQ conversation.
 *
 * A tree title is usually the cheapest and most reliable source. A calibrated
 * OCR region is needed when the app draws the title itself. If both are present
 * but disagree, neither source is safe: the caller must ask the user instead of
 * carrying an old binding forward.
 */
internal object ConversationTitleSources {
    fun resolve(treeTitle: String?, ocrTitle: String?): String? {
        val tree = clean(treeTitle)
        val ocr = clean(ocrTitle)
        return when {
            tree == null -> ocr
            ocr == null -> tree
            tree.equals(ocr, ignoreCase = true) -> tree
            else -> null
        }
    }

    private fun clean(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() }
}
