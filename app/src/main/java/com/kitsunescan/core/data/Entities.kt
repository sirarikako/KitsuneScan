package com.kitsunescan.core.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** WRITING -> PREPARED -> READY; incomplete or damaged assets remain identifiable. */
@Entity(tableName = "assets")
data class AssetRow(
    @PrimaryKey val id: String,
    val kind: String,
    val state: String,
    val byteCount: Long? = null,
    val sha256: String? = null,
    val createdAt: Long,
    val error: String? = null
)

@Entity(tableName = "documents")
data class DocumentRow(
    @PrimaryKey val id: String,
    val name: String,
    val createdAt: Long,
    val modifiedAt: Long,
    val draft: Boolean = true
)

@Entity(tableName = "pages", foreignKeys = [
    ForeignKey(entity = DocumentRow::class, parentColumns = ["id"], childColumns = ["documentId"]),
    ForeignKey(entity = AssetRow::class, parentColumns = ["id"], childColumns = ["sourceAssetId"])
], indices = [Index(value = ["documentId", "position"], unique = true), Index("sourceAssetId")])
data class PageRow(
    @PrimaryKey val id: String, val documentId: String, val position: Int,
    val sourceAssetId: String, val pdfPageIndex: Int? = null
)

@Entity(tableName = "geometry", foreignKeys = [
    ForeignKey(entity = PageRow::class, parentColumns = ["id"], childColumns = ["pageId"])
], indices = [Index("pageId")])
data class GeometryRow(
    @PrimaryKey val id: String, val pageId: String, val width: Int, val height: Int,
    val transformJson: String,
    val physicalWidthMm: Double? = null, val physicalHeightMm: Double? = null,
    val physicalSource: String = "UNKNOWN", val physicalMappingJson: String? = null
)

@Entity(tableName = "restorations", foreignKeys = [
    ForeignKey(entity = GeometryRow::class, parentColumns = ["id"], childColumns = ["geometryId"]),
    ForeignKey(entity = AssetRow::class, parentColumns = ["id"], childColumns = ["outputAssetId"]),
    ForeignKey(entity = AssetRow::class, parentColumns = ["id"], childColumns = ["inputAssetId"]),
    ForeignKey(entity = AssetRow::class, parentColumns = ["id"], childColumns = ["binaryReferenceAssetId"]),
    ForeignKey(entity = AssetRow::class, parentColumns = ["id"], childColumns = ["rgbReferenceAssetId"])
], indices = [Index("geometryId"), Index("outputAssetId"), Index("inputAssetId"), Index("binaryReferenceAssetId"), Index("rgbReferenceAssetId")])
data class RestorationRow(
    @PrimaryKey val id: String, val geometryId: String,
    val inputAssetId: String, val outputAssetId: String,
    val modelId: String, val modelVersion: String, val modelSha256: String,
    val configJson: String, val actualBackend: String,
    val width: Int, val height: Int, val aligned: Boolean,
    val binaryReferenceAssetId: String? = null,
    val whiteBackground: Int? = null,
    val rgbReferenceAssetId: String? = null
)

@Entity(tableName = "masks", foreignKeys = [
    ForeignKey(entity = GeometryRow::class, parentColumns = ["id"], childColumns = ["geometryId"])
], indices = [Index("geometryId")])
data class MaskRow(
    @PrimaryKey val id: String, val geometryId: String, val regionsJson: String,
    val strokesJson: String? = null
)

@Entity(tableName = "adjustments", foreignKeys = [
    ForeignKey(entity = PageRow::class, parentColumns = ["id"], childColumns = ["pageId"])
], indices = [Index("pageId")])
data class AdjustmentRow(@PrimaryKey val id: String, val pageId: String, val parametersJson: String)

@Entity(tableName = "edit_revisions", foreignKeys = [
    ForeignKey(entity = PageRow::class, parentColumns = ["id"], childColumns = ["pageId"]),
    ForeignKey(entity = GeometryRow::class, parentColumns = ["id"], childColumns = ["geometryId"]),
    ForeignKey(entity = RestorationRow::class, parentColumns = ["id"], childColumns = ["restorationId"]),
    ForeignKey(entity = MaskRow::class, parentColumns = ["id"], childColumns = ["maskId"]),
    ForeignKey(entity = AdjustmentRow::class, parentColumns = ["id"], childColumns = ["adjustmentId"])
], indices = [Index("pageId"), Index("geometryId"), Index("restorationId"), Index("maskId"), Index("adjustmentId")])
data class EditRevisionRow(
    @PrimaryKey val id: String, val pageId: String, val geometryId: String,
    val restorationId: String? = null, val maskId: String? = null,
    val adjustmentId: String? = null, val createdAt: Long
)

