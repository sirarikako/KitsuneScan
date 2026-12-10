package com.kitsunescan.engine.ai

import com.kitsunescan.restoration.AiMaskExpansionMode
import com.kitsunescan.restoration.AiMaskExpansionTarget
import com.kitsunescan.restoration.AiOutputMode
import com.kitsunescan.restoration.MirrorEnhancement
import com.kitsunescan.restoration.NoiseCleanupOptions
import com.kitsunescan.restoration.OutputGrid
import com.kitsunescan.restoration.ProcessingProfile
import com.kitsunescan.restoration.QualityComposition
import com.kitsunescan.restoration.ResidualCleanupOptions
import com.kitsunescan.restoration.RestorationOptions
import com.kitsunescan.restoration.ScaleInterpolation
import kotlin.math.abs
import kotlin.math.roundToInt

enum class QualityPreset { PRESERVE_CONTENT, BALANCED, REMOVE_HANDWRITING }
enum class QualityScaleMode(val factor: Double?) { AUTO(null), X1(1.0), X1_5(1.5), X2(2.0), X2_5(2.5) }
enum class ScaleWindowOverride { AUTO, ON, OFF }

/** Spatial distances and areas are expressed in 1x input-grid pixels. */
data class QualityPresetConfig(
    val window: Int = 101,
    val offset: Int = 10,
    val scaleMode: QualityScaleMode = QualityScaleMode.AUTO,
    val interpolation: ScaleInterpolation = ScaleInterpolation.BICUBIC,
    val scaleWindowOverride: ScaleWindowOverride = ScaleWindowOverride.AUTO,
    val mirror: MirrorEnhancement = MirrorEnhancement.NONE,
    val composition: QualityComposition = QualityComposition()
) {
    init {
        require(window in 11..151 && window % 2 == 1)
        require(offset in 0..30)
    }

    companion object {
        fun factory(preset: QualityPreset): QualityPresetConfig = QualityPresetConfig(composition = when (preset) {
            QualityPreset.PRESERVE_CONTENT -> QualityComposition(mode = AiOutputMode.MASKED)
            QualityPreset.BALANCED -> QualityComposition(
                mode = AiOutputMode.HYBRID, hardEraseThreshold = 0.90f,
                expansionMode = AiMaskExpansionMode.HYSTERESIS_CONNECTED,
                connectedSeedThreshold = 0.85f, connectedCandidateThreshold = 0.25f,
                connectedMaxDistance = 2,
                residualCleanup = ResidualCleanupOptions(true, 0.25f, 2, 100, 0.50f)
            )
            QualityPreset.REMOVE_HANDWRITING -> QualityComposition(
                mode = AiOutputMode.HYBRID, hardEraseThreshold = 0.75f,
                expansionMode = AiMaskExpansionMode.HYSTERESIS_CONNECTED,
                expansionTarget = AiMaskExpansionTarget.BOTH,
                residualCleanup = ResidualCleanupOptions(true, 0.15f, 4, 400, 0.35f)
            )
        })

        fun legacy(window: Int = 101, offset: Int = 10) =
            QualityPresetConfig(window, offset, QualityScaleMode.X1, scaleWindowOverride = ScaleWindowOverride.OFF)
    }
}

class InferencePixelLimitException(val pixels: Long) :
    IllegalArgumentException("Inference resolution exceeds 12,000,000 pixels ($pixels). Reduce the scale or input size.")

data class RestorationScalePlan(val scale: Double, val width: Int, val height: Int) {
    val pixels: Long get() = width.toLong() * height
}

object RestorationScalePlanner {
    fun plan(width: Int, height: Int, mode: QualityScaleMode): RestorationScalePlan {
        require(width > 0 && height > 0)
        val inputPixels = width.toLong() * height
        if (inputPixels > OutputGrid.MAX_INFERENCE_PIXELS) throw InferencePixelLimitException(inputPixels)
        fun at(factor: Double) = RestorationScalePlan(factor, (width * factor).roundToInt(), (height * factor).roundToInt())
        val manual = mode.factor
        if (manual != null) {
            require(manual in ProcessingProfile.SUPPORTED_SCALES)
            return at(manual).also {
                if (it.pixels > OutputGrid.MAX_INFERENCE_PIXELS) throw InferencePixelLimitException(it.pixels)
            }
        }
        if (maxOf(width, height) >= 2200 || at(1.5).pixels > OutputGrid.MAX_INFERENCE_PIXELS) return at(1.0)
        return ProcessingProfile.SUPPORTED_SCALES.map(::at)
            .filter { it.pixels <= OutputGrid.MAX_INFERENCE_PIXELS }
            .minWith(compareBy<RestorationScalePlan> { abs(maxOf(it.width, it.height) - 2400) }.thenBy { it.scale })
    }
}

