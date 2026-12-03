package com.foss.ytportrait.reframe

data class KeyframeTarget(
    val positionMs: Long,
    val suggestedCenterX: Float,
    val isShotCut: Boolean,
    val motionEnergy: Float,
)

data class LookAheadDecision(
    val isShotCut: Boolean,
    val cutTimestampMs: Long,
    val suggestedCenterX: Float,
)

/**
 * Thread-safe sliding window of look-ahead camera targets indexed by media position (ms).
 * Keeps ~1.5–2 seconds of future analysis so playback can snap cleanly on cuts and avoid
 * premature panning across shot boundaries.
 */
class ReframeTimeline {
    private val lock = Any()
    private val entries = ArrayDeque<KeyframeTarget>()

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    fun record(positionMs: Long, result: FrameAnalysisResult) {
        synchronized(lock) {
            // If playback jumped backwards (e.g. seek), drop stale future entries
            while (entries.isNotEmpty() && entries.last().positionMs > positionMs + 250L) {
                entries.removeLast()
            }
            entries.addLast(
                KeyframeTarget(
                    positionMs = positionMs,
                    suggestedCenterX = result.suggestedCenterX,
                    isShotCut = result.isShotCut,
                    motionEnergy = result.motionEnergy,
                )
            )
            while (entries.size > MAX_ENTRIES) {
                entries.removeFirst()
            }
        }
    }

    fun getDecisionFor(
        positionMs: Long,
        lookaheadWindowMs: Long = 1_500L,
    ): LookAheadDecision? {
        synchronized(lock) {
            if (entries.isEmpty()) return null

            while (entries.size > 1 && entries.first().positionMs < positionMs - 1_500L) {
                entries.removeFirst()
            }

            // 1. Check if we are crossing a detected shot cut right now
            val activeCut = entries.firstOrNull {
                it.isShotCut && it.positionMs in (positionMs - 70L)..(positionMs + 70L)
            }
            if (activeCut != null) {
                val postCutTarget = entries.firstOrNull {
                    it.positionMs >= activeCut.positionMs && it.motionEnergy > 0.015f
                } ?: activeCut
                return LookAheadDecision(
                    isShotCut = true,
                    cutTimestampMs = activeCut.positionMs,
                    suggestedCenterX = postCutTarget.suggestedCenterX,
                )
            }

            // 2. Gather look-ahead window [positionMs, positionMs + lookaheadWindowMs],
            // stopping at the next shot cut so we don't blend across unrelated shots.
            var weightedSum = 0f
            var weightTotal = 0f
            var latestBefore: KeyframeTarget? = null

            for (entry in entries) {
                if (entry.positionMs <= positionMs) {
                    latestBefore = entry
                    continue
                }
                if (entry.positionMs > positionMs + lookaheadWindowMs) break
                if (entry.isShotCut) break

                if (entry.motionEnergy > 0.015f) {
                    val deltaSec = (entry.positionMs - positionMs) / 1_000f
                    val weight = (1.5f - deltaSec * 0.6f).coerceAtLeast(0.25f) *
                        (1f + entry.motionEnergy * 4f)
                    weightedSum += entry.suggestedCenterX * weight
                    weightTotal += weight
                }
            }

            if (weightTotal > 0f) {
                return LookAheadDecision(
                    isShotCut = false,
                    cutTimestampMs = -1L,
                    suggestedCenterX = (weightedSum / weightTotal).coerceIn(0.15f, 0.85f),
                )
            }

            val fallback = latestBefore ?: return null
            return LookAheadDecision(
                isShotCut = false,
                cutTimestampMs = -1L,
                suggestedCenterX = fallback.suggestedCenterX,
            )
        }
    }

    companion object {
        private const val MAX_ENTRIES = 120
    }
}
