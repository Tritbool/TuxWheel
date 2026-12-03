package io.github.tuxwheel.ble

/**
 * State machine for BLE "cohabitation" (attach) sessions.
 *
 * Android keeps a single ACL link per peripheral, shared between every app on the
 * phone. When another app (EUC World, DarknessBot, the OEM app) already owns the link
 * to the wheel, `connectGatt` towards the remembered address attaches this client to
 * that existing link: no advertising is needed and the wheel sees nothing. The stack
 * fans characteristic notifications out to every subscribed client, so telemetry
 * keeps flowing through the regular euc_ble_library pipeline.
 *
 * The machine only tracks the attach lifecycle; the telemetry path is unchanged and
 * shared with the normal (link-owner) connection. Attach sessions are strictly
 * read-only: every register write except the notification CCCD is refused at the
 * BleSessionViewModel level while attached.
 */
enum class AttachSessionPhase {
    /** No attach session in progress. */
    IDLE,

    /** `connectGatt` issued towards the remembered address; the link is not up yet. */
    ATTACHING,

    /** Attached to an existing ACL link and receiving telemetry. */
    ATTACHED,

    /** The attach attempt failed (typically status 133: the wheel is not reachable). */
    FAILED,

    /** The link was dropped after having been attached (the other app disconnected). */
    PEER_DETACHED,
}

sealed interface AttachSessionEvent {
    val address: String

    data class AttachStarted(override val address: String) : AttachSessionEvent
    data class Attached(override val address: String, val durationMs: Long) : AttachSessionEvent
    data class AttachFailed(override val address: String, val durationMs: Long) : AttachSessionEvent
    data class DetachedByPeer(override val address: String, val attachedMs: Long) : AttachSessionEvent
    data class Stopped(override val address: String) : AttachSessionEvent
}

class AttachSessionStateMachine(private val now: () -> Long = { System.currentTimeMillis() }) {

    var phase: AttachSessionPhase = AttachSessionPhase.IDLE
        private set

    var address: String? = null
        private set

    private var startedAt = 0L
    private var attachedAt = 0L

    val isAttachingOrAttached: Boolean
        get() = phase == AttachSessionPhase.ATTACHING || phase == AttachSessionPhase.ATTACHED

    /**
     * Begins an attach attempt towards [target]. Refused while another attach attempt is
     * already running; restarting after a failure or a peer detach is allowed.
     */
    fun startAttach(target: String): AttachSessionEvent.AttachStarted? {
        if (isAttachingOrAttached) return null
        phase = AttachSessionPhase.ATTACHING
        address = target
        startedAt = now()
        return AttachSessionEvent.AttachStarted(target)
    }

    /**
     * The stack reported STATE_CONNECTED: this client is attached to the existing link.
     * Only valid while ATTACHING.
     */
    fun onConnected(): AttachSessionEvent.Attached? {
        if (phase != AttachSessionPhase.ATTACHING) return null
        attachedAt = now()
        phase = AttachSessionPhase.ATTACHED
        return AttachSessionEvent.Attached(address.orEmpty(), attachedAt - startedAt)
    }

    /**
     * The link went down while attached. In cohabitation this means the other app
     * dropped the wheel, so the UI can offer to take over with a normal connection.
     */
    fun onLinkLost(): AttachSessionEvent.DetachedByPeer? {
        if (phase != AttachSessionPhase.ATTACHED) return null
        val target = address.orEmpty()
        val event = AttachSessionEvent.DetachedByPeer(target, now() - attachedAt)
        phase = AttachSessionPhase.PEER_DETACHED
        return event
    }

    /**
     * The attach attempt failed before the link came up. This is the status-133 shape:
     * the wheel is not advertising and cannot be attached from this phone because it is
     * owned by another *device* (another app of this phone would share the same link).
     */
    fun onFailure(): AttachSessionEvent.AttachFailed? {
        if (phase != AttachSessionPhase.ATTACHING) return null
        val target = address.orEmpty()
        val event = AttachSessionEvent.AttachFailed(target, now() - startedAt)
        phase = AttachSessionPhase.FAILED
        return event
    }

    /**
     * Clears the attach session, e.g. before falling back to a normal TuxWheel
     * connection or after a user-initiated detach. Idempotent.
     */
    fun stop(): AttachSessionEvent.Stopped? {
        val target = address
        phase = AttachSessionPhase.IDLE
        address = null
        startedAt = 0L
        attachedAt = 0L
        return target?.let { AttachSessionEvent.Stopped(it) }
    }
}
