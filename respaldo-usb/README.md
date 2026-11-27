# Respaldo USB (Android)

App para respaldar el teléfono en una memoria USB (OTG), ordenado por tipo y con fecha.

## Qué hace
- Detecta la memoria USB y crea `RespaldosTelefono/AAAA-MM-DD_HH-MM_<nombre>/` con
  `Imagenes/`, `Videos/`, `Audio/`, `Documentos/` y `APKs/`, conservando la ruta original
  (ej. `Imagenes/DCIM/Camera/IMG_001.jpg`).
- Cada respaldo es un "punto de respaldo" con su índice `respaldo.tsv`. Lo que ya estaba en
  respaldos anteriores no se vuelve a copiar, pero el índice lo incluye, así que cualquier
  punto se puede restaurar completo.
- Verifica cada copia (tamaño en la USB). Solo si el respaldo quedó **completo** y terminó hace
  **10 segundos o menos**, ofrece borrar del teléfono los archivos respaldados. Antes de borrar
  cada uno vuelve a confirmar que su copia está en la USB y que el archivo no cambió.
- Restaurar: regresa los archivos a sus carpetas originales en un teléfono nuevo y reinstala las
  apps desde sus APK (incluye apps divididas en varias partes).

## Compilar
`./gradlew assembleDebug` → `app/build/outputs/apk/debug/app-debug.apk`
(también lo compila GitHub Actions: pestaña *Actions* → *APK Respaldo USB* → *Artifacts*).

## Límites de Android
- No se pueden copiar los datos privados de otras apps (`Android/data`), solo sus APK y los archivos
  que guardan en carpetas públicas (ej. fotos/videos/notas de voz de WhatsApp).
- La app detecta si la USB está en FAT32/exFAT/NTFS. En FAT32 no caben archivos de más de 4 GB: los avisa
  y lleva a los ajustes de Android para formatear en exFAT (una app no puede formatear por sí misma).
