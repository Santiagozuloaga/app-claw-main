# Pruebas totales — 2026-10-15

## Resultados de la ronda del 16-10 (APK de 33.845.551 bytes, 08:45)

Instalado a las 09:10:18 con `install -r -t`, `RECORD_AUDIO` re-concedido y `reverse` rehecho. La
ventana de USB duró ~12 minutos y el teléfono volvió a caer del bus (a las ~09:22 ya no aparecía ni
en `adb devices` ni en el árbol USB de Windows), así que la ronda se cortó a medias.

**Verificado en pantalla:**

- **2.4** Dashboard honesto intacto: `CPU → sin medir`, `GPU/NPU → NINGUNO`, `Modelo → HTTP`,
  «Runtime HTTP externo (la app no trae pesos embebidos)».
- **El `isConnected=false` nuevo**: la cabecera ya no dice «Sistema CLAW en línea y listo», dice
  «Sin inferencia confirmada todavía: esta sesión no ha hablado con el runtime.» Eso es el arreglo
  del motor funcionando en una sesión limpia.
- **3.5 (el que quedó pendiente ayer)**: la nota compactada sobrevive a matar la app **y a una
  reinstalación por encima**. `resumen-memoria` / `CORE` / `COMPACTED (13:39:33)` / 43 tokens, con
  el texto del resumen intacto. La bóveda marcaba `Todo (1)` y 174 caracteres.
- **El rótulo de tokens corregido**, en los dos sitios: cabecera «'43 tokens' es ≈ caracteres ÷ 4
  (1 token ≈ 4 caracteres), no tokens medidos» y tarjeta «≈ 43 tokens (estimado: caracteres ÷ 4)».
- **4.1 selector de voz**: lista real del inventario del dispositivo — más de cuarenta voces con
  idioma, calidad y la marca «necesita red», y una opción «● Automática (la de mejor calidad)».
- Sin `FATAL` ni `AndroidRuntime` del proceso en `logcat` tras el arranque.

**NO verificado (cortado por la caída):** 2.1 y 2.2 (selector de proveedor visible, guardado y
persistente tras reinicio), 1.1 (turno de chat con el modelo), 5.1 (pantalla de permisos recortada),
5.2 (adjuntar archivo sin los permisos retirados), 5.3 (lanzar apps sin `QUERY_ALL_PACKAGES`), 6.1
(`/intent`), 8.x (widget), y 2.3 (proveedor inválido rechazado).

**Nota para la próxima ronda:** la ventana útil es de ~10-15 minutos desde que se conecta el cable.
Conviene tener la pantalla desbloqueada y el temporizador de apagado al máximo, y atacar primero
2.1/2.2 y 5.1/5.2/5.3, que son las que pueden revelar una regresión real.

Lista para recorrer la app de punta a punta en tu Vivo V2202. Cada punto dice qué hacer, qué
deberías ver, y **qué queda demostrado** si lo ves. Los marcados `[YA PROBADO]` se ejecutaron en
dispositivo el 15-10; los demás siguen NO VERIFICADOS.

## Preparación (sin esto el chat no responde)

`127.0.0.1` dentro del teléfono es el propio teléfono, así que la app no ve el Ollama de tu PC por
sí sola. Hace falta el cable y el túnel:

```
"C:\Users\Admin\platform-tools\platform-tools\adb.exe" install -r -t app/build/outputs/apk/debug/app-debug.apk
"C:\Users\Admin\platform-tools\platform-tools\adb.exe" reverse tcp:11434 tcp:11434
```

- Ollama del host tiene que estar levantado (`curl http://127.0.0.1:11434/api/tags` responde).
- El `reverse` **se cae cada vez que el teléfono se desconecta del USB**. Volver a lanzarlo.
- Prueba de que el túnel está vivo, desde el teléfono: Ajustes → Puente Ollama → debe listar modelos.

Sin cable no hay forma limpia de probar por Wi-Fi: `network_security_config.xml` solo permite HTTP
en claro a `localhost`, `127.0.0.1`, `[::1]` y `10.0.2.2`. Añadir la IP LAN del PC al listado es
posible, pero entonces el endpoint queda expuesto en tu red y exige cambiar `OLLAMA_HOST` y el
firewall. No lo hago por iniciativa propia.

## 1. Chat e inferencia