data class ResolvedQuality(val scale: RestorationScalePlan, val profile: ProcessingProfile, val options: RestorationOptions)

object QualityPresetResolver {
    fun resolve(config: QualityPresetConfig, width: Int, height: Int, binarizationEnabled: Boolean = true): ResolvedQuality {
        val plan = RestorationScalePlanner.plan(width, height, config.scaleMode)
        val areaFactor = plan.width.toDouble() / width * (plan.height.toDouble() / height)
        fun distance(base: Int, min: Int, max: Int) = (base * plan.scale).roundToInt().coerceIn(min, max)
        fun area(base: Int, max: Int) = (base * areaFactor).roundToInt().coerceIn(1, max)
        val c = config.composition
        val composition = c.copy(
            dilationRadius = distance(c.dilationRadius, 0, 8),
            connectedMaxDistance = distance(c.connectedMaxDistance, 1, 12),
            residualCleanup = c.residualCleanup.copy(
                maxNeighborDistance = distance(c.residualCleanup.maxNeighborDistance, 1, 12),
                maxComponentArea = area(c.residualCleanup.maxComponentArea, 5000)
            ),
            noiseCleanup = c.noiseCleanup.copy(
                maxNeighborDistance = distance(c.noiseCleanup.maxNeighborDistance, 1, 12),
                maxNoiseArea = area(c.noiseCleanup.maxNoiseArea, 200)
            )
        )
        return ResolvedQuality(plan, ProcessingProfile(
            window = config.window, offset = config.offset, scale = plan.scale,
            interpolation = config.interpolation, scaleWindow = when (config.scaleWindowOverride) {
                ScaleWindowOverride.AUTO -> plan.scale > 1.0
                ScaleWindowOverride.ON -> true
                ScaleWindowOverride.OFF -> false
            }
        ), RestorationOptions(config.mirror, composition, binarizationEnabled = binarizationEnabled))
    }

    fun withMode(c: QualityComposition, mode: AiOutputMode) =
        c.copy(mode = mode, hardEraseThreshold = if (mode == AiOutputMode.HYBRID)
            maxOf(c.hardEraseThreshold, c.handwritingThreshold) else c.hardEraseThreshold)
    fun withHandwritingThreshold(c: QualityComposition, value: Float) =
        c.copy(handwritingThreshold = value, hardEraseThreshold = if (c.mode == AiOutputMode.HYBRID)
            maxOf(value, c.hardEraseThreshold) else c.hardEraseThreshold)
    fun withHardEraseThreshold(c: QualityComposition, value: Float) =
        c.copy(hardEraseThreshold = value, handwritingThreshold = if (c.mode == AiOutputMode.HYBRID)
            minOf(value, c.handwritingThreshold) else c.handwritingThreshold)
    fun withExpansion(c: QualityComposition, mode: AiMaskExpansionMode) =
        c.copy(expansionMode = mode, connectedSeedThreshold = if (mode == AiMaskExpansionMode.HYSTERESIS_CONNECTED)
            maxOf(c.connectedSeedThreshold, c.connectedCandidateThreshold) else c.connectedSeedThreshold)
    fun withSeed(c: QualityComposition, value: Float) =
        c.copy(connectedSeedThreshold = value, connectedCandidateThreshold = minOf(value, c.connectedCandidateThreshold))
    fun withCandidate(c: QualityComposition, value: Float) =
        c.copy(connectedCandidateThreshold = value, connectedSeedThreshold = maxOf(value, c.connectedSeedThreshold))
}

/** Flat primitive JSON for existing serializedParameters; no user-entered strings. */
internal object QualityConfigCodec {
    private val field = Regex("""\s*"([A-Za-z0-9_]+)"\s*:\s*("(?:[A-Za-z0-9_]+)"|true|false|-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?)\s*""")

