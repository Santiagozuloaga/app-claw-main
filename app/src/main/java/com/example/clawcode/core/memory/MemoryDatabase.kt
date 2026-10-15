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
                    // La v1 cambió de forma (nuevas columnas y PK distinta). No se escribe una
                    // migración porque no hay nada que migrar: `MemoryDatabase` no tenía ni una
                    // sola referencia fuera de este paquete, o sea que ninguna build abierta por el
                    // usuario creó jamás el fichero claw_memory_db. Si en algún dispositivo
                    // existiera una v1, se reconstruye vacía en vez de reventar al abrir.
                    .fallbackToDestructiveMigration()
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
