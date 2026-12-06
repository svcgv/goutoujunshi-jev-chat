package com.jev.probe.capture

/**
 * Classifies the window reported by a WINDOW_STATE_CHANGED event.
 *
 * The overlay panel is itself a window belonging to this app. When it takes or
 * releases focus (for example while the user taps "填入" and the panel collapses)
 * the service can observe its own package as the active window. Treating that as
 * "the user left the chat app" cancelled the in-flight fill, cleared the analysed
 * conversation, and hid the panel — so the draft was never written and the next
 * tap showed a blank slate.
 */
internal object ForegroundApp {

    /** Adapter support and overlay exposure are intentionally different lists. */
    val overlayPackages: Set<String> = setOf(
        "com.tencent.mm",
        "com.tencent.mobileqq"
    )

    sealed interface Kind {
        /** Our package without a window role. See [WindowRole] for the decision. */
        data object OwnApp : Kind
        /** A package accepted by the caller's adapter set. */
        data object ChatApp : Kind
        /** A different, unrelated app: the user really left the conversation. */
        data object Foreign : Kind
    }

    /**
     * Describes which layer produced a window event. The active package alone is
     * insufficient: an IME, a transient system overlay and our own overlay all
     * report independently of the application underneath them.
     */
    enum class WindowRole {
        /** A real activity. Permission, authorization and settings screens stay here. */
        Application,
        InputMethod,
        /** A transient status/popup layer, not a window that represents navigation. */
        SystemOverlay,
        OwnOverlay
    }

    data class Observation(
        val packageName: String?,
        val role: WindowRole = WindowRole.Application
    )

    enum class OverlayEffect {
        SHOW,
        HIDE,
        PRESERVE
    }

    data class Decision(
        val foregroundKind: Kind,
        val overlayEffect: OverlayEffect,
        val cancelWork: Boolean
    ) {
        /** The stable application is one of the two apps allowed to show the bubble. */
        val overlayAllowed: Boolean get() = foregroundKind == Kind.ChatApp
    }

    /**
     * Tracks the last definitive application while ignoring transient windows.
     * The service still owns showing/hiding and must consult [Decision.overlayEffect].
     */
    class Tracker(
        private val ownPackage: String,
        adapterPackages: Set<String>
    ) {
        private val supportedPackages = adapterPackages intersect overlayPackages
        private var stableKind: Kind = Kind.Foreign

        fun observe(observation: Observation): Decision {
            val pkg = observation.packageName?.trim()?.takeIf { it.isNotEmpty() }
            if (observation.role != WindowRole.Application || pkg == null) {
                return preserveStableChoice()
            }

            stableKind = when {
                pkg == ownPackage -> Kind.OwnApp
                pkg in supportedPackages -> Kind.ChatApp
                else -> Kind.Foreign
            }
            return when (stableKind) {
                Kind.ChatApp -> Decision(Kind.ChatApp, OverlayEffect.SHOW, cancelWork = false)
                Kind.OwnApp,
                Kind.Foreign -> Decision(stableKind, OverlayEffect.HIDE, cancelWork = true)
            }
        }

        private fun preserveStableChoice() = Decision(
            foregroundKind = stableKind,
            overlayEffect = OverlayEffect.PRESERVE,
            cancelWork = false
        )
    }

    /** Legacy package-only classification. Overlay decisions should use [Tracker]. */
    fun classify(foregroundPackage: String?, ownPackage: String, adapterPackages: Set<String>): Kind =
        when {
            foregroundPackage.isNullOrBlank() -> Kind.ChatApp
            foregroundPackage == ownPackage -> Kind.OwnApp
            foregroundPackage in adapterPackages -> Kind.ChatApp
            else -> Kind.Foreign
        }

    /** Our own windows and the chat app itself must never cancel the run. */
    fun shouldCancelWork(kind: Kind): Boolean = kind == Kind.Foreign

    /** Only a genuinely foreign app should take the panel away. */
    fun shouldHideOverlay(kind: Kind): Boolean = kind == Kind.Foreign
}
