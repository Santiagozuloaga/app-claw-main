package com.example.clawcode.core.memory

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert

@Dao
interface MemoryDao {

    @Upsert
    suspend fun upsertAll(items: List<MemoryEntity>)

    @Query("SELECT * FROM memory_table ORDER BY orden ASC")
    suspend fun allOrdenadas(): List<MemoryEntity>

    // La bóveda se reemplaza entera en cada guardado, así que lo que ya no está en memoria tiene
    // que desaparecer de la tabla; sin esto, una entrada borrada en la app resucitaría al reiniciar.
    @Query("DELETE FROM memory_table WHERE id NOT IN (:conservadas)")
    suspend fun borrarNoConservadas(conservadas: List<String>)
}