| # | Qué hacer | Qué deberías ver |
|---|---|---|
| 1.1 | Pregunta algo en Chat | Respuesta que se escribe token a token, en español, con negritas/listas renderizadas (no `**texto**` literal) |
| 1.2 | Mata el runtime (`adb reverse --remove-all`) y pregunta | Un aviso de que el runtime no responde, **no** una respuesta inventada `[YA PROBADO]` |
| 1.3 | Envía un mensaje vacío | No se crea burbuja ni turno |
| 1.4 | Dos mensajes seguidos rápido | Dos turnos ordenados, nunca `USER,USER,JARVIS,JARVIS` |

## 2. Runtime y proveedor (D2)

| # | Qué hacer | Qué deberías ver |
|---|---|---|
| 2.1 | Ajustes → Puente Ollama | La pantalla **se desplaza** y se ven el selector de proveedor, el campo de clave y «Guardar Parámetros del Runtime HTTP». Estaban recortados detrás de la barra de navegación en el APK anterior |
| 2.2 | Cambia el proveedor a `openai-compatible`, guarda, mata la app, reabre | Sigue en `openai-compatible` (NO VERIFICADO: es el punto que cerró el bug 2.1) |
| 2.3 | Escribe un proveedor inválido a mano y guarda | La consola dice `[NO GUARDADO]` y conserva el anterior |
| 2.4 | Dashboard | `GPU/NPU → NINGUNO`, `CPU → sin medir` hasta que se mida, `Modelo → HTTP`, «Runtime HTTP externo (la app no trae pesos embebidos)» `[YA PROBADO]` |

## 3. Memoria (D8) y compactador

| # | Qué hacer | Qué deberías ver |
|---|---|---|
| 3.1 | Memoria → `+` → clave y valor → Guardar | Aparece la ficha y sube el contador de caracteres `[YA PROBADO]` |
| 3.2 | `am force-stop com.example.clawcode`, reabrir, volver a Memoria | **La nota sigue ahí.** Eso es Room, no memoria volátil `[YA PROBADO]` |
| 3.3 | Con una sola nota, pulsa «Compactar con el runtime configurado» | Consola: `[NADA QUE HACER] … no se ha llamado a ningún modelo` `[YA PROBADO]` |
| 3.4 | Añade una segunda nota y compacta | `[HECHO] 2 entradas resumidas por 'ollama' en 1. Tokens: X -> Y (recalculados…)`, y la bóveda queda en una entrada `COMPACTED` `[YA PROBADO]` |
| 3.5 | Mata la app otra vez tras compactar | La entrada compactada sobrevive (NO VERIFICADO: la caída del USB cortó esta prueba) |

Aviso: con `qwen2.5:0.5b` el resumen salió **más largo** que el original (24 → 43 tokens). No es un
fallo del código —el rótulo lo recalcula en vez de multiplicar—, pero compactar con ese modelo no
ahorra nada.

## 4. Voz

| # | Qué hacer | Qué deberías ver |
|---|---|---|
| 4.1 | Ajustes → Personalidad y Voz | Lista de voces **reales** del dispositivo, con la elegida marcada |
| 4.2 | Dictado desde Chat | El micrófono transcribe. Requiere `RECORD_AUDIO` concedido (se concedió por adb para probar; se revoca con `adb shell pm revoke com.example.clawcode android.permission.RECORD_AUDIO`) |
| 4.3 | Dictado durante una llamada | No debe intentarlo: el micrófono es de la llamada |

## 5. Permisos (D6)

| # | Qué hacer | Qué deberías ver |
|---|---|---|
| 5.1 | Ajustes → Permisos | Solo Micrófono, Cámara, Notificaciones y Batería. Las filas de Ubicación, Contactos, Calendario, Multimedia, «Acceso a Todos los Archivos», «Sobre Otras Apps» y «Modificar Ajustes» ya no están: la app no llama a ninguna API que los necesite |
| 5.2 | Adjuntar una imagen en el chat | Sigue funcionando: entra por URI cedida, no por permiso de almacenamiento |
| 5.3 | Lanzar una app desde Acciones | Sigue funcionando: la visibilidad la da el bloque `<queries>`, no `QUERY_ALL_PACKAGES` |

## 6. Acciones sobre el teléfono

| # | Qué hacer | Qué deberías ver |
|---|---|---|
| 6.1 | `/intent open whatsapp` | Abre WhatsApp `[YA PROBADO]` |
| 6.2 | Pide algo que la app no puede hacer | Debe decir que no puede, no fingir que lo hizo |

