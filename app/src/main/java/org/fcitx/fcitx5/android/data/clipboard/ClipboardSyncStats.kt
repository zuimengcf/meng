/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.clipboard

/** A human-readable change row; [preview] never exposes sensitive clipboard text. */
data class ClipboardSyncChange(
    val syncId: String,
    val action: String,
    val preview: String,
    val isGroup: Boolean = false,
)

/**
 * Statistics for one sync round. Tombstones participate in matching and
 * deletion detection, but never in [added] or [totalAfter].
 */
data class ClipboardSyncStats(
    val added: Int,
    val mergedExisting: Int,
    val updated: Int,
    val deleted: Int,
    val totalAfter: Int,
    val addedDetails: List<ClipboardSyncChange> = emptyList(),
    val updatedDetails: List<ClipboardSyncChange> = emptyList(),
    val deletedDetails: List<ClipboardSyncChange> = emptyList(),
)
