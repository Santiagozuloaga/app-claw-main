package org.json

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** Adaptador funcional de la superficie org.json usada por ManifestParser en el arnés off-SDK. */
class JSONObject(private val elemento: JsonObject) {
    constructor(json: String) : this(
        Json.parseToJsonElement(json) as? JsonObject
            ?: throw IllegalArgumentException("La raíz del manifiesto no es un objeto JSON.")
    )

    fun has(nombre: String): Boolean = elemento.containsKey(nombre)

    fun optString(nombre: String, defecto: String): String =
        elemento[nombre]?.jsonPrimitive?.contentOrNull ?: defecto

    fun optLong(nombre: String, defecto: Long): Long =
        elemento[nombre]?.jsonPrimitive?.content?.toLongOrNull() ?: defecto

    fun optInt(nombre: String, defecto: Int): Int =
        elemento[nombre]?.jsonPrimitive?.content?.toIntOrNull() ?: defecto

    fun getJSONArray(nombre: String): JSONArray =
        JSONArray(elemento[nombre] as? JsonArray ?: throw IllegalArgumentException("'$nombre' no es un array JSON."))
}

class JSONArray(private val elemento: JsonArray) {
    fun length(): Int = elemento.size

    fun getJSONObject(indice: Int): JSONObject =
        JSONObject(elemento[indice] as? JsonObject ?: throw IllegalArgumentException("El elemento $indice no es un objeto JSON."))
}
