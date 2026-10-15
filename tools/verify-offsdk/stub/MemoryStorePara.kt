package com.example.clawcode.core.memory

import android.content.Context

/**
 * STUB para el arnés JVM. La implementación real está en
 * `app/src/main/java/com/example/clawcode/core/memory/RoomMemoryStore.kt` y no puede compilarse
 * aquí porque importa `androidx.room`, que no forma parte de las librerías de este harness.
 *
 * Devuelve una bóveda en memoria: es exactamente lo que `VerifyMemory.kt` necesita para probar la
 * lógica de hidratar y compactar. Lo que este stub **no** prueba, y no puede probar, es que Room
 * abra el fichero, que el esquema v2 sea válido o que los datos sobrevivan de verdad al reinicio;
 * eso corresponde al build de Gradle y a la ronda en el teléfono.
 */
fun memoryStorePara(context: Context): MemoryStore = InMemoryMemoryStore()
