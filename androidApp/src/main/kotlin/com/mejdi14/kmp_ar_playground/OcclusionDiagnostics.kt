package com.mejdi14.kmp_ar_playground

import kotlinx.coroutines.flow.MutableStateFlow

/** GL-thread counters, text only. Never log images, coordinates or pose. */
internal class OcclusionDiagnostics {
    enum class View { OFF, STATUS, DENSE, RAW, FUSED }
    val mode = MutableStateFlow(View.OFF)
    val report = MutableStateFlow("")
    var localTrace = false
    var tracking = ""
    var anchor = ""
    var sensor = ""
    var probe = ""
    var timing = ""
    private var last = 0L
    private var previous = ""
    private var losses = 0
    private var lastLoss = "none"

    fun publish(clock: FrameClock, stamp: Long, reason: String, fade: Float = 0f, lost: Boolean = false) {
        val view = mode.value
        if (view == View.OFF) return
        val now = System.nanoTime()
        if (lost && reason != previous) {
            losses++
            lastLoss = reason
        }
        if (now - last < 150_000_000L && reason == previous) return
        previous = reason
        last = now
        report.value = buildString {
            appendLine("$view • $reason • fade ${(fade * 100).toInt()}%")
            appendLine("Camera $tracking • anchor $anchor")
            appendLine("t $stamp • ${clock.decision} • age ${(now - clock.receivedNs) / 1_000_000} ms")
            appendLine("repeat ${clock.repeats} • rejected ${clock.rejects} • losses $losses ($lastLoss)")
            if (!lost && reason == "mesh") {
                appendLine(sensor)
                appendLine(probe)
                append(timing)
            }
        }.trim()
        if (localTrace) android.util.Log.d("NightOcclusion", report.value.replace('\n', ' '))
    }
}
