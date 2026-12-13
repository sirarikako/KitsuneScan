package com.kitsunescan.feature.editor

import com.kitsunescan.core.data.*
import com.kitsunescan.engine.renderer.RenderSpec
import org.junit.Assert.*
import org.junit.Test

class PreviewPixelsTest {
    private val input = RenderSnapshot(
        PageRow("page", "doc", 0, "asset"),
        EditRevisionRow("rev", "page", "grid", createdAt = 1),
        GeometryRow("grid", "page", 3000, 4000, "quad"),
        RestorationRow("ai", "grid", "asset", "output", "model", "version", "hash", "{}",
            "CPU", 3000, 4000, true, "reference", 241),
        MaskRow("mask", "grid", "[]", "strokes"),
        AdjustmentRow("adjustment", "page", "params")
    )
    private fun key(snapshot: RenderSnapshot = input, edge: Int? = 1440, source: Boolean = false) =
        PreviewPixels.of("session", snapshot, RenderSpec(edge), source)

    @Test fun physicalChangesCanSharePixelsButSameSizedDifferentInputsCannot() {
        val resized = input.copy(
            revision = input.revision.copy(id = "next"),
            geometry = input.geometry.copy(id = "new", physicalWidthMm = 210.0),
            restoration = input.restoration!!.copy(id = "ai2", geometryId = "new"),
            mask = input.mask!!.copy(id = "mask2", geometryId = "new"))
        assertEquals(key(), key(resized))
        val output = checkNotNull(input.restoration)
        val mask = checkNotNull(input.mask)
        listOf(
            input.copy(page = input.page.copy(id = "other")),
            input.copy(page = input.page.copy(pdfPageIndex = 1)),
            input.copy(page = input.page.copy(sourceAssetId = "other")),
            input.copy(geometry = input.geometry.copy(transformJson = "rotated")),
            input.copy(restoration = output.copy(outputAssetId = "other")),
            input.copy(restoration = output.copy(binaryReferenceAssetId = "other")),
            input.copy(restoration = output.copy(binaryReferenceAssetId = null, rgbReferenceAssetId = "rgb")),
            input.copy(restoration = output.copy(whiteBackground = 255)),
            input.copy(mask = mask.copy(regionsJson = "legacy")),
            input.copy(mask = mask.copy(strokesJson = "changed")),
            input.copy(adjustment = null)
        ).forEach { assertNotEquals(key(), key(it)) }
        assertNotEquals(key(), key(edge = null))
        assertNotEquals(key(), PreviewPixels.of("another", input, RenderSpec(1440)))
        assertTrue(runCatching { key(input.copy(mask = mask.copy(geometryId = "wrong"))) }.isFailure)
    }

    @Test fun referenceTypeAssetAndFillIndependentlyAffectPixels() {
        val rgb = checkNotNull(input.restoration).copy(binaryReferenceAssetId = null, whiteBackground = null)
        val first = input.copy(restoration = rgb.copy(rgbReferenceAssetId = "rgb-a"))
        assertNotEquals(key(first), key(input.copy(restoration = rgb.copy(rgbReferenceAssetId = "rgb-b"))))
        assertNotEquals(key(first), key(input.copy(restoration = rgb)))
        val mask = checkNotNull(input.mask)
        fun fill(name: String) = key(first.copy(mask = mask.copy(strokesJson = """{"fill":"$name"}""")))
        assertNotEquals(fill("RECORDED"), fill("OPAQUE_WHITE"))
    }

    @Test fun fullSourceIgnoresCropAndEditingButIsNeverAnAdjustedDisplay() {
        val changed = input.copy(geometry = input.geometry.copy(transformJson = "other"),
            restoration = null, mask = null, adjustment = null)
        assertEquals(key(source = true), key(changed, source = true))
        assertNotEquals(key(source = true), key())
        assertNotEquals(key(source = true), key(edge = 2560, source = true))
    }

    @Test fun withoutCandidateMatchesAppliedDraftOnlyWhenAllPixelInputsMatch() {
        val base = input.copy(restoration = null, mask = null)
        val restoration = checkNotNull(input.restoration)
        val candidateSnapshot = base.copy(restoration = restoration, mask = null)
        val candidateKey = PreviewPixels.of(
            session = "session",
            input = candidateSnapshot,
            spec = RenderSpec(),
            sourceOnly = false,
            candidateId = restoration.id,
            candidateRevision = 2L
        )
        val appliedSnapshot = base.copy(
            revision = base.revision.copy(id = "applied-rev", restorationId = restoration.id),
            restoration = restoration,
            mask = null
        )
        val appliedKey = PreviewPixels.of("session", appliedSnapshot, RenderSpec(), candidate = null)

        // Different keys while candidate is active, but pixel-equivalent once promoted.
        assertNotEquals(candidateKey, appliedKey)
        assertEquals(appliedKey, candidateKey.withoutCandidate())

        // Discarded draft (no restoration) must NEVER match the candidate pixels.
        val discardedKey = PreviewPixels.of("session", base, RenderSpec(), candidate = null)
        assertNotEquals(discardedKey, candidateKey.withoutCandidate())

        // Different adjustment or different restoration asset must NEVER match.
        val adjustedKey = PreviewPixels.of(
            "session",
            appliedSnapshot.copy(adjustment = AdjustmentRow("adj2", "page", """{"brightness":10}""")),
            RenderSpec(),
            candidate = null
        )
        assertNotEquals(adjustedKey, candidateKey.withoutCandidate())
    }

    @Test fun candidatePromotionRejectsStrokeGeometryOrSessionMismatches() {
        val restoration = checkNotNull(input.restoration)
        val candidateSnapshot = input.copy(
            restoration = restoration,
            mask = MaskRow("m1", input.geometry.id, "[]", """{"strokes":[1]}""")
        )
        val candidateKey = PreviewPixels.of(
            session = "session-a",
            input = candidateSnapshot,
            spec = RenderSpec(1440),
            sourceOnly = false,
            candidateId = restoration.id,
            candidateRevision = 5L
        )

        // Exact persisted draft snapshot matches promoted candidate key.
        val exactPersisted = candidateSnapshot.copy(
            revision = input.revision.copy(id = "persisted-rev", restorationId = restoration.id, maskId = "m-persisted"),
            mask = MaskRow("m-persisted", input.geometry.id, "[]", """{"strokes":[1]}""")
        )
        assertEquals(
            PreviewPixels.of("session-a", exactPersisted, RenderSpec(1440), candidate = null),
            candidateKey.withoutCandidate()
        )

        // Different mask strokes, geometry transform, RenderSpec, or editor session must NOT match.
        val strokeMismatch = exactPersisted.copy(
            mask = MaskRow("m-persisted", input.geometry.id, "[]", """{"strokes":[1,2]}""")
        )
        assertNotEquals(
            PreviewPixels.of("session-a", strokeMismatch, RenderSpec(1440), candidate = null),
            candidateKey.withoutCandidate()
        )

        val geometryMismatch = exactPersisted.copy(
            geometry = exactPersisted.geometry.copy(transformJson = "rotated-90")
        )
        assertNotEquals(
            PreviewPixels.of("session-a", geometryMismatch, RenderSpec(1440), candidate = null),
            candidateKey.withoutCandidate()
        )

        assertNotEquals(
            PreviewPixels.of("session-b", exactPersisted, RenderSpec(1440), candidate = null),
            candidateKey.withoutCandidate()
        )
        assertNotEquals(
            PreviewPixels.of("session-a", exactPersisted, RenderSpec(null), candidate = null),
            candidateKey.withoutCandidate()
        )
    }
}
