## Qué hace esta PR

Saca del repositorio la carpeta `claw-code/` (108 ficheros, 5.080 líneas): es un proyecto de
terceros que estaba dentro del árbol y no forma parte de este repositorio.

## Por qué

Decisión del propietario (tarea #56): en el repositorio público queda sólo el trabajo propio.
`claw-code` es un proyecto ajeno, con su propio historial, licencia y maintainers; mantenerlo
copiado aquí confunde de qué trata este repo y reparte atribución que no corresponde.

## Qué NO hace

- **No toca el código de la app**: ni `app/`, ni `tools/`, ni la documentación.
- **No reescribe el historial**. Los ficheros de `claw-code/` siguen existiendo en los commits
  anteriores: esta PR sólo los quita del árbol actual. Para que desaparecieran del historial
  habría que reescribirlo y forzar el push, que no se hace (y no se debe hacer sin una decisión
  explícita: rompe las referencias de cualquiera que ya lo clonó).

## Cómo se ha hecho

Rama `quito-claw-code` sobre `main` (`33b80c9`), un único commit que borra la carpeta. Sin
`merge --allow-unrelated-histories` ni mezcla de historiales: el commit es un borrado normal.

## Verificación

- `git show --stat HEAD` → 108 ficheros borrados, 5.080 líneas menos.
- El árbol que queda es el que ya estaba en `main` más la ausencia de `claw-code/`.
- Compilación del módulo Android sin cambios: `:app:assembleDebug` no se ve afectado (no toca
  `app/`).
