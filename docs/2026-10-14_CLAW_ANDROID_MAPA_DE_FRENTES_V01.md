# 2026-10-14 — CLAW_ANDROID — Mapa de frentes verificados (V01)

Hecho tras leer tus repos y tu disco, no tus informes. Etiquetas según tu convención (`AGENTS.md` §2): **VERIFICADO** = leído/ejecutado por mí; **INFERENCIA** = deducido; **NO VERIFICADO** = afirmación de un documento que no pude confirmar.

Nada de este fichero autoriza modificaciones. No escribí ni commiteé en `01_Proyectos_Agentes`; el zip de SAGE que inspeccioné lo descargué a mi propio scratch (`Documents\Qoder\2026-10-11\4f98c400\_scratch_frentes\`) y lo leí sin extraerlo.

---

## Los cuatro estados, aplicados a cada frente

Tu regla de "existe ≠ instalado ≠ configurado ≠ funcional ≠ adoptado" es la que desmonta el cuadro bonito:

| Frentes | existe | instalado | configurado | funcional | adoptado |
|---|---|---|---|---|---|
| **1. Bot de WhatsApp (OpenClaw)** | sí | **no** | sí (config viva) | **no** | sí, es tu canal |
| **2. SAGE (mini JARVIS con app propia)** | sí (93 `.py`) | en local: **no** | parcial | **no corre hoy** | no fusionado nunca |
| **3. CLAW de PC (Cortana)** | sí | **no** | no | **no** | era la terminal vieja |
| **4. CLAW Android (este repo)** | sí | sí (APK 29,4 MB) | sí | **parcial: chat sí por HTTP; acciones sí; memoria NO persiste** | sí |

### Frente 1 — VERIFICADO: el bot no es tuyo, es OpenClaw, y hoy no arranca

- El lanzador `C:\Users\Admin\.openclaw\gateway.cmd:12` ejecuta `node …\AppData\Roaming\npm\node_modules\openclaw\dist\index.js gateway --port 18789`.
- **Ese paquete no existe.** `AppData\Roaming\npm\node_modules` tiene `omniroute`, `todoist-mcp`, `@openai`, `@modelcontextprotocol`, etc., pero **no `openclaw`**; tampoco existe `.openclaw\npm\node_modules\openclaw`. Lo que sí sobrevivió son sus plugins: `.openclaw\npm\node_modules\@openclaw\{whatsapp, memory-lancedb, voice-call, acpx, diagnostics-otel, diagnostics-prometheus, diffs, google-meet, lobster}`.
- Puente real de WhatsApp: **`@whiskeysockets/baileys`** (WhatsApp Web con emparejamiento QR). **Cero** coincidencias de `baileys|whatsapp` en ningún `.py` de `CLAW\01_SRC`: la parte Python nunca habló con WhatsApp.
- Sin listener en 18789. **Ollama sí está levantado en 127.0.0.1:11434** (verificado con `netstat`), así que el cerebro local está; lo roto es el canal.
- Config: `openclaw.json` con 19 entradas de plugins y 8 habilitadas. Y en tu copia de trabajo `CLAW\`, **20 de los 43 `*_openclaw.json` no parsean como JSON** (probado con `node -e JSON.parse`). Eso solo ya explica el "no funciona y no sé por qué".
- **INFERENCIA (no probada):** la desaparición del paquete coincide con la limpieza de disco del 11-oct. No lo verifiqué; es la hipótesis más simple.

Consecuencia honesta: "aprender por completo cómo funciona" es aprender **OpenClaw**, un producto de terceros. No hay código propio que reescribir ahí; hay que reinstalar el paquete y leer su arquitectura. Eso es decisión tuya (descarga + executo).

### Frente 2 — VERIFICADO: SAGE sí tiene runtime, pero está atrapado en un zip

- El árbol local `SAGE\01_SRC\sage_runtime\` **no es SAGE**: 27 `__init__.py` con el **mismo md5** (`33d562c8…`), todos leyendo `reference_data/subsystems/*.json`. **Corrección a mi primer reading:** `reference_data/` no está al lado de ese árbol, pero **sí existe en otro sitio** (`claw-code/src/reference_data/subsystems/`, 29 ficheros con `voice.json`, `assistant.json`, `bootstrap.json`…). O sea: el placeholder no pide un dato inventado, pide un dato que vive en el proyecto del que fue copiado. `main.py` importa 13 módulos inexistentes y su cabecera dice "porting workspace for the **Claude Code** rewrite effort"; `requirements.txt` habla de `NANO_CLAUDE_WHISPER_MODEL`. Es un esqueleto heredado.
- El `Sage-main.zip` que tenías a mano está **truncado**: `SAGE\00_SOPORTE\_legacy\Sage-main.zip`, 854.302 bytes, `unzip -t` falla. **VERIFICADO.** El bueno es el del repo.
- El SAGE real está en tu repo **dentro de `03_src_sage_runtime_consolidado_V2.zip`** (300.471 bytes): **93 `.py`, 544.806 bytes de código**, `kernel/core.py` con `SageKernel`, `dispatcher/`, `memory/explorer.py`, `tasks/`, `agents/`, `auditor/engine.py`, `repository_scanner/`, `tests/` con `validate_pr0XX.py`. **Ninguno de esos 93 ficheros menciona `reference_data`** → la dependencia rota es del placeholder local, no del runtime.
- Y sí tiene la app propia que quieres: `web/server.py` de 44.018 bytes, **FastAPI + uvicorn + WebSocket**, `mount("/static")`, `web/static/index.html` titulado **"SAGE OS v4.5 — Engineering Operating System"**, `app.js` de 11.550 bytes y **62 rutas**.
- Contrato que le interesa a este repo: **`POST /api/chat`** (`server.py:577`) toma `{provider, message}` con **un solo mensaje, sin historial**, y devuelve `{success, content, provider, model, latency_ms, tokens_used}`. Además `POST /api/command/execute`, `POST /api/providers/switch`, `POST /api/context/{message,file,task,window,decision}`, `GET /api/memory/{sessions,records,search,tags}`, `GET /api/tasks/*` y `websocket("/ws")`. Proveedores: `providers/ollama_provider.py` (10.360 bytes) y `provider_router.py` con default `"grok"`.
- **Lo que falta no es código, es fusión:** `09_MERGE_AUDIT.md` documenta 16 conflictos (3 rompen sistema) y `11_SAGE_STATUS_REPORT` admite `set_agent_router` sin llamador. `01_SAGE_PLAN_ACTUAL_V3.md` declara fases 1A-1E "COMPLETADO" citando "líneas" que son **bytes** (`registry.py "6619 líneas"` = 6.619 bytes = 242 líneas), y promete `decision/center.py` y `notifications/smart.py` que **no están ni en el zip**. **VERIFICADO en contra de ese documento.**

**Esto cambia D5, y lo corrijo yo mismo.** Mi recomendación anterior ("construir `SageModule.kt` como planificador") estaba mal planteada: reimplementar en Kotlin un planificador que ya existe en Python en tu PC es exactamente el tipo de duplicación que este proyecto viene a matar. La versión correcta: **`SageModule.kt` debe ser un cliente de SAGE, no un clon de SAGE.**

### Frente 3 — VERIFICADO: CLAW de PC (Cortana) está congelado y **no es código propio**

- `01_SRC` importa `providers`, `encoding`, `thinking`, `session_memory`, `error_utils`: **ninguno existe** en el repo (buscado uno por uno, 0 ficheros). Los `.bat` de arranque existen, el runtime no.
- Tu propio informe es el más preciso del lote: `INFORME_DETALLADO_CLAW_CORTANA_CONGELADO.md:3` — *"TODO LO CONSTRUIDO NO ES PARA WHATSAPP… es para la terminal"*. Es decir: quien escribió ese informe ya había distinguido existe/funciona, y eso es lo que hay que conservar.
- **Lo que no sabías que ibas a encontrar:** `claw-code` (3,9 MB, 66 `.py`) es **el proyecto de un tercero**. Su propio `claw-code/README.md` lo titula *"Rewriting Project Claw Code"* y lo describe como una reescritura clean-room en Python de Claude Code, con enlaces de sponsor a `@instructkr` y crédito a `@bellman_ych` por OmX. Está **copiado dentro del repo** (no hay `.gitmodules`) y **sin fichero LICENSE en tu copia**. Y `01_SRC/2024-06-19_CLAW_CORE_V01.py` se autodefine *"ClawSpring — Minimal Python implementation of Claude Code"*.
- **Dónde vive el `reference_data` que piden los placeholders de SAGE:** en `claw-code/src/reference_data/subsystems/`, con **29 ficheros** (`voice.json`, `assistant.json`, `bootstrap.json`, `bridge.json`…). Corrijo lo que escribí más arriba: el dato de referencia **sí existe**, pero en el árbol de claw-code, no en el de SAGE. Eso significa que el `sage_runtime` local es un **descendiente degenerado de claw-code**, y que el parecido entre SAGE y un harness de Claude Code no es casualidad: es la misma plantilla.
- **Esto también redefine el frente 2:** si SAGE es "un modelo con su propia app", la app ya existe (SAGE OS v4.5), pero su forma de pensar está copiada de un harness de terceros. Nada de eso es malo para uso personal; sí lo es si alguna vez presentas el PC CLAW como trabajo propio, o si publicas el repo Android arrastrando `claw-code` dentro.
- **Verificado a la vez:** el repo público `app-claw` **contiene** `claw-code/`, `01_SRC/`, `00_SOPORTE/`, `02_TESTS/`, `03_DOCS/` y dos zips además de `app/`. Es decir: tu app Android pública arrastra el proyecto de PC completo. La parte Android sí está sincronizada: **72 `.kt` públicos contra 72 en mi rama, con diff de rutas vacío**.

### Frente 4 — CLAW Android, y por qué los frentes 2 y 4 se pisan

Acá está el hallazgo que sí cambia tu roadmap: **SAGE ya expone sesiones de memoria y tasks** (`/api/memory/sessions`, `/api/memory/search`, `/api/tasks/*`). Yo tenía abiertas D8 ("persistir memoria con Room en el teléfono") y D9 ("varias sesiones con su modelo"). Si el cerebro vive en tu PC, **la memoria única de "la dupla" debe vivir en un solo sitio**, y hoy hay dos candidatos:

- **A) Memoria en el teléfono (Room).** Ventaja: funciona sin PC y sin red; el digest matutino no depende de que tu ordenador esté encendido. Desventaja: dos versiones de la verdad (Room aquí, `memory/explorer` en SAGE) y hay que reconciliarlas.
- **B) Memoria en SAGE (PC).** Ventaja: una sola cabeza, y las sesiones ya están implementadas. Desventaja: **todo se cae con el PC apagado**, que es tu caso real (tu PC está en Free/0 créditos y no siempre levantado).

Mi recomendación, y la doy como **HIPÓTESIS** hasta que la pruebes: **A para lo que el teléfono necesita solo (historial de chat, recordatorios, digest) y B para lo que se consulta (memoria de largo plazo y tasks)**, con el teléfono como cliente de SAGE vía `ProveedorInferencia` cuando el PC esté disponible. Lo que **no** es defendible es tener los dos sistemas escribiendo la misma memoria sin decir cuál manda.

---

## Lo que vi de tus otros frentes (para no chocar)

- **`ROBOYORK_TERRENEITOR`** — carro sumo Arduino (L298N + 1 HC-SR04), carcasa 3D propia, activo: último `ls` en 2026-10-13 y commits `d24e92a`/`7df1d31`/`b7d88d0`. Tu profe cambió el pinout ("PDF 1403 ArduinoLOGKIT"). **`ROBOYORK_CARRO_BLUETOOTH`** es un hermano pequeño (FC-51 en A0–A3; la cantidad de sensores no está verificada, y tu propia nota dice "no inventar cantidad").
- **`SIM ROBOYORK` / `RCS_FINAL_ENTREGA` / `ACS_FINAL`** — mismo producto en tres estados: árbol de desarrollo canónico, copia de entrega del concurso (ACS-2040, Python 3.12 + Tkinter, con `JUDGE_GUIDE.md` y `AUDIT_EXTERNAL.md`) y re-etiquetado 1.0.0 que afirma "265 tests + 254 subtests en verde". **NO VERIFICADO:** no ejecuté esa suite.
- **Presupuesto de modelos, y es la variable dura:** `TEST_FREE_20261007.json` → **9 OK contra 19 FAIL** en tus pruebas de catálogo gratuito. `RANKING_MODELOS.md`: solo Google directo aguanta el prompt de Viernes (8.048 tokens) sin 413/402, y `gemini-3.5-flash-lite` es 5× más rápido que flash con prompt grande. Tu PC es de ~12 GB y tu propio `INSTRUCTIVO-PC-POTENTE.md` dice que el grupo MCP "full" (31 servidores) pide 32 GB. **Traducción a producto:** el "super agente" no va a correr modelos grandes en el teléfono ni en un PC de 12 GB; va a correr *orquestación* sobre un modelo que no es local. Eso refuerda la invariante 1 (lista cerrada de herramientas) como seguridad, no como estética.
- **Colisión activa antes de que otro agente escriba:** `Downloads\01_Proyectos_Agentes\CLAW\` tiene cambios **sin commitear** (`2024-06-19_CLAW_CONFIG_V01.py`, `…_AGENT_V01.py`, `…_CLAWSPRING_CORE_V01.py`, `_legacy/run_claw.py`) y un fichero `.openclaw-autoclaw` modificado. **autoclaw está trabajando ahí ahora.** No escribo en ese árbol sin que tú lo digas.

**Y el dato que faltaba para que todo esto tenga sentido: tus tres frentes son la misma cosa tres veces.** `claw-code` (3,9 MB en cada repo, con 34 diferencias entre las dos copias) es el proyecto público de **instructkr**, y tu `01_SRC` se autodenomina *ClawSpring — Minimal Python implementation of Claude Code*. O sea: frente 1 (canal), frente 2 (SAGE) y frente 3 (PC) son tres capas sobre **un mismo patrón: un harness de Claude Code en Python con Ollama detrás**. Eso es una buena noticia arquitectónica y una mala de autoría:
- **Buena:** si reactivas ese cerebro en el PC, los tres frentes comparten proveedor, memoria y herramientas. La app Android pasa a ser una boca más, exactamente como plantea la Parte 4 de `CONTRADICCIONES_Y_DECISIONES.md`.
- **Mala, y hay que decirla:** el 90 % del "motor" que ibas a aprender no lo escribiste tú, y está publicado en tu repo público sin LICENCIA en la copia. Antes de "aprender cómo funciona por completo", hay que decir de dónde viene. **No te lo resuelvo yo: es decisión tuya** (crédito y upstream, o separarlo del repo Android).

---

## Credenciales: lo que comí, y lo que no

**VERIFICADO con conteos, sin imprimir nunca un valor:** una clave con forma real de Google (`AIza…`, ≥30 caracteres) vive en `CLAW\124dd09eec_openclaw.json` y otra en `INFORME_FINAL_OPENCLAW_VIERNES.md`; `C:\Users\Admin\.openclaw\openclaw.json` guarda claves de Google/OpenRouter/Groq en claro más una contraseña débil de gateway, y `C:\Users\Admin\.openclaw\credentials\whatsapp\default\` contiene las claves de emparejamiento Baileys/Signal — o sea, **la sesión real de tu WhatsApp**.

**VERIFICADO A FAVOR, y con el método correcto esta vez.** Primero lo intenté con `gh search code` y **ese método no vale**: devuelve vacío incluso buscándolo en un repo que forzosamente tiene el término, así que "no aparece" ahí no significa "no está". Lo repetí clones en mano: `git clone --depth 1` de `boveda-obsidian` (84 MB), `app-claw` (24 MB) y `Cortana` (18 MB) y `grep -rlE` sobre el contenido real por las formas `AIza…{30,}`, `sk-or-v1-`, `ghp_`, `github_pat_`, `notion_`, `todoist_`, `xox…`: **cero coincidencias en los tres**. Además `01_Proyectos_Agentes` **no tiene remoto** (`git remote -v` vacío), así que ni siquiera tiene por dónde salir. Tampoco hay claves en el zip de SAGE (usa `os.environ`). El clon público de CLAW Android solo tiene los placeholders `secret_tu_token_aqui` / `ghp_tu_token_aqui`, que no toco.

**Aun así:** una clave en un `.md` es una clave que se copia y pega en prompts. Recomiendo rotar la de Google y seguir tu propio `SECRETOS_INVENTARIO_E100.md` (ubicaciones sin valores, push público prohibido). Los valores no van en ningún informe, ni en este.

---

## Lo que propongo, en el orden que tiene sentido

1. **Sin esperar a nadie (lo hago ya):** D2 (puerto + selector), D4 (consumidores del Bus), D6 (fuera `MANAGE_EXTERNAL_STORAGE`, alarmas a uso real), D8 (Room) y D9 (sesiones), D16 (compactador real). Ninguno necesita teléfono ni decisiones tuyas.
2. **Con una decisión tuya:** si `SageModule` pasa a ser **cliente de SAGE** (recomendado, y reemplaza mi D5) o un planificador propio.
3. **Con tu `/EXECUTE` y tu ventana de pruebas:** reinstalar OpenClaw para el frente 1 (descarga de terceros; no lo toco sin ti), y en tu árbol `CLAW/` hay otro agente dentro.
4. **Con tu concesión manual en el teléfono:** D11 (notificaciones) y D13 (accessibility). Son los dos que solo puedes dar tú, y los dos que de verdad convierten la app en "dupla" y "al revés".
