# Contradicciones detectadas y decisiones pendientes

**Fuente de intención:** `C:\Users\Admin\Downloads\google ai studio.txt` (12.998 líneas, 130 mensajes de usuario, 131 respuestas).
**Estado contra el que se cruza:** `claw-pr/repo` en `c7d3652`.
**Fecha:** 2026-10-13.

Cómo se lee cada cita:

- `L####` = número de línea del txt. Está comprobada leyendo el fichero, no de memoria.
- `archivo:linea` = fichero del repo actual.
- Cuando no pude determinar el autor de una línea, lo digo en vez de adjudicársela a nadie.
- Ninguna decisión de este documento está tomada todavía. Nada de lo que hay aquí cambia código por sí solo.

---

## Parte 1 — Tus propias reglas, contra el estado del código

### C1. Un solo modelo **vs** catálogo de tres opciones

- Regla, línea 1149 del txt: *"Dejemos solo con claw standard y que no haya más opciones"* (inmediatamente antes de la respuesta del turno 19, L1150).
- Regla contraria, en el manifiesto que pegaste antes del turno 47: L5352-5356 — *"Qwen 3B para teléfonos modestos. Qwen 7B para teléfonos potentes. Un modelo más pequeño para modo ahorro. Así el usuario no queda amarrado a una sola opción."*
- Código hoy: `ui/screens/ConfigModfileScreen.kt:331`, `:334`, `:337` siguen publicando los tres rótulos (CLAW Lite / CLAW Standard / CLAW Pro).
- **D1.** ¿Gana la regla de 1149 (un solo perfil, borro dos botones) o la de 5356 (perfiles por gama, y entonces añado hardware-detect)? Los dos a la vez es imposible; hoy el incumplido es 1149.

### C2. "Ninguna decisión debe depender exclusivamente de Ollama" **vs** el motor atado a Ollama

- Regla, L7239 (prompt del turno 72): *"Ninguna decisión debe depender exclusivamente de Ollama."* Reiterada en L7841 (prompt del turno 74): *"Nunca depender exclusivamente de Ollama."*
- El txt también afirma lo contrario como hecho consumado en L6436: *"La aplicación ya no depende de Ollama ni de un servidor externo... 100% On-Device"*. Eso es un cierre de turno del asistente, y es falso en código: el repo nunca cargó un modelo en el proceso.
- Código hoy: `core/…/ProveedorInferencia.kt` y `engine/OpenAiCompatibleClient.kt` existen, están escritos y verificados fuera del SDK (20 asserts contra un `/v1/chat/completions` falso, más prueba de no-vacuidad). Pero `ClawEngine` sigue dependiendo del tipo concreto `OllamaClient` y **no hay ninguna manera de elegir proveedor desde la interfaz**. El puerto está; la promesa de "independiente de Ollama" sigue siendo estructura sin consumo.
- **D2.** ¿Enlazo `ClawEngine` al puerto y añado selector de proveedor + guardado de API key? Es la única pieza de esta lista que puedo terminar sin pedirte nada y sin descargas.

### C3. "Nunca empaquetar modelos dentro del APK" **vs** "que el agente funcione al instalar el APK"

- Regla, L7262 (prompt del turno 72): *"Nunca empaquetar modelos dentro del APK."* Reforzada en el bloque del turno 47, L5418-5423: *"Si haces esto bien, no dependes de: Ollama en Android, tu PC, modelos empaquetados en la APK, ni de reconstruir todo cada vez."*
- Fuerza contraria dentro del propio transcript: L794 promete *"empaqueto el Modfile y el modelo Qwen 3.5 para que cuando instales el APK en tu móvil, el agente funcione de forma 100% autónoma y aislada"*, y L662/L697/L769 piden el motor "aislado dentro de la app". Ninguna de esas tres líneas es tuya: son respuestas del asistente. Pero ninguna se cerró, y el pedido de "modelo dentro de la app" reapareció varias veces sin decisión.
- Estado real del bloqueo (investigado el 2026-10-11 contra fuentes primarias, no deducido): `com.google.mediapipe:tasks-genai` está en mantenimiento y Google lo sustituye por LiteRT-LM, que pide Kotlin 2.4; y **todos los `.task`/`.litertlm` de Gemma devuelven 401 con licencia gated** (E2B 3,6 GB, E4B 4,9 GB, Gemma3-1B 555 MB), mientras que lo único descargable con un GET simple son SmolLM-135M (167 MB) y Qwen2.5-0.5B (547 MB). A eso se suma que el dispositivo de prueba es un Vivo, por debajo de la gama que la propia documentación de Google declara como objetivo.
- **D3.** Tres salidas y ninguna es gratis: (a) dejar el runtime fuera del teléfono (Ollama en PC por LAN, hoy verificado y funcionando; Ollama dentro de Termux, que no exige tocar código pero sí sideload y evitar que Android congele el proceso); (b) subir la barra de toolchain e incrustar LiteRT-LM con un modelo gated que **tú** tendrás que descargar y aceptar a mano; (c) incrustar llama.cpp con el GGUF abierto de 0,5 B y aceptar lo que un modelo de ese tamaño no puede hacer (ver Idea 4). Yo no elijo por ti: (b) es una decisión de licencia y (c) es una decisión de calidad de respuesta.