@Entity(tableName = "page_heads", foreignKeys = [
    ForeignKey(entity = PageRow::class, parentColumns = ["id"], childColumns = ["pageId"]),
    ForeignKey(entity = EditRevisionRow::class, parentColumns = ["id"], childColumns = ["revisionId"])
], indices = [Index("revisionId")])
data class PageHeadRow(@PrimaryKey val pageId: String, val revisionId: String, val generation: Long = 0)

@Entity(tableName = "edit_drafts", foreignKeys = [
    ForeignKey(entity = PageRow::class, parentColumns = ["id"], childColumns = ["pageId"]),
    ForeignKey(entity = EditRevisionRow::class, parentColumns = ["id"], childColumns = ["baseRevisionId"]),
    ForeignKey(entity = EditRevisionRow::class, parentColumns = ["id"], childColumns = ["workingRevisionId"])
], indices = [Index("baseRevisionId"), Index("workingRevisionId")])
data class EditDraftRow(
    @PrimaryKey val pageId: String, val baseRevisionId: String,
    val baseGeneration: Long, val workingRevisionId: String, val token: String,
    val generation: Long, val updatedAt: Long
)

/** Durable link from an asset reservation to the document receiving its pages. */
@Entity(tableName = "pending_imports", foreignKeys = [
    ForeignKey(entity = AssetRow::class, parentColumns = ["id"], childColumns = ["assetId"]),
    ForeignKey(entity = DocumentRow::class, parentColumns = ["id"], childColumns = ["documentId"])
], indices = [Index("documentId")])
data class PendingImportRow(
    @PrimaryKey val assetId: String,
    val documentId: String,
    val dpi: Int,
    val createdAt: Long,
    val error: String? = null
)

/** Installed local AI model metadata; binary weights live as UUID files under models/. */
@Entity(
    tableName = "model_packages",
    indices = [Index(value = ["sha256", "tile"], unique = true)]
)
data class ModelPackageRow(
    @PrimaryKey val id: String,
    val displayName: String,
    val version: String,
    val sha256: String,
    val fileName: String,
    val byteCount: Long,
    val tile: Int,
    val format: String = "ONNX",
    val precision: String = "FP32",
    val source: String = "LOCAL_IMPORT",
    val licenseSummary: String = "USER_IMPORTED_UNVERIFIED",
    val supportsHtp: Boolean = true,
    val isDefault: Boolean = false,
    val installedAt: Long
)

object BatchJobStatus {
    const val QUEUED = "QUEUED"
    const val RUNNING = "RUNNING"
    const val PAUSED_INTERRUPTED = "PAUSED_INTERRUPTED"
    const val COMPLETED = "COMPLETED"
    const val PARTIAL_FAILED = "PARTIAL_FAILED"
    const val CANCELLED = "CANCELLED"
    const val FAILED = "FAILED"
}

object BatchItemStatus {
    const val PENDING = "PENDING"
    const val RUNNING = "RUNNING"
    const val COMPLETED = "COMPLETED"
    const val FAILED = "FAILED"
    const val SKIPPED_CONFLICT = "SKIPPED_CONFLICT"
    const val CANCELLED = "CANCELLED"
}

/** Durable multi-page batch restoration job freezing model identity and configuration at creation. */
@Entity(
    tableName = "processing_jobs",
    indices = [Index("documentId"), Index("status")]
)
data class ProcessingJobRow(
    @PrimaryKey val id: String,
    val documentId: String,
    val documentName: String,
    val modelId: String,
    val modelName: String,
    val modelVersion: String,
    val modelSha256: String,
    val backend: String,
    val serializedParameters: String,
    val status: String,
    val totalItems: Int,
    val completedItems: Int,
    val failedItems: Int,
    val createdAt: Long,
    val updatedAt: Long,
    val errorMessage: String? = null
)

/** Per-page durable batch item locking the committed head and geometry snapshot to prevent stale overwrites. */
@Entity(
    tableName = "processing_job_items",
    foreignKeys = [
        ForeignKey(
            entity = ProcessingJobRow::class,
            parentColumns = ["id"],
            childColumns = ["jobId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index("jobId"),
        Index("pageId"),
        Index(value = ["jobId", "position"], unique = true)
    ]
)
data class ProcessingJobItemRow(
    @PrimaryKey val id: String,
    val jobId: String,
    val pageId: String,
    val position: Int,
    val pageNumber: Int,
    val expectedHeadRevisionId: String,
    val expectedHeadGeneration: Long,
    val expectedGeometryId: String,
    val status: String,
    val outputRestorationId: String? = null,
    val actualBackend: String? = null,
    val errorMessage: String? = null,
    val updatedAt: Long
)
