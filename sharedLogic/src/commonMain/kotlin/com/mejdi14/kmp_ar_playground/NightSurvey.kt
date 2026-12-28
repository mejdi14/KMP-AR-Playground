package com.mejdi14.kmp_ar_playground

/** Per scan. Only a new camera position can renew the time for another search. */
internal class SurveyProgress {
    companion object {
        // Seven half votes settle a faint edge. Searches at views eight and ten can then agree.
        const val FAINT_VIEWS = 10
        private const val RECENT_SECONDS = 2.5
        private const val LIMIT_SECONDS = 12.0
    }

    private var views = 0
    private var lastView = Double.NEGATIVE_INFINITY

    fun needsMoreViews(elapsed: Double, samples: Int, hasWalls: Boolean, pendingWall: Boolean): Boolean {
        if (samples > views) {
            views = samples
            lastView = elapsed
        }
        // A bright wall can be confirmed at six even when most of the picture looks well lit.
        // After ten views only a new candidate awaiting its second search buys more time.
        return (pendingWall || hasWalls && views < FAINT_VIEWS) &&
            elapsed - lastView < RECENT_SECONDS && elapsed < LIMIT_SECONDS
    }
}
