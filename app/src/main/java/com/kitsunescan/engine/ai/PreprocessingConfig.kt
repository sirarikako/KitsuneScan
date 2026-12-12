package com.kitsunescan.engine.ai

import com.kitsunescan.restoration.*

/** The nullable request is consumed as a unit. NONE is a paper mode, never a sentinel. */
data class ProcessingChoice(
    val mode: PaperMode,
    val edges: Boolean,
    val ink: Boolean
) : java.io.Serializable

internal fun legacyMode(binary: Boolean) = if (binary) PaperMode.GAUSSIAN_BINARY else PaperMode.NONE

internal val LocalRestorationParameters.paper: PreprocessingOptions
    get() = preprocessing ?: PreprocessingOptions(mode = legacyMode(binarizationEnabled), edgesEnabled = false)

internal val LocalRestorationParameters.choice: ProcessingChoice
    get() = ProcessingChoice(paper.mode, paper.edgesEnabled, paper.ink.enabled)

internal fun LocalRestorationParameters.withPaper(options: PreprocessingOptions) =
    copy(preprocessing = options, binarizationEnabled = options.mode == PaperMode.GAUSSIAN_BINARY)

internal fun LocalRestorationParameters.withChoice(choice: ProcessingChoice) = withPaper(
    paper.copy(mode = choice.mode, edgesEnabled = choice.edges, ink = paper.ink.copy(enabled = choice.ink))
)

/** Persist a complete request separately from the AI presets, including disabled sub-options. */
internal object PaperConfig {
    val defaults = PreprocessingOptions(enhancement = ColorEnhancementOptions(blackClip = 0.40))

    fun fields(p: PreprocessingOptions): Map<String, Any> = buildMap {
        put("paperMode", p.mode)
        put("edgesEnabled", p.edgesEnabled)
        with(p.enhancement) {
            put("backgroundEdge", backgroundEdge)
            put("closingKernel", closingKernel)
            put("smoothingKernel", smoothingKernel)
            put("sharpen", sharpen)
            put("minimumSigma", minimumSigma)
            put("sigmaDivisor", sigmaDivisor)
            put("sharpenAmount", amount)
            put("blackClip", blackClip)
            put("whiteClip", whiteClip)
            put("gamma", gamma)
        }
        with(p.edges) {
            put("removeBorder", removeBorder)
            put("compensateShadow", compensateShadow)
            put("edgeStrength", strength)
            put("searchPercent", searchPercent)
            put("darkThreshold", darkThreshold)
            put("transitionPixels", transitionPixels)
            put("protectStrokes", protectStrokes)
            put("protectColor", protectColor)
            put("profileEnabled", profile.enabled)
            put("adaptiveLuma", profile.adaptiveLuma)
            put("maxGap", profile.maxGap)
            put("maxInset", profile.maxInset)
            put("smoothingRadius", profile.smoothingRadius)
            profile.minimumConfidence?.let { put("minimumConfidence", it) }
            put("boundaryEnabled", boundary.enabled)
            put("maxSearchPercent", boundary.maxSearchPercent)
            put("cleanupResidual", boundary.cleanupResidual)
            put("connected", boundary.connected)
        }
        with(p.ink) {
            put("inkEnabled", enabled)
            put("inkColors", colors)
            put("inkMethod", method)
            put("inkStrength", strength)
            put("inkDilation", dilation)
        }
    }

    fun decode(f: Map<String, String>): PreprocessingOptions? {
        if ("paperMode" !in f) return null // old jobs keep the original binary flag and no extra stages
        fun bool(key: String) = f.getValue(key).toBooleanStrict()
        fun int(key: String) = f.getValue(key).toInt()
        fun number(key: String) = f.getValue(key).toDouble()
        fun name(key: String) = f.getValue(key).removeSurrounding("\"")
        return PreprocessingOptions(
            mode = PaperMode.valueOf(name("paperMode")),
            enhancement = ColorEnhancementOptions(
                int("backgroundEdge"), int("closingKernel"), int("smoothingKernel"), bool("sharpen"),
                number("minimumSigma"), int("sigmaDivisor"), number("sharpenAmount"),
                number("blackClip"), number("whiteClip"), number("gamma")
            ),
            edgesEnabled = bool("edgesEnabled"),
            edges = BorderCleanupOptions(
                bool("removeBorder"), bool("compensateShadow"), BorderCleanupStrength.valueOf(name("edgeStrength")),
                number("searchPercent"), int("darkThreshold"), int("transitionPixels"),
                bool("protectStrokes"), bool("protectColor"),
                BorderProfileOptions(bool("profileEnabled"), bool("adaptiveLuma"), int("maxGap"),
                    int("maxInset"), int("smoothingRadius"), f["minimumConfidence"]?.toInt()),
                PaperBoundaryOptions(bool("boundaryEnabled"), number("maxSearchPercent"),
                    bool("cleanupResidual"), connected = bool("connected"))
            ),
            ink = ColorPreeraseOptions(bool("inkEnabled"), InkColors.valueOf(name("inkColors")),
                InkDetection.valueOf(name("inkMethod")), int("inkStrength"), int("inkDilation"))
        )
    }
}
