package com.smartmirror.sender.rtc

/**
 * Decides what goes to the TV next: first the photo to look at, then its neighbours, so
 * that the next swipe finds them already there. Pure logic, unit-tested on the JVM.
 */
class PhotoQueue {
    sealed interface Step {
        /** The TV holds it already. */
        data class Show(val id: Int) : Step

        data class Send(val id: Int, val show: Boolean) : Step
    }

    /** False for TVs of version 0.3.0, which show whatever arrives. */
    var preload = false

    /** The photo to show, then the ones to have ready. */
    private var wanted: List<Int> = emptyList()
    private val held = ArrayDeque<Int>()
    private val unreadable = mutableSetOf<Int>()

    /** What the TV is showing, as far as it has been told. */
    var shown: Int? = null
        private set

    fun want(ids: List<Int>) {
        wanted = if (preload) ids else ids.take(1)
    }

    fun next(): Step? {
        val current = wanted.firstOrNull() ?: return null
        if (shown != current && current !in unreadable) {
            return if (current in held) Step.Show(current) else Step.Send(current, show = true)
        }
        return wanted.drop(1).firstOrNull { it !in held && it !in unreadable }?.let { Step.Send(it, show = false) }
    }

    /** Whether a photo on its way is still worth finishing. */
    fun isUseful(id: Int): Boolean {
        val current = wanted.firstOrNull() ?: return false
        return id == current || (shown == current && id in wanted)
    }

    fun isWantedNow(id: Int) = wanted.firstOrNull() == id

    fun onDone(step: Step) {
        when (step) {
            is Step.Show -> shown = step.id
            is Step.Send -> {
                if (step.show) shown = step.id
                if (!preload) return
                // The TV counts the same way: the last ones received, oldest out.
                held.remove(step.id)
                held.addLast(step.id)
                if (held.size > MAX_HELD) held.removeFirst()
            }
        }
    }

    fun onUnreadable(id: Int) {
        unreadable += id
    }

    /** After "hide" the TV holds nothing. */
    fun clear() {
        wanted = emptyList()
        held.clear()
        shown = null
    }

    private companion object {
        const val MAX_HELD = 4
    }
}