### C4. El Bus de Eventos como decisión fundacional **vs** cero consumidores

- Idea, en el prompt del turno 74 (L8075-8093): *"incorporaría desde la primera versión un Bus de Eventos... todos publicarían y escucharían eventos... puedes añadir nuevos plugins sin modificar el núcleo; quitar un plugin no rompe los demás"*. Cierra con: *"Ese es el tipo de decisión arquitectónica que cuesta poco tomar al principio"*.
- Código hoy: `core/EventBus.kt` está implementado y `engine/ClawEngine.kt` publica en él (líneas 132, 133, 263, 457). **Nadie se suscribe.** Busqué `EventBus.events`, `events.collect` y `AppEvent.` en las dos raíces del proyecto (`claw-pr/repo` y `app-claw-main`): cero oyentes.
- Consecuencia honesta: el desacoplamiento que esa decisión compraba no existe. Es una emisión al vacío con coste de corutina, y da apariencia de arquitectura sin comportamiento.
- **D4.** ¿Le conecto consumidores reales (Memoria, Tareas, Widget y el digest reaccionan al bus en lugar de ser llamados a mano) o elimino los cuatro `tryPublish` y seguimos con llamadas directas? Mantenerlo como está es la peor de las tres.

### C5. "Todos los módulos de la Fase 3 creados" **vs** cinco cáscaras de once líneas

- El transcript lo declara dos veces: L11719 *"He dejado el camino completamente estructurado e integrado en el código"* y L11786 *"He creado los esqueletos y paquetes para los módulos que faltaban, dejando el proyecto completamente alineado con tu visión de la Fase 3"*.
- Código hoy, medido con `wc -l`: `engine/sage/SageModule.kt` 11 líneas, `engine/automation/AutomationEngine.kt` 11, `engine/plugin/PluginManager.kt` 11, `engine/browser/BrowserModule.kt` 11, `engine/vision/VisionModule.kt` 11. Su contenido es una firma de método y un comentario de "lógica pendiente". Ninguno es referenciado desde fuera: buscar el nombre exacto devuelve únicamente su propia línea `class X {`.
- Nota de método, porque importa para todo lo demás: buscar `sage` a secas en el repo da falsos positivos — `message` contiene `sage`. Es la misma familia del bug del selector por subcadena `"Lite"`. Las ausencias aquí se comprueban por símbolo exacto, no por palabra.
- **D5.** ¿Cuál de los cinco se construye de verdad y cuáles se borran? Son el andamio exacto de "super agente asíncrono" (Idea 4): `SageModule` (planificación) y `AutomationEngine` (ejecución) son los dos candidatos; `PluginManager`, `BrowserModule` y `VisionModule` no tienen hoy ni qué enrutar.

### C6. Permisos declarados **vs** ningún código que los ejerza

El manifiesto declara hoy (verificado leyendo `app/src/main/AndroidManifest.xml`): `SCHEDULE_EXACT_ALARM`, `WAKE_LOCK`, `RECEIVE_BOOT_COMPLETED`, `SYSTEM_ALERT_WINDOW`, `MANAGE_EXTERNAL_STORAGE`, `WRITE_SETTINGS`.

Y el grep de uso real: `AlarmManager` → cero ficheros. Receptor de `BOOT_COMPLETED` → cero. `TYPE_APPLICATION_OVERLAY`/`WindowManager` → cero. `Settings.System` → solo `ui/screens/PermissionsScreen.kt` (la pantalla que muestra el permiso, no una que lo use).

Esto no es decoración inocente: es la misma clase de mentira que venimos arrancando tres rondas, pero hecha manifiesto. El sistema le dice a quien audite tu teléfono que CLAW programa alarmas exactas, se arranca con el dispositivo, despierta de la suspensión y dibuja sobre otras apps. Nada de eso ocurre.

Y hay un caso peor dentro del mismo lote, porque es el único que **no le hace falta a la app ni aunque lo usara**: `MANAGE_EXTERNAL_STORAGE` (acceso a *todos* los archivos del teléfono, el permiso de almacenamiento más invasivo de Android). La app escribe y lee en sus propios directorios — `getExternalFilesDir(null)` y `filesDir` en `core/storage/DiskSpaceManager.kt:31-37`, `File(filesDir, …)` en `ClawApplication.kt:42` — que **no lo necesitan**. Lo único que lo menciona es `ui/screens/PermissionsScreen.kt:60,79,317`, que lo lista, comprueba si está concedido y ofrece la pantalla de ajuste; o sea, la pantalla existe para enseñar un permiso que la lógica de la app no requiere.

- **D6.** Varias de tus ideas nuevas necesitan dos de estos permisos de verdad (alarma exacta y arranque para el digest; superposición para una burbuja de JARVIS). ¿Los convierto en uso real, o los retiro del manifiesto hasta que los use? `MANAGE_EXTERNAL_STORAGE` lo retire propongas lo que propongas: no depende de ninguna idea nueva, simplemente sobra.

