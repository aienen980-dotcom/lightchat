package com.lightchat.app.data.backup

class BackupBusyException : Exception("Finish active chat or restore work before restoring.")

/** A single restore fence for MERGE and OVERWRITE. Mark the epoch after the real storage
 * transaction has ended (also on uncertainty). Invalidate local one-shot permissions before
 * new writers are admitted, without holding the gate monitor across the transaction or callback. */
internal fun <T> RestoreAdmissionGate.restoreExclusively(
    invalidatePermission: () -> Unit,
    transaction: (invalidateOldScreens: () -> Unit) -> T,
): T {
    val writer = beginRestore() ?: throw BackupBusyException()
    var changedOrUncertain = false
    try {
        return transaction { changedOrUncertain = true }
    } finally {
        try {
            if (changedOrUncertain) invalidatePermission()
        } finally {
            endRestore(writer, mutated = changedOrUncertain)
        }
    }
}
