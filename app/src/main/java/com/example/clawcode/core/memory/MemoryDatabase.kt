package com.example.clawcode.core.memory

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(entities = [MemoryEntity::class], version = 2, exportSchema = false)
abstract class MemoryDatabase : RoomDatabase() {
    abstract fun memoryDao(): MemoryDao

    companion object {
        @Volatile
        private var INSTANCE: MemoryDatabase? = null

        fun getDatabase(context: Context): MemoryDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    MemoryDatabase::class.java,
                    "claw_memory_db"
                )
                    // Por qué esta migración destructiva está justificada (y por qué deja de estarlo
                    // en el siguiente salto):
                    //  - La v1 cambió de forma (columnas nuevas y PK `key` -> `id`), y no había datos
                    //    que migrar porque NINGÚN build publicado abrió jamás `claw_memory_db`: en la
                    //    baseline (14d1494) `MemoryDatabase` sólo era referenciado por
                    //    `core/memory/MemoryManager.kt`, y `git grep -n MemoryManager 14d1494 -- app/src`
                    //    fuera de ese fichero da cero resultados, o sea que ni la bóveda ni la base
                    //    llegaban al usuario. Sin fichero v1 en ningún teléfono, "destructiva" no
                    //    puede destruir nada; sólo evita reventar si alguien la creó a mano.
                    //  - La v2 YA es otra situación: se verificó en dispositivo el 15-10 y el fichero
                    //    `claw_memory_db` existe con notas reales del usuario. Por tanto, al subir a
                    //    v3 hay que escribir una `Migration(2, 3)` (o `AutoMigration`) y QUITAR esta
                    //    línea; dejarla borraría la bóveda guardada.
                    .fallbackToDestructiveMigration()
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
