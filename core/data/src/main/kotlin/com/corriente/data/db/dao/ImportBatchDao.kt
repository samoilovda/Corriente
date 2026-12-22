package com.corriente.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.corriente.data.db.entity.ImportBatchEntity

@Dao
interface ImportBatchDao {
    @Insert
    suspend fun insert(batch: ImportBatchEntity)

    @Query("SELECT * FROM import_batch ORDER BY imported_at DESC")
    suspend fun getAll(): List<ImportBatchEntity>

    @Query("DELETE FROM import_batch")
    suspend fun deleteAll()
}
