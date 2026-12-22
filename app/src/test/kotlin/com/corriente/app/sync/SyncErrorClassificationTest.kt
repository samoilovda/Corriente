package com.corriente.app.sync

import com.corriente.data.sync.SyncFolderUnavailableException
import com.corriente.data.sync.SyncIntegrityException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** W10: «папка недоступна» — только ошибки доступа к папке, а не любые `require` внутри синхронизации. */
class SyncErrorClassificationTest {

    @Test
    fun `folder access problems are folder unavailable`() {
        assertEquals(SyncError.FolderUnavailable, classifySyncError(SyncFolderUnavailableException(IllegalArgumentException("bad uri"))))
        assertEquals(SyncError.FolderUnavailable, classifySyncError(SecurityException("no grant")))
        assertEquals(SyncError.FolderUnavailable, classifySyncError(java.io.FileNotFoundException("gone")))
    }

    @Test
    fun `engine checks are not reported as an unavailable folder`() {
        val e = classifySyncError(IllegalArgumentException("Txn x: EXPENSE cannot use a INCOME category"))
        assertTrue(e is SyncError.Other)
    }

    @Test
    fun `integrity failure keeps its own error`() {
        assertEquals(SyncError.Integrity(), classifySyncError(SyncIntegrityException(emptyList())))
    }

    @Test
    fun `integrity failure tells what exactly failed and survives storage`() {
        val problem = com.corriente.data.backup.BackupProblem.DuplicateKey(com.corriente.data.backup.BackupEntity.CATEGORY, "Кофе")
        val error = classifySyncError(SyncIntegrityException(listOf(problem)))
        assertTrue((error as SyncError.Integrity).details.contains("Кофе"))
        for (e in listOf(null, error, SyncError.Integrity(), SyncError.FolderUnavailable, SyncError.Other("x"))) assertEquals(e, decodeError(encodeError(e)))
        assertEquals(SyncError.Integrity(), decodeError("integrity")) // записано прежней версией
    }
}
