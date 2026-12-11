package com.kitsunescan.feature.editor

enum class EditorPanel { MAIN, GEOMETRY, ADJUST, FILTER, AI, REGION_RESTORE, HISTORY }

internal enum class WorkspaceMode { EDIT, GEOMETRY, ADJUST, FILTER, COMPARE, BRUSH, REGION_RESTORE, HISTORY }
internal enum class WorkspaceOverlay { HANDWRITING, PROCESSING }

internal sealed interface WorkspaceObject {
    data object Draft : WorkspaceObject
    data class Candidate(val id: String) : WorkspaceObject
}

/** The route owns presentation. The draft, candidate and temporary edits still belong to the editor session. */
internal data class EditorWorkspace private constructor(
    val mode: WorkspaceMode,
    val target: WorkspaceObject = WorkspaceObject.Draft,
    val overlay: WorkspaceOverlay? = null,
    val returnTo: EditorWorkspace? = null
) {
    val legacyPanel: EditorPanel
        get() = when (mode) {
            WorkspaceMode.EDIT -> if (overlay == WorkspaceOverlay.HANDWRITING ||
                (overlay == WorkspaceOverlay.PROCESSING && returnTo?.overlay == WorkspaceOverlay.HANDWRITING)
            ) EditorPanel.AI else EditorPanel.MAIN
            WorkspaceMode.GEOMETRY -> EditorPanel.GEOMETRY
            WorkspaceMode.ADJUST -> EditorPanel.ADJUST
            WorkspaceMode.FILTER -> EditorPanel.FILTER
            WorkspaceMode.COMPARE -> EditorPanel.AI
            WorkspaceMode.BRUSH -> checkNotNull(returnTo).legacyPanel
            WorkspaceMode.REGION_RESTORE -> EditorPanel.REGION_RESTORE
            WorkspaceMode.HISTORY -> EditorPanel.HISTORY
        }

    fun openPanel(panel: EditorPanel): EditorWorkspace {
        if (mode == WorkspaceMode.BRUSH || overlay == WorkspaceOverlay.PROCESSING) return this
        if (target is WorkspaceObject.Candidate) {
            return when {
                panel == EditorPanel.REGION_RESTORE && mode == WorkspaceMode.COMPARE ->
                    EditorWorkspace(WorkspaceMode.REGION_RESTORE, target, returnTo = this)
                panel == EditorPanel.AI && mode == WorkspaceMode.REGION_RESTORE -> checkNotNull(returnTo)
                else -> this
            }
        }
        return when (panel) {
            EditorPanel.MAIN -> main
            EditorPanel.AI -> main.copy(overlay = WorkspaceOverlay.HANDWRITING)
            EditorPanel.GEOMETRY -> EditorWorkspace(WorkspaceMode.GEOMETRY, returnTo = main)
            EditorPanel.ADJUST -> EditorWorkspace(WorkspaceMode.ADJUST, returnTo = main)
            EditorPanel.FILTER -> EditorWorkspace(WorkspaceMode.FILTER, returnTo = main)
            EditorPanel.HISTORY -> EditorWorkspace(WorkspaceMode.HISTORY, returnTo = main)
            EditorPanel.REGION_RESTORE -> EditorWorkspace(WorkspaceMode.REGION_RESTORE, returnTo = main)
        }
    }

    fun startProcessing() = copy(overlay = WorkspaceOverlay.PROCESSING, returnTo = this)

    fun showCandidate(id: String) = EditorWorkspace(
        WorkspaceMode.COMPARE,
        WorkspaceObject.Candidate(id),
        returnTo = finishProcessing()
    )

    fun finishProcessing(): EditorWorkspace =
        if (overlay == WorkspaceOverlay.PROCESSING) checkNotNull(returnTo) else this

    fun openBrush(): EditorWorkspace =
        if ((mode == WorkspaceMode.EDIT && overlay == null) || mode == WorkspaceMode.COMPARE) {
            EditorWorkspace(WorkspaceMode.BRUSH, target, returnTo = this)
        } else this

    fun closeBrush(applied: Boolean = false): EditorWorkspace {
        if (mode != WorkspaceMode.BRUSH) return this
        return if (applied && target == WorkspaceObject.Draft) main else checkNotNull(returnTo)
    }

    fun rejectCandidate(): EditorWorkspace =
        if (mode == WorkspaceMode.COMPARE) checkNotNull(returnTo) else this

    companion object {
        val main = EditorWorkspace(WorkspaceMode.EDIT)
    }
}

internal enum class EditorTransactionResult {
    UNCHANGED, COMMITTED, COMMIT_FAILED, COMMITTED_PREVIEW_FAILED;

    companion object {
        fun afterOperation(committed: Boolean, failed: Boolean) = when {
            committed && failed -> COMMITTED_PREVIEW_FAILED
            failed -> COMMIT_FAILED
            committed -> COMMITTED
            else -> UNCHANGED
        }
    }
}
