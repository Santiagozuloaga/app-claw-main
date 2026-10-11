
## Añadido en la última ronda (mismo arnés, 18 verificaciones, 478 PASS / 0 FAIL)

- Rechazo de mensajes vacíos en `ClawEngine.sendChatMessage` (único punto común de chat, voz y Dashboard).
- `Mutex` para serializar turnos: dos envíos seguidos ya no entrelazan burbujas ni historial.
- Historial del chat persistido en SharedPreferences (`ChatHistoryStore`, últimos 60), cableado en `ClawViewModel`.
- Instalación de modelos: se comprueba SHA-256 cuando el manifiesto lo trae y se borra el archivo inválido.
- Formateo de hora del motor sin `SimpleDateFormat` compartido entre hilos.
- Documentada la escalera de verificación y las decisiones de integración pendientes:
  `docs/INVENTARIO_FASE0.md`, `docs/INTEGRACION_ECOSISTEMA.md`.