### C7. "WhatsApp deja de ser la plataforma principal" **vs** la app sigue organizada alrededor de OpenClaw

- Bloque "Fase 3 — Aplicación Android" en L11154-11156: *"Aquí desaparece el bot de WhatsApp como plataforma principal. WhatsApp pasa a ser únicamente un entorno de pruebas."* Y en L11172: *"la meta ya no es que CLAW responda por WhatsApp; la meta es que la app Android pueda vivir por sí sola"*.
- Autoría ambigua y por eso la marco: el bloque anterior a L11172 puede ser tuyo o una transcripción del roadmap que devolvió el asistente; el txt no delimita mensajes con marcador de rol. Lo cito como "el transcript", no como "dijiste".
- Código hoy: la bandeja de WhatsApp quedó vacía y `OpenClaw_WhatsApp_Bridge` aparece etiquetado `[NO CONECTADO]` en `engine/ClawEngine.kt:1675` ("Ningún webhook de WhatsApp entra en esta build: la demo local no abre conexiones"); la pantalla `OpenClawOllamaScreen.kt` sigue viva en la navegación y su historial se anuncia como "mensajes simulados, ninguno recibido de WhatsApp" (`:406`). Es decir: ya no finge, pero sigue ocupando el centro.
- **D7.** ¿OpenClaw queda como pantalla de pruebas con ese rótulo (estado actual, honesto) o la saco de la navegación y dejo la app viviendo sola, que era el objetivo de esa fase?

### C8. "La app recuerda" **vs** una base de datos Room escrita, compilada y jamás abierta

- Promesa, L11702 (txt): *"Módulo 3 y 5 (Conversación y Memoria): Crear la base de datos local (Room) para guardar el historial de chats, prompts de sistema y preferencias del usuario, independientemente del modelo que esté activo."*
- Código hoy: el stack Room **existe y se compila en cada build** — `core/memory/MemoryDatabase.kt:8` (`@Database(entities = [MemoryEntity::class], version = 1)`), `:18` (`Room.databaseBuilder(...)`), `core/memory/MemoryDao.kt:9`, `core/memory/MemoryEntity.kt:6` (`@Entity(tableName = "memory_table")`) — y en `app/build.gradle.kts:64-66` están `room.runtime`, `room.ktx` y el `ksp(libs.room.compiler)`.
- **Grep por `MemoryDatabase` y `MemoryDao` fuera de su propio paquete: cero referencias.** Nadie abre esa base de datos, nunca.
- Y lo que sí pasa con la memoria: `engine/ClawEngine.kt:35` → `private val _memories = MutableStateFlow<List<MemoryItem>>(initialMemories())`. Es una lista en RAM. El chat sí persiste (`chatStore?.save(...)` en `ClawEngine.kt:82-83` con `PrefsChatHistoryStore`) y la configuración de runtime también (`configStore.save(...)` en `:628`, `:685`, `:1075`). La memoria del agente, no.
- Consecuencia directa sobre tu Idea 2: **"que recuerde lo que hablasteis ayer" no es verificable hoy, porque al matar el proceso se van todas las entradas.** No es un bug de rendimiento: es que la capa de persistencia que el proyecto ya pagó (dependencia + KSP + 3 ficheros + tiempo de build) está desconectada.
- **D8.** ¿Enlazo `MemoryScreen`/`_memories` al stack Room que ya está escrito (con migración y un test de "sobrevive al reinicio"), o borro Room y hago la persistencia en el mismo mecanismo que ya usa el chat? Las dos son honestas; mantener las dos es lo que no lo es.

### C9. "+ Nuevo Chat" **vs** la app tiene un solo hilo

- Promesa, L10187 y L10219 (txt, tras tu pedido de L10168): *"Botón '+ Nuevo Chat': Permite iniciar una sesión de conversación limpia con un solo toque (estilo Gemini / Claude)"* y *"Historial de Conversaciones: Lista de chats recientes para cambiar rápidamente"*.
- Tu pedido original, L10168 (txt, mensaje textual, no interpretado): *"no agregala como una sexta screen me gustaria que la app se pareciera en el sentido organizacional a la app de gemini o claude **lo que tenemos esta bien y no se va a cambiar** pero por ejemplo un apartado de los chats si no tenemos"*.
- Código hoy: el botón existe (`MainActivity.kt:198-213`) y su `onClick` es `navigateTo(NavigationTab.JARVIS_AGENT)` (`:200`). **No crea ninguna sesión ni limpia nada: navega.** El bloque de al lado ya se corrigió para no fingir: `MainActivity.kt:217-233` muestra "ÚLTIMOS MENSAJES ENVIADOS" derivados del único hilo real, con el comentario que explica que antes había 4 títulos inventados.
- Y la capa que haría falta para cumplir L10219 está escrita y aislada: `core/conversation/ConversationManager.kt` y `core/personality/PersonalityManager.kt` **solo se referencian el uno al otro**. Grep fuera de `core/conversation` y `core/personality`: cero. Es la isla de la conversación multi-hilo que nunca se conectó al motor.
- **D9.** O convierto el botón en sesión nueva real (necesita el store por-conversación, que es Room o prefs con clave por id) o quito el botón. Y cuenta tu propia cláusula de L10168: la organización "no se va a cambiar", así que **D10 (rediseñar navegación) queda bloqueada por esta línea tuya**, y te lo hago notar en vez de proponerlo otra vez.

