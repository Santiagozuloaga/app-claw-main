package com.example.clawcode.core.memory

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Una entrada de la bóveda. Antes sólo guardaba `key`, `value` y un timestamp, o sea que la tabla
 * **no podía representar** un `MemoryItem` real: se perdían `id`, `category`, `tokenCount` e
 * `isCompacted`, y al volver a leer habría que inventarlos. Ahora viajan todos.
 *
 * La clave primaria pasa de `key` a `id` porque dos entradas pueden compartir clave (el motor no
 * lo impide en `addMemory`); con `key` como PK la segunda escritura habría reemplazado a la
 * primera sin avisar.
 */
@Entity(tableName = "memory_table")
data class MemoryEntity(
    @PrimaryKey
    val id: String,
    val key: String,
    val category: String,
    val value: String,
    val tokenCount: Int,
    val isCompacted: Boolean,
    // `updatedAt` es la hora legible que muestra la UI ("15:45"); `orden` es lo que hace que el
    // orden de la bóveda sobreviva al reinicio, porque una hora de dos dígitos no ordena nada.
    val updatedAt: String,
    val orden: Long = System.currentTimeMillis()
)
