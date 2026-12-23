package com.markgurevich.ankigate

/**
 * Pure gate-counting logic, kept separate so it can be unit-tested.
 * Ease values follow AnkiDroid: 1 Again, 2 Hard, 3 Good, 4 Easy.
 */
class GateProgress(
    successfulCount: Int = 0,
    countedCardKeys: Collection<String> = emptySet()
) {
    var successfulCount: Int = successfulCount.coerceAtLeast(0)
        private set

    private val countedKeys = countedCardKeys.toMutableSet()

    val countedCardKeys: Set<String>
        get() = countedKeys.toSet()

    fun record(cardKey: String, ease: Int, countHard: Boolean): Boolean {
        val qualifies = ease == 3 || ease == 4 || (ease == 2 && countHard)
        if (!qualifies || cardKey in countedKeys) return false
        countedKeys.add(cardKey)
        successfulCount += 1
        return true
    }

    fun reset() {
        successfulCount = 0
        countedKeys.clear()
    }
}