### C10. "No rediseñar la aplicación, solo mejorar" **vs** dos pedidos de reorganización

- Regla, L7313-7315 (prompt del turno 72): *"Mantener la identidad visual actual. No rediseñar completamente la aplicación. Solo mejorar."* Reforzada por ti mismo en L10168: *"lo que tenemos esta bien y no se va a cambiar"*.
- Pedidos que la empujan: L7322/L7325 (mismo párrafo duplicado en el mismo mensaje) pidiendo consolidar "the currently overloaded settings from the 5 existing screens" en un Drawer/tabbed + dashboard unificado; L10168 pidiendo parecido organizacional con Gemini/Claude.
- Estado hoy: la premisa del pedido ya ni siquiera es cierta — son 18 ficheros en `ui/screens/` y 8 pestañas en `MainActivity.kt:31-43`. El buscador de ajustes vive dentro de `ConfigModfileScreen.kt:180-186`.
- **D10.** Reenviar el mismo párrafo dos veces en un mensaje indica que lo que se devolvió no lo cubrió; pero tu cláusula de L10168 dice que la organización no se toca. **Recomendación explícita: cerrarla como "no se hace"** y tratar la densidad de pantallas como deuda declarada, que es lo que ambas reglas juntas permiten.

---

## Parte 2 — Las cuatro ideas nuevas, aterrizadas

No son vagas: cada una se puede descomponer en permisos, clases y una decisión. Esto es esa descomposición, con lo que ya existe y lo que no.

### Idea 1 — "Que recién me despierte, a cierta hora, haya un reporte de notificaciones"

Tres piezas, y solo una es delicada.

**a) Leer la bandeja.** Hoy es imposible: no hay `NotificationListenerService` ni `android.permission.BIND_NOTIFICATION_LISTENER_SERVICE` en el manifiesto (verificado). No existe alternativa dentro de las reglas de Android: una app normal no ve ni una sola notificación de otras apps sin ese servicio. Su coste es real y es tuyo, no mío: solo se concede a mano (Ajustes → Notificaciones → Acceso a apps / Acceso a notificaciones), Android lo advierte, y una vez concedido CLAW ve el contenido completo de todo lo que entra ahí — incluidos chats y códigos de un solo uso. Por eso, si lo construimos, mis reglas por defecto serían: no registrar notificaciones de la propia CLAW, ventana temporal corta y acotada (p. ej. las últimas 8 horas), borrado automático tras el resumen, y una lista de apps excluidas que controles tú. El sistema marca ciertas notificaciones como de gestor de contraseñas; esas las excluiría por defecto, y verificaría el mecanismo exacto contra la API del nivel de SDK que usamos antes de escribirlo, en vez de dar por hecho que existe.

**b) Dispararlo a una hora.** `SCHEDULE_EXACT_ALARM`, `RECEIVE_BOOT_COMPLETED` y `WAKE_LOCK` ya están declarados y nadie los usa (C6), así que la base legal del manifiesto está: falta el código. Room sí está en dependencias; WorkManager **no** está. Dos caminos: `AlarmManager.setExactAndAllowWhileIdle` + re-registro en el arranque (exacto, frágil: Funtouch/Origin mata procesos en segundo plano, es el mismo problema que ya tuvimos con Termux), o añadir WorkManager (robusto, pero la ventana de disparo no es al minuto). Con Android 13+ además hay que pedir aprobación explícita para la alarma exacta.

**c) Resumirlo.** Aquí no hay ninguna dificultad que justifique esperar al runtime en el teléfono: un puñado de notificaciones son decenas de líneas de texto. El puerto `ProveedorInferencia` ya verificado (C2) lo sirve igual contra Ollama en tu PC que contra cualquier endpoint compatible. Y si no hay runtime accesible, el informe sale en texto plano, agrupado por app y por hora, **sin inventar nada**. Es decir: es la pieza con mejor relación esfuerzo/resultado de todo lo que has pedido, porque no depende de la decisión de licencia (D3) ni de una descarga de gigabytes.

**Lo que necesito de ti (D11):** la decisión de privacidad de (a) y la hora/ventana. Todo lo demás lo puedo escribir y verificar yo.

### Idea 2 — "No solo un chatbot convencional, sino mi dupla; charlar con él"

Traducido a cosas medibles, porque sin traducción esto no se construye:

| Lo que pide "dupla" | Estado hoy |
|---|---|
| Que **él** inicie | No existe. La app solo responde. El digest de la Idea 1 sería la primera excepción real. |
| Que recuerde lo que hablasteis ayer | **Hoy no ocurre.** La memoria vive solo en RAM (`ClawEngine.kt:35`); el stack Room que debería guardarla está escrito, compila con KSP en cada build y nadie lo abre (C8 → D8). El chat y la configuración de runtime sí persisten; la memoria no. |
| Que tenga criterio y lo exprese | El modfile llega al modelo, sí; pero hoy "personalidad" es texto de system prompt, no comportamiento observable. |
| Que avise cuando algo no puede hacerlo | Esto sí está construido y verificado (es lo que se hizo en las tres rondas de honestidad). |

