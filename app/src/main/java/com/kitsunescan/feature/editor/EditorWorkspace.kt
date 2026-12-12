package com.kitsunescan.feature.editor

enum class EditorPanel { MAIN, GEOMETRY, ADJUST, FILTER, AI, HISTORY }

internal enum class WorkspaceMode { EDIT, GEOMETRY, ADJUST, FILTER, COMPARE, BRUSH, HISTORY }
internal enum class WorkspaceOverlay { HANDWRITING, PROCESSING }

internal sealed interface WorkspaceObject {
    data object Draft : WorkspaceObject
    data class Candidate(val id: String) : WorkspaceObject
}

/** The route owns presentation. The draft, candidate and temporary edits still belong to the editor session. */
@ConsistentCopyVisibility
internal data class EditorWorkspace private constructor(
    val mode: WorkspaceMode,
    val target: WorkspaceObject = WorkspaceObject.Draft,
    val overlay: WorkspaceOverlay? = null,
    val returnTo: EditorWorkspace? = null
) {
    fun openPanel(panel: EditorPanel): EditorWorkspace {
        if (mode == WorkspaceMode.BRUSH || overlay == WorkspaceOverlay.PROCESSING) return this
        if (target is WorkspaceObject.Candidate) return this
        return when (panel) {
            EditorPanel.MAIN -> main
            EditorPanel.AI -> main.copy(overlay = WorkspaceOverlay.HANDWRITING)
            EditorPanel.GEOMETRY -> EditorWorkspace(WorkspaceMode.GEOMETRY, returnTo = main)
            EditorPanel.ADJUST -> EditorWorkspace(WorkspaceMode.ADJUST, returnTo = main)
            EditorPanel.FILTER -> EditorWorkspace(WorkspaceMode.FILTER, returnTo = main)
            EditorPanel.HISTORY -> EditorWorkspace(WorkspaceMode.HISTORY, returnTo = main)
        }
    }

    fun startProcessing() = if (overlay == WorkspaceOverlay.HANDWRITING)
        copy(overlay = WorkspaceOverlay.PROCESSING, returnTo = this) else this

    fun showCandidate(id: String) = if (overlay != WorkspaceOverlay.PROCESSING || id.isBlank()) this else EditorWorkspace(
        WorkspaceMode.COMPARE,
        WorkspaceObject.Candidate(id)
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

    fun rejectCandidate(reprocess: Boolean): EditorWorkspace =
        if (mode != WorkspaceMode.COMPARE) this
        else if (reprocess) main.openPanel(EditorPanel.AI) else main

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