## 7. Accesibilidad (D13, en curso)

Con TalkBack activado, o con un lector de estructura, cada botón debe decir qué es. Hoy el
`uiautomator dump` de la app devuelve nodos clicables **sin nombre**, y eso bloquea manejar el
teléfono «al revés». Es el frente que está cerrándose en esta misma sesión.

## 8. Widget

| # | Qué hacer | Qué deberías ver |
|---|---|---|
| 8.1 | Añadir el widget CLAW al launcher | Muestra el runtime y el modelo **leídos de la configuración**, no «ONLINE / Qwen 3.5 GGUF Local» |
| 8.2 | Cambiar el modelo en Ajustes | El widget se redibuja solo (esto es nuevo: antes solo se actualizaba cuando el launcher lo pedía) |

## 9. Conversaciones múltiples (D9, añadido el 16-10)

Nada de esto se ha visto aún en la pantalla: está verificado con 40 asserts en JVM contra un
runtime HTTP falso, y el build de Gradle compila. En el teléfono es NO VERIFICADO.

| # | Qué hacer | Qué deberías ver |
|---|---|---|
| 9.1 | Abrir el cajón | El bloque ya no dice «ÚLTIMOS MENSAJES ENVIADOS» sino **CONVERSACIONES (N)** con una fila por sesión |
| 9.2 | Conversación vieja con turnos antes del cambio | Aparece como **una** conversación titulada con tu primer mensaje; tus turnos siguen ahí (migración del hilo único) |
| 9.3 | «Nuevo Chat» | Sesión nueva vacía, y el contador del cajón sube. La fila muestra «sin turnos», no un modelo inventado |
| 9.4 | Preguntar algo en la sesión B y volver a A | A no contiene el mensaje de B, y el prompt que salió al runtime de A no trae el texto de B |
| 9.5 | Cambiar el modelo en Ajustes y abrir una sesión vieja | La sesión recupera **su** modelo (el rótulo de la fila dice `modelo: …`); el modelo de fábrica no pisa el guardado |
| 9.6 | Preguntar algo y matar la app (`am force-stop`) | Al reabrir, la conversación activa y sus turnos vuelven; el modelo de esa sesión también |
| 9.7 | Papelera de una fila | Desaparece del cajón **y** su historial del disco; si era la activa, se abre otra |
| 9.8 | Pedir una respuesta larga y, mientras se escribe, pulsar «Nuevo Chat» | No crea la sesión: sale el aviso y la consola explica `[BLOQUEADO] … hay inferencia en curso`. La respuesta no se pierde |

## 10. Proveedor SAGE (añadido el 16-10)

| # | Qué hacer | Qué deberías ver |
|---|---|---|
| 10.1 | Ajustes → Puente Ollama → selector | Tercer botón **SAGE**, y la fila de botones se puede desplazar en horizontal si no caben los tres |
| 10.2 | Elegir SAGE, poner `http://127.0.0.1:8000`, guardar | Aviso «Guardado: SAGE en … (conexión no comprobada)». La app no comprueba la conexión, así que no puede decir otra cosa |
| 10.3 | Con SAGE levantado en el PC y `adb reverse tcp:8000 tcp:8000`, preguntar algo | Responde el modelo de SAGE. El texto que ves es **una vez** el contenido completo: SAGE no hace stream |
| 10.4 | Con SAGE apagado, preguntar | Fallo legible «No se pudo alcanzar SAGE en …», nunca una respuesta de relleno |
| 10.5 | Pedir algo que lance una acción del SO y que falle (p. ej. OCR sin imagen) | La burbuja abre con **«Acción NO ejecutada en el dispositivo»** y el motivo medido, y debajo lo que dijo el modelo |

## 11. Gestor de almacenamiento y diseñador (añadido el 16-10)

| # | Qué hacer | Qué deberías ver |
|---|---|---|
| 11.1 | Abrir Gestor de Almacenamiento | Una línea «Midiendo las carpetas de la app…» y luego las cifras reales. El recorrido de carpetas ya no corre en el hilo de la interfaz |
| 11.2 | «Limpiar Caché» y «Eliminar» un modelo | La pantalla no se congela durante el borrado y el resumen se refresca solo al terminar |
| 11.3 | Ajustes → Diseñador de Agentes | El espacio libre y la ruta de modelos aparecen un instante después de abrir, no bloqueando el primer dibujo |

