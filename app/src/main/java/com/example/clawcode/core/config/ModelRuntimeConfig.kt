package com.example.clawcode.core.config

/**
 * Parámetros del turno GGUF que edita la pantalla Gestor de Modelos.
 *
 * Vive sólo en la sesión: lo mantiene [com.example.clawcode.core.repository.ModelRepository] en un
 * `StateFlow` y se pierde al morir el proceso. No se persiste a propósito —persistirlo sería
 * embellecer una capacidad que no existe: esta build no carga pesos GGUF en el proceso, así que
 * `temperature`, `topP`, `repeatPenalty`, `contextLength` y `powerSavingMode` no llegan a ningún
 * inferencer (el turno real se construye con `JarvisModfile` + `OllamaConfig`, que sí se persiste).
 *
 * Dos campos que antes estaban aquí se borraron porque nadie los escribía ni los leía:
 * `cpuThreads` (ningún hilo se configura a partir de él) y `useNpuGpuAccelerator` (la app no acelera
 * inferencia en NPU/GPU; `HardwareTelemetry.npuGpuAccelerator` ya lo declara). Un campo que nadie
 * lee es una capacidad declarada, no una opción.
 */
data class ModelRuntimeConfig(
    // Con este valor de fabrica la tarjeta "MODELO ACTIVO" y el badge "EN USO" se encendian en el
    // primer arranque sobre un modelo que no esta instalado ni se ejecuta en el proceso.
    val activeModelId: String = "",
    val activeModelName: String = "sin modelo activo (la app no ejecuta GGUF en su proceso)",
    val systemPrompt: String = "Eres CLAW, un asistente de Inteligencia Artificial autónomo totalmente independiente en Android.",
    val temperature: Float = 0.7f,
    val topP: Float = 0.9f,
    val repeatPenalty: Float = 1.1f,
    val contextLength: Int = 8192,
    val powerSavingMode: Boolean = false
)
