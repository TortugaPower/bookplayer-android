package com.tortugapower.audiobookplayer.logic

/**
 * The whole-book seeks the app's controller has sent through the session command (PlaybackManager.seekWholeBook)
 * that it doesn't show yet. Unlike `seekTo`, a custom command doesn't move the controller's position at once, so
 * until the seeks sent come back (one seek discontinuity each, or a refusal) the position to read is the last
 * target: a second skip right after the first starts from the first one's target, and a pause right after a seek
 * saves the target. A target belongs to the book it was sent for ([owner], compared by identity): another book
 * loaded meanwhile reads its own position.
 */
class PendingWholeBookSeek {
    private var owner: Any? = null
    private var targetMs = 0L
    private var inFlight = 0

    /** A seek to [targetMs] in [owner]'s book was sent */
    fun sent(owner: Any, targetMs: Long) {
        if (this.owner !== owner) clear()
        this.owner = owner
        this.targetMs = targetMs
        inFlight++
    }

    /** One seek sent has come back (its discontinuity) or was refused: once the last one has, nothing is pending */
    fun back() {
        if (inFlight > 0 && --inFlight == 0) clear()
    }

    /** Nothing pending any more: a seek of another kind superseded it, or it took too long to come back */
    fun clear() {
        owner = null
        targetMs = 0L
        inFlight = 0
    }

    /** Whether a seek is pending in [owner]'s book */
    fun isPendingFor(owner: Any?): Boolean = owner != null && this.owner === owner

    /** The position to read in [owner]'s book: the last target while a seek is pending there, else null */
    fun positionFor(owner: Any?): Long? = if (isPendingFor(owner)) targetMs else null
}