    fun parse(raw: String): Map<String, String> {
        val json = raw.trim()
        require(json.startsWith("{") && json.endsWith("}"))
        val body = json.substring(1, json.lastIndex)
        if (body.isBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        for (item in body.split(',')) {
            val match = requireNotNull(field.matchEntire(item)) { "Invalid quality configuration JSON" }
            require(result.put(match.groupValues[1], match.groupValues[2]) == null) { "Duplicate configuration field" }
        }
        return result
    }

    fun encode(fields: Map<String, Any>): String = fields.entries.joinToString(",", "{", "}") { (key, value) ->
        "\"$key\":" + when (value) {
            is Enum<*> -> "\"" + value.name + "\""
            is Number, is Boolean -> value.toString()
            else -> error("Unsupported configuration field")
        }
    }

    private inline fun <reified E : Enum<E>> Map<String, String>.enumField(key: String, default: E): E =
        get(key)?.let { raw -> require(raw.startsWith('"') && raw.endsWith('"')); enumValueOf<E>(raw.substring(1, raw.lastIndex)) } ?: default
    private fun Map<String, String>.int(key: String, default: Int) = get(key)?.toInt() ?: default
    private fun Map<String, String>.float(key: String, default: Float) = get(key)?.toFloat() ?: default
    private fun Map<String, String>.bool(key: String, default: Boolean) = get(key)?.toBooleanStrict() ?: default

    fun fields(config: QualityPresetConfig): Map<String, Any> = linkedMapOf(
        "window" to config.window, "offset" to config.offset, "scaleMode" to config.scaleMode,
        "interpolation" to config.interpolation, "scaleWindowOverride" to config.scaleWindowOverride,
        "mirror" to config.mirror
    ) + compositionFields(config.composition)

    fun compositionFields(c: QualityComposition): Map<String, Any> = linkedMapOf(
        "mode" to c.mode, "handwritingThreshold" to c.handwritingThreshold, "hardEraseThreshold" to c.hardEraseThreshold,
        "expansionMode" to c.expansionMode, "dilationRadius" to c.dilationRadius, "expansionTarget" to c.expansionTarget,
        "connectedSeedThreshold" to c.connectedSeedThreshold, "connectedCandidateThreshold" to c.connectedCandidateThreshold,
        "connectedMaxDistance" to c.connectedMaxDistance, "connectedRestrictNearOriginalInk" to c.connectedRestrictNearOriginalInk,
        "residualEnabled" to c.residualCleanup.enabled, "residualMinCandidateScore" to c.residualCleanup.minCandidateScore,
        "residualMaxNeighborDistance" to c.residualCleanup.maxNeighborDistance, "residualMaxComponentArea" to c.residualCleanup.maxComponentArea,
        "residualMinScorePixelRatio" to c.residualCleanup.minScorePixelRatio, "noiseEnabled" to c.noiseCleanup.enabled,
        "noiseMaxArea" to c.noiseCleanup.maxNoiseArea, "noiseMinScoreEvidence" to c.noiseCleanup.minScoreEvidence,
        "noiseRequireNearAiErased" to c.noiseCleanup.requireNearAiErased, "noiseMaxNeighborDistance" to c.noiseCleanup.maxNeighborDistance
    )

    fun decode(fields: Map<String, String>, fallback: QualityPresetConfig): QualityPresetConfig = with(fields) {
        val c = fallback.composition
        QualityPresetConfig(
            window = int("window", fallback.window), offset = int("offset", fallback.offset),
            scaleMode = enumField("scaleMode", fallback.scaleMode), interpolation = enumField("interpolation", fallback.interpolation),
            scaleWindowOverride = enumField("scaleWindowOverride", fallback.scaleWindowOverride), mirror = enumField("mirror", fallback.mirror),
            composition = QualityComposition(
                mode = enumField("mode", c.mode), handwritingThreshold = float("handwritingThreshold", c.handwritingThreshold),
                hardEraseThreshold = float("hardEraseThreshold", c.hardEraseThreshold), expansionMode = enumField("expansionMode", c.expansionMode),
                dilationRadius = int("dilationRadius", c.dilationRadius), expansionTarget = enumField("expansionTarget", c.expansionTarget),
                connectedSeedThreshold = float("connectedSeedThreshold", c.connectedSeedThreshold),
                connectedCandidateThreshold = float("connectedCandidateThreshold", c.connectedCandidateThreshold),
                connectedMaxDistance = int("connectedMaxDistance", c.connectedMaxDistance),
                connectedRestrictNearOriginalInk = bool("connectedRestrictNearOriginalInk", c.connectedRestrictNearOriginalInk),
                residualCleanup = ResidualCleanupOptions(
                    bool("residualEnabled", c.residualCleanup.enabled), float("residualMinCandidateScore", c.residualCleanup.minCandidateScore),
                    int("residualMaxNeighborDistance", c.residualCleanup.maxNeighborDistance), int("residualMaxComponentArea", c.residualCleanup.maxComponentArea),
                    float("residualMinScorePixelRatio", c.residualCleanup.minScorePixelRatio)
                ),
                noiseCleanup = NoiseCleanupOptions(
                    bool("noiseEnabled", c.noiseCleanup.enabled), int("noiseMaxArea", c.noiseCleanup.maxNoiseArea),
                    float("noiseMinScoreEvidence", c.noiseCleanup.minScoreEvidence), bool("noiseRequireNearAiErased", c.noiseCleanup.requireNearAiErased),
                    int("noiseMaxNeighborDistance", c.noiseCleanup.maxNeighborDistance)
                )
            )
        )
    }
}
