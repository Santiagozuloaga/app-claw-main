package com.example.clawcode.core.memory

import com.example.clawcode.data.model.MemoryItem

/**
 * Persistencia de la bóveda de memoria.
 *
 * Existe como interfaz aparte (y sin importar Room aquí) por un motivo práctico y comprobable:
 * el arnés de verificación de este repo compila las fuentes reales con kotlinc fuera del SDK de
 * Android, y `androidx.room` no está entre sus librerías. Así la lógica —hidratar sin duplicar,
 * compactar llamando de verdad al proveedor, no tocar nada si el proveedor falla— se prueba en
 * JVM, y el adaptador de Room queda reducido a lo que sólo el build de Gradle puede validar.
 *
 * [load] y [saveAll] son sincronicas a propósito, igual que `ChatHistoryStore`. La
 * implementación de Room bloquea la llamada, así que **quien la invoca debe estar fuera del hilo
 * principal**; el ViewModel lo garantiza con `Dispatchers.IO`.
 */
interface MemoryStore {
    fun load(): List<MemoryItem>
    fun saveAll(items: List<MemoryItem>)
}

class InMemoryMemoryStore(initial: List<MemoryItem> = emptyList()) : MemoryStore {
    private var guardado: List<MemoryItem> = initial

    override fun load(): List<MemoryItem> = guardado

    override fun saveAll(items: List<MemoryItem>) {
        guardado = items
    }
}