Lo que **no** voy a prometerte: que un modelo de 0,5 B mantenga una conversación con criterio propio dentro del teléfono. Ya lo vimos ahí: se inventó una identidad ("SW1"). Con el modelo grande de tu PC por LAN, el tono de "dupla" sí sale; con lo que cabe en el Vivo, no.

**Propuesta concreta y cerrada (D12):** definir *tres* comportamientos de dupla y comprometernos con esos tres. Sugerencia: (1) informe al despertar, (2) traer mañana algo que dijiste ayer sin que lo pregunte, (3) decir "no puedo y por qué" en voz alta en lugar de rellenar. El punto 2 **depende de D8**: sin memoria persistida, "ayer" no existe para la app. Si la lista queda abierta, la Idea 2 no es una feature: es un deseo, y es exactamente el tipo de cosa que el txt llevaba meses declarando hecha.

### Idea 3 — "Que maneje mi celular al derecho y al revés"

**Al derecho (esto ya es de verdad):** lanzar apps con presets reales, abrir composición de calendario (`engine/MobileActionEngine.kt:538-541`, `CalendarContract.Events`), linterna por `CameraManager` comprobando `FLASH_INFO_AVAILABLE` y declarando el fallo si el sistema lo rechaza (`MobileActionEngine.kt:608-625`), intents de ajustes y aperturas de Google. Verificado fuera del SDK; queda pendiente el round en el teléfono (tarea #40).

**Al revés (leer el estado del teléfono y actuar dentro de otras apps):** necesita `AccessibilityService`, y no está declarada ni implementada (grep: cero coincidencias). Sin ella no hay forma de saber qué hay en la pantalla de otra app ni de pulsar ahí. Esto es una barrera del sistema operativo, no de presupuesto ni de esfuerzo: no existe un truco que la evite.

Su coste, dicho sin suavizar: quien tiene Accessibilidad ve **todo** lo que aparece en pantalla (contraseñas, chats, OTP), hay que concederlo a mano, Android vuelve a advertirlo, la distribución por Play revisa ese permiso de forma restrictiva (si algún día publicas la app, esto hay que validarlo contra la política vigente, no asumirlo), y las acciones globales están limitadas según versión. Súmalo a que la app ya pide micrófono, cámara, almacenamiento completo y la lista de paquetes instalados. Es el salto de privacidad más grande que esta app puede dar.

**Lo que queda en medio, sin ese permiso:** brillo y volumen con `WRITE_SETTINGS` (declarado; requiere que apruebes una pantalla de ajuste). Pero lo que vive en `Settings.Secure` —modo avión, GPS, ahorro de batería— exige `WRITE_SECURE_SETTINGS`, y eso **una app normal no puede obtenerlo por declaración**: solo `adb pm grant` con el teléfono conectado o una app de sistema/root. Así que "apaga el WiFi" por voz tiene dos rutas reales y ninguna elegante: (i) lo haces una vez por adb y CLAW conserva el permiso hasta que desinstales, o (ii) se queda fuera.

**Decisión que te toca (D13):** ¿concedes Accessibilidad a CLAW asumiendo lo que eso significa, o el "al revés" se queda en intents + `WRITE_SETTINGS` + lo grantenable por adb? Es la única forma honesta de contestar "¿puede manejar mi celular?" sin mentir.

### Idea 4 — "Un casi super agente asíncrono, porque super IA aún no existe"

La parte **asíncrona** es ingeniería y sí es alcanzable: el bucle ya existe y está conectado a inferencia real. El andamio de planificación son los cinco módulos vacíos de C5.

La parte **super** depende del modelo, y ahí está el límite que no se salta con delegación: un modelo de 0,5 B no planifica pasos encadenados de forma fiable, y un orquestador que deja que el modelo decida los pasos sin comprobarlos *es el mecanismo que fabricó las respuestas falsas que llevamos tres rondas limpiando*. Un agente asíncrono sin frenos no es más listo: es una máquina de mentir más rápido y con más superficie.

Por eso "casi super agente" solo es construible con tres invariantes (D14), y son negociables solo en su umbral, no en su existencia:

1. **Lista cerrada de herramientas.** El modelo solo puede elegir entre las que realmente existen y están verificadas. Nada de "inventé una integración".
2. **Cada paso se comprueba por código.** Ejecuto, mido, y si no lo medí digo "sin medir" (así quedó `/diag error` y las métricas de tareas).
3. **Tope de pasos, tiempo y presupuesto**, visible en la consola, con parada y motivo.

Con esas tres, un agente que encadene 4-6 acciones reales en tu teléfono es cuestión de semanas, y encaja con tu horizonte de enero. Sin ellas, no lo entrego, porque el resultado sería una app que te miente de forma autónoma — y eso ya lo tuvimos, con otro nombre.

---

## Parte 3 — Tabla de decisiones

| # | Decisión | Depende de | Coste para mí | Bloqueante |
|---|---|---|---|---|
| D1 | Un solo perfil de modfile (cumplir L1149) o catálogo por gama (cumplir L5356) | — | Minuto | No |
| D2 | Enlazar `ClawEngine` a `ProveedorInferencia`, selector de proveedor y API key persistida | — | Horas, ya verificado el puerto | No |
| D3 | Runtime: fuera del teléfono / LiteRT-LM gated / llama.cpp con 0,5 B | Licencia y tu tolerancia de calidad | Días + GB | **Sí** |
| D4 | Dar consumidores al Bus o borrar los cuatro `tryPublish` | — | Horas | No |
| D5 | Construir `SageModule`/`AutomationEngine` y borrar los otros tres | D3 (el planificador necesita cerebro) | Días | No |
| D6 | Convertir permisos declarados en uso real o retirarlos del manifiesto | Idea 1 | Horas | No |
| D7 | OpenClaw como pantalla de pruebas o fuera de la navegación | — | Minutos | No |
| D8 | Conectar la memoria al stack Room ya escrito, o borrar Room y persistirla donde el chat | — | Horas + test de reinicio | No |
| D9 | Convertir "+ Nuevo Chat" en sesión real, o quitar el botón | D8 (necesita store por conversación) | Días | No |
| D10 | Navegación: cerrarla como "no se hace" (así lo pide L10168) | — | — | No |
| D11 | Permiso de Acceso a notificaciones + hora/ventana/apps excluidas | Tú, a mano | Días — la pieza con mejor ratio | **Sí (tu concesión)** |
| D12 | Tres comportamientos de "dupla", cerrados y escritos | — | Diseño contigo | No |
| D13 | Accessibilidad (o su sustituto parcial) para el "al revés" | Tu aceptación del riesgo | Semanas | **Sí** |
| D14 | Tres invariantes del agente asíncrono como requisito, no como opción | D3 para el "super" | — | No |
| D15 | Los botones Lite/Standard/Pro **solo rotulan el modfile** (`ConfigModfileScreen.kt:330-337` pasa idéntico prompt/temperatura/topP; el texto de `:340-346` ya lo declara). ¿Diferenciarlos de verdad o dejar uno? | — | Minutos | No |
| D16 | Compactador de memoria real: llamar al proveedor para resumir memorias viejas en vez de declarar `[NO EJECUTADA]` (`ClawEngine.kt:1286-1297`) | D2 y D8 | Horas | No |

**Si no respondes alguna:** no asumo. D3, D11 y D13 quedan paradas porque exigen algo que solo tú puedes dar (decisión de licencia, concesión manual en Ajustes, aceptación de riesgo). D1, D4, D7, D9 y D10 las dejo como están y **declaradas** en esta lista, no silenciosas. D2, D5, D6, D8, D12 y D14 no dependen de ti y las puedo ejecutar yo en cuanto digas "adelante" con cuáles.

---

## Parte 4 — Tu horizonte (enero 2027) y la logística de agentes

Esto no estaba en las cuatro ideas y lo dijiste en otros turnos. Lo dejo aquí porque es la única parte del plan que depende de **cuándo estás tú delante del teléfono**, y eso no se puede repartir a un agente.

### Lo que dijiste, en tus términos

- Que para **enero** quieres "un jarvis, o lo más cercano".
- Que yo trabajo **en segundo plano** mientras haces otras cosas, y que cuando yo diga "hacemos pruebas" tú estás **4, 8 o 10 horas** delante del computador, "pendiente full full".
- Que **no tengo que hacer todo yo**: existen `opencode`, `autoclaw`, `abacus` y más agentes, y que en este proyecto **los agentes siempre atacan lo hecho para verificarlo** — esa es la logística que ya funciona en CLAW.

### Lo que eso significa en calendario, sin adornos

La fecha no la marca la cantidad de trabajo: la marcan **tres decisiones tuyas** (D3, D11, D13) y las ventanas en que el Vivo está conectado. Nada de lo que requiere dispositivo se puede verificar en tu ausencia, y en este proyecto "no verificado en el dispositivo" no cuenta como hecho — es justamente el patrón que el txt llevaba meses repitiendo.

| Ventana | Qué se avanza | Requiere tú |
|---|---|---|
| Ahora, sin ti delante | D2 (puerto + selector de proveedor), D8 (memoria persistente), D6 (limpiar manifiesto), D4 (consumidores del Bus), D5 (construir 2 de los 5 módulos y borrar 3) | No |
| Tu ventana de pruebas #1 | Tarea #40: voz continua, avatar, widget, `/intent open`, y que la memoria sobreviva a matar la app | Teléfono conectado |
| Tras D11 | Digest matutino completo: listener + alarma + resumen + notificación | Concesión tuya + ventana de prueba |
| Tras D13 | "Al revés": leer pantalla y actuar en otras apps | Concesión tuya + muchas pruebas |
| Tras D3 | Motor en el teléfono (o confirmación definitiva de que el runtime vive fuera) | Tu decisión de licencia/calidad |

Con eso, **enero es alcanzable para "un asistente que habla, recuerda, actúa sobre el teléfono y te avisa al despertar"** — que es tu "o lo más cercano". No es alcanzable para "autónomo de verdad sin supervisión", y la razón no es el tiempo ni los agentes: es D3 y el tamaño del modelo (Idea 4).

### Reparto entre agentes, para que no se pisen

`opencode` / `autoclaw` / `abacus` atacando lo hecho es el mecanismo que hay que conservar, pero con propiedad de ficheros **disjunta**, porque dos agentes escribiendo en el mismo árbol se destruyen el trabajo el uno al otro y eso no sale en un `git status` limpio:

- **Núcleo (`engine/`, `core/`)**: un solo dueño por tanda. Los demás solo leen.
- **Atacante**: recibe el arnés y la orden de **romperlo**, no de reescribirlo. Su entrega son asserts que fallan, no ficheros nuevos.
- **Nadie toca** `AppConnectorManager.kt` (los tokens placeholder) ni el manifiesto sin que lo pida D6/D11/D13.
- **Regla de cierre del turno:** lo que no pasó por el arnés o por el teléfono se reporta como `sin verificar`, con nombre y motivo.

Las cuatro reglas de este proyecto que viajan con cada agente: no inventar dependencias; no simular una capacidad que falta (declararla); no rediseñar la UI de paso; y no afirmar "funciona" sin la evidencia del comando que se ejecutó.

---

## Parte 5 — Lo que esto **no** es

- No es un plan: es el inventario de puntos donde el proyecto dice una cosa y hace otra, y donde tus pedidos se contradicen entre sí.
- No hay aquí ninguna capacidad que yo haya dado por hecha: cada afirmación de "existe" tiene `archivo:linea` y cada "no existe" tiene el grep que lo buscó por símbolo exacto **en todas las raíces del proyecto** (`claw-pr/repo`, `app-claw-main`, `_verify`), no en una sola.
- Dos de las diez contradicciones de la Parte 1 (C8 y C9) no estaban en el inventario inicial: aparecieron *mientras verificaba las otras ocho* en el código. Es la razón por la que este documento se cruzó contra el repo y no solo contra el txt.
- El patrón que explica la mayor parte de la lista está en el propio txt, y es medible: **la reiteración de un pedido predice su incumplimiento mejor que cualquier rótulo del repo.** La voz continua aparece seis veces (L9894-10225) prometida — y llegó a declarar dos veces (L10125, L10163, L10204) que había añadido `FOREGROUND_SERVICE_MICROPHONE` cuando no estaba en el manifiesto; ese permiso y el servicio real de escucha existen ahora, desde `1f55a30`. El párrafo de "centralizar Ajustes" aparece dos veces en el mismo mensaje. Ese es el radar que hay que mantener encendido, no los resúmenes de estado.

---

## Parte 6 — Respuestas registradas (2026-10-14)

Contestadas por ti en un mensaje. Lo que sigue es el acta; donde tú delegaste, la decisión es mía y queda dicha cuál es y por qué.

| # | Qué decidiste | Qué hago |
|---|---|---|
| D2 | **sí** | Enlazo `ClawEngine` a `ProveedorInferencia`, añado selector de proveedor y guardo la API key. Verificable fuera del SDK. |
| D4 | **sí** — "pues es para mí, no está pensada para el público" | Conecto consumidores reales al Bus (Memoria, Tareas, Widget y el digest reaccionan a eventos). Tu nota es el criterio: sin audiencia externa, el coste de privacidad se evalúa contra tu uso, no contra una política de tienda. |
| D5 | **delegada** — "haz lo mejor para el proyecto, estoy confundido" | **Decido yo:** construyo `SageModule` (planificador) y `AutomationEngine` (ejecutor), y **borro** `PluginManager`, `BrowserModule` y `VisionModule`. Motivo verificado: los tres no tienen nada que enrutar — la cámara real vive en `engine/CameraModule.kt` (invocada desde `MobileActionEngine.kt:630`) y el OCR declarado como ausente en `engine/file/OcrProcessor.kt:38-43`. Ninguno de los tres es referenciado desde fuera de su paquete. |
| D6 | **sí, a uso real**, y sobre `MANAGE_EXTERNAL_STORAGE`: "si no se limita bien es un riesgo, habría que pensarlo bien" | Alarmas/arranque/superposición pasan a usarse de verdad con el digest. Y sobre el almacenamiento: **mi recomendación es quitarlo, no limitarlo.** La app ya escribe solo en `getExternalFilesDir(null)` y `filesDir` (`core/storage/DiskSpaceManager.kt:31-37`, `ClawApplication.kt:42`), que no lo necesitan; y para abrir un archivo tuyo basta SAF (`ACTION_OPEN_DOCUMENT`) o `READ_MEDIA_IMAGES`, que son permisos estrictamente menores. `MANAGE_EXTERNAL_STORAGE` da lectura y escritura sobre **todo** el almacenamiento compartido del teléfono, y no existe forma de "limitarlo bien" desde dentro de la app: el permiso es global por diseño. Quitarlo no te quita ninguna capacidad real. |
| D7 | **dejarla sola** | OpenClaw/WhatsApp sale de la navegación. Sigue siendo un frente aparte (tu bot), pero la app Android ya no se organiza alrededor de él. |
| D8 | **preguntaste cuál sale más rentable** | **Room gana, y no es cerrado:** la dependencia, el `ksp(room.compiler)` y las tres clases ya existen y se compilan; con prefs habría que escribir de cero lo que Room ya te da (consultas por relevancia/tokens, y sobre todo lo que pides en D16 abajo). El coste real es el cableado + un test de "sobrevive a matar la app". Lo hago con Room. |
| D9 | **sí, varias sesiones con el modelo seleccionado** — "no sabes cómo reaccione a una larga y sin fin" | Sesiones reales: store por `conversationId`, cada sesión con su modelo, y el histórico de una sesión no se envía íntegro si excede el contexto. Tu preocupación es la correcta y es medible: un hilo único que crece sin fin termina o truncando en silencio o pagando latencia. |
| D10 | **la cláusula de L10168 era para Google AI Studio, no para mí** | Desbloqueada: puedo reorganizar navegación, con la condición de que no sea rediseño decorativo — solo lo que sirva a sesiones (D9) y al digest (D11). |
| D11 | pendiente de tu concesión | Sigo necesitando que concedas "Acceso a notificaciones" en el teléfono cuando lo construya. |
| D13 | **sí** | Accessibilidad entra en el plan, con su advertencia por escrito y el aviso de que hay que concederla a mano. |

### Dos cosas que preguntaste y que no estaban respondidas

**"¿Dónde están?" (la lista cerrada de herramientas de la invariante 1 de la Idea 4):** están en `engine/MobileActionEngine.kt:219-440`, y son **14**: `open_any_installed_app`, `open_gmail_compose`, `open_notion_page`, `send_whatsapp_openclaw`, `open_spotify_media`, `open_youtube_video`, `create_calendar_event`, `show_map_location`, `create_contact`, `open_wifi_settings`, `google_search`, `take_photo_camera`, `scan_image_ocr`, `open_github_repository`. Lo importante no es la cantidad sino su naturaleza: **las 14 abren, lanzan o deep-linkan; ninguna lee el estado de otra app.** Por eso el "al revés" (D13) no es un extra decorativo: es lo único que convierte esta lista en un agente que puede *ver* lo que hizo después de pulsar.

**"¿El compactador de tokens sirve?" No. Hoy es un botón que declara que no funciona.** Está cableado de verdad (`MainActivity.kt:397` → `ClawViewModel.kt:303` → `engine/ClawEngine.kt:1286`) pero su cuerpo es este: no hay backend de resumen, así que reporta `[NO EJECUTADA] ... no se ha liberado nada` (líneas 1290-1295) en lugar de fingir el ahorro que antes calculaba multiplicando por 0,45. Y es la pieza que tu propio plan necesita: con sesiones múltiples (D9) y memoria persistente (D8), compactar es lo que mantiene el contexto dentro de presupuesto. **Se puede hacer servir sin nada nuevo**: el compactador llama al proveedor que ya está verificado (`ProveedorInferencia`) para resumir las memorias viejas, guarda el resumen, marca `isCompacted` y recalcula el conteo. Añado esa tarea al plan.

### Tus tres frentes, y por qué el orden que propones ya es el correcto

Lo que planteaste: **1)** terminar el bot de WhatsApp y aprender cómo funciona por completo; **2)** desde ese frente, terminar `SAGE` como un mini-JARVIS estratégico vía un HTML, o sea "que un modelo tenga su propia app, pero limitado"; **3)** convertir CLAW en un verdadero JARVIS de PC, al menos con el bot cerrado.

