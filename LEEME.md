# Traductor de pantalla (overlay en tiempo real)

Lee el texto de otra app con OCR y pone la traducción encima de cada bloque.
Traduce por internet con Google Translate (servicio gratuito no oficial, mucho mejor calidad); sin
conexión, o si se desactiva la casilla, usa el traductor del teléfono (ML Kit), que funciona sin
internet después de bajar cada idioma la primera vez.

## Cómo se usa
1. Elegí qué letras hay en pantalla (latinas, o japonés/chino/coreano + latinas) y a qué idioma
   traducir. El idioma de cada bloque de texto se detecta solo, así que una pantalla con inglés y
   japonés a la vez se traduce entera. Cada idioma nuevo se baja solo la primera vez que aparece.
2. Elegí qué vas a compartir:
   - **Una sola app** (Android 14 o más, recomendado): en el aviso del sistema dejá "Una sola app"
     y tocá la app a traducir. No parpadea.
   - **Toda la pantalla**: sirve en Android 11 a 13 y para pasar de una app a otra. La traducción
     se esconde un instante cada vez que la pantalla cambia, para leer el texto original de abajo.
3. Opcional: "Leer las traducciones en voz alta" lee solo lo nuevo que aparece, de arriba hacia abajo.
4. Tocá "Iniciar traducción". La primera vez pide "Mostrar sobre otras apps" y notificaciones.
5. Para frenar: "Detener" en la notificación, o volvé a la app y tocá "Detener traducción".

## Cosas a saber
- Android esconde las traducciones encima de Ajustes y de pantallas de seguridad: es a propósito.
- La caja de traducción deja ver un poco el texto original de fondo: Android 12+ no permite una capa
  más opaca sin bloquear los toques a la app de abajo.
- Solo se vuelve a leer la pantalla cuando cambia de verdad (se compara cada cuadro con el
  anterior), y si un texto se lee casi igual en el mismo lugar se deja la traducción anterior.
- Frases que el traductor devuelve sin traducir (pasa con títulos cortos) se reintentan entre
  comillas y en minúsculas.

## Modo cómic / manga (activado por defecto)

Pensado para manga, manhwa y manhua (japonés, coreano y chino):
- Junta los renglones de cada globo en una sola frase (también texto vertical, leído de derecha a izquierda).
- Vuelve a leer cada globo recortado y agrandado, que el OCR acierta mucho más.
- Saca el furigana (los kana chiquitos al costado de los kanji): lo detecta letra por letra, lo tapa
  con el color del globo y relee, así no ensucia la frase ni confunde los kanji.
- Si un globo sale dudoso (tipografías raras, letras gigantes con zoom), lo relee a otros tamaños y
  con trazos más gruesos, y se queda con la lectura más confiable.
- Lee las columnas en orden (derecha a izquierda y, en cada columna, de arriba abajo) y saca
  trazos sueltos del dibujo leídos como "1" o "l".
- Descarta capturas en las que todavía se ven nuestras traducciones. Si se eligió "una sola app"
  pero se compartió toda la pantalla, pasa solo al modo pantalla completa.
- Traduciendo por internet ya no hace falta bajar los idiomas antes de empezar: el traductor sin
  conexión se baja de fondo y solo con Wi-Fi.

## Ajustes rápidos (ScreenTranslateService.kt)
- `INTERVALO_MS`: cada cuánto se analiza la pantalla (800 ms).
- `ESCALA`: 1.0 = mejor OCR, 0.5 = más rápido y menos batería.

## Archivos
- `MainActivity.kt`: pantalla de inicio, permisos y descarga del idioma.
- `ScreenTranslateService.kt`: captura, bucle, overlay, voz y notificación.
- `OcrTranslator.kt`: OCR + detección de idioma + traducción (con caché).
- `TraductorOnline.kt`: traducción por internet con Google Translate.
- `Updater.kt`: actualizaciones automáticas.
- `OverlayView.kt`: dibuja las traducciones encima de cada bloque.
- `Idiomas.kt`: lista de idiomas.

## Compilar
`JAVA_HOME=/opt/android-studio/jbr ./gradlew assembleRelease` → `app/build/outputs/apk/release/app-release.apk`
(solo ARM de 64 bits, librerías comprimidas: unos 25 MB; para probar en el emulador x86 agregá `-Pemulador`).

## Actualizaciones automáticas
La app revisa al abrirse (como mucho una vez por hora, y nunca mientras traduce) el archivo
`version.json` de la rama `actualizaciones` de este repositorio. Si hay una versión más nueva,
baja el APK y se instala sola. La primera vez Android pide confirmación y el permiso
"instalar apps desconocidas" (botón "Permitir actualizaciones automáticas").

Para publicar una versión: subir `versionCode` y `versionName` en `app/build.gradle.kts` y correr
`scripts/publicar.sh`. Firma con la clave permanente de `~/.android-keys/traductorpantalla.properties`
(si se pierde, los teléfonos no aceptan más actualizaciones y hay que desinstalar e instalar de nuevo).
