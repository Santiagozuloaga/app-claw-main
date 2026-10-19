package com.example.clawcode.core.memory

import android.content.Context
import com.example.clawcode.data.model.MemoryItem
import kotlinx.coroutines.runBlocking

/**
 * Punto único por donde la capa de Android consigue la bóveda. Gradle compila esta versión (Room);
 * el arnés JVM no puede importar `androidx.room`, así que compila un stub con la misma firma en
 * `tools/verify-offsdk/stub/MemoryStorePara.kt`. Que existan las dos copias de la firma es
 * deliberado: obliga a que el cambio de adaptador se vea en el build real, no sólo en el arnés.
 */
fun memoryStorePara(context: Context): MemoryStore = RoomMemoryStore(context)

/**
 * Adaptador Room de [MemoryStore]. Bloquea la llamada (`runBlocking`) porque la interfaz es
 * sincrónica, igual que `PrefsChatHistoryStore`; por eso **el ViewModel la invoca siempre en
 * Dispatchers.IO**. Llamarla desde el hilo principal arriesga un ANR en el primer guardado.
 */
class RoomMemoryStore(context: Context) : MemoryStore {

    private val dao = MemoryDatabase.getDatabase(context).memoryDao()

    override fun load(): List<MemoryItem> = runBlocking {
        dao.allOrdenadas().map {
            MemoryItem(
                id = it.id,
                key = it.key,
                category = it.category,
                value = it.value,
                tokenCount = it.tokenCount,
                isCompacted = it.isCompacted,
                updatedAt = it.updatedAt
            )
        }
    }

    override fun saveAll(items: List<MemoryItem>) {
        runBlocking {
            dao.upsertAll(items.mapIndexed { indice, item ->
                MemoryEntity(
                    id = item.id,
                    key = item.key,
                    category = item.category,
                    value = item.value,
                    tokenCount = item.tokenCount,
                    isCompacted = item.isCompacted,
                    updatedAt = item.updatedAt,
                    // El índice conserva el orden tal y como lo ve la bóveda en pantalla; sin esto
                    // el orden dependería del reloj de la última escritura.
                    orden = indice.toLong()
                )
            })
            dao.borrarNoConservadas(items.map { it.id })
        }
    }
}