- **El orden es el bueno, y no por gusto:** los tres frentes comparten un solo cerebro (Ollama en tu PC + el puerto `ProveedorInferencia`). El frente 1 enseña la pieza que los otros dos consumen — *function calling* contra una lista cerrada de herramientas — y es la única forma de que el 2 y el 3 no vuelvan a ser prosa sin backend.
- **Dónde cae cada decisión:** D2/D4/D5/D8/D9/D16 (compactador) sirven a los tres frentes a la vez. D11 (notificaciones) y D13 (accessibilidad) son del **teléfono**; un JARVIS de PC tiene bastante más margen legal y técnico en su propia máquina (archivos, terminal, navegador) que en la tuya con Accessibilidad.
- **El límite honesto del frente 2:** "que un modelo tenga su propia app pero limitado" es exactamente lo que la invariante 1 define. Un HTML con un modelo detrás que solo puede elegir entre herramientas reales y declaradas es un mini-JARVIS; sin esa lista cerrada es un generador de texto con un botón.
- **Sobre "cuántos agentes destinar a este frente": no lo decido yo, y tiene una restricción que sí es medible:** tu cuenta está en Free con 0 créditos (así que cada tanda de agente de alto razonamiento es presupuesto tuyo), y tu disponibilidad es la ventana de 4-8-10 horas con el teléfono conectado. Eso implica: los agentes trabajan en lo que **no** necesita dispositivo, y las verificaciones de dispositivo se agrupan en tus ventanas, no se reparten.

