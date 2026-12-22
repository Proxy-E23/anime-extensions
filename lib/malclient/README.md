# MalClient

Integración con MyAnimeList para las extensiones que guardan enlaces de nube (MEGA, Google Drive,
MediaFire, Drime, Gofile). Trae portada, sinopsis, género, estudio y estado de emisión de un anime y
los aplica a los detalles de la entrada guardada.

> **Nyaa (Torrent) no usa esta lib.** Tiene su propia integración (`Mal.kt`) pensada para sus sintéticos
> (`group`, `dbatch`, torrent personalizado). Las dos copias son independientes: un arreglo aquí no llega a Nyaa.

## Cómo se usa desde el usuario

Se agrega un sufijo al final de la línea guardada (en Ajustes → Enlaces guardados) o de la URL al
agregar un enlace desde el filtro:

| Sufijo | Qué hace |
|---|---|
| `::mal` | Busca en MAL con el nombre guardado. Si no hay una coincidencia clara, la descripción lo avisa y lista los candidatos con su ID. |
| `::mal=ID` | Usa ese anime exacto. También acepta la URL de la ficha: `::mal=https://myanimelist.net/anime/12345/...`. |

Con `::mal` el estado de emisión lo decide MAL. `::e`, `::c` y `::d` solo sirven de respaldo si MAL no da
uno (por ejemplo "próximamente"). Sin `::mal` la línea funciona exactamente como antes.

## Piezas

| Archivo | Qué hace |
|---|---|
| `MalSuffix.kt` | `parseLineSuffixes()`: separa `::mal`, `::mal=ID` y `::e/c/d` del final de una línea, en cualquier orden. Puro, con pruebas. |
| `MalClient.kt` | `resolve(ref, nombre)`, `details(id)` y `peek(ref, nombre)` (solo caché, sin red). Bloqueante: llamar desde `Dispatchers.IO`. Limita a 3 peticiones por segundo hacia `api.myanimelist.net`. |
| `MalCache.kt` | Caché en disco en el `cacheDir` de la app, **compartida entre todas las extensiones**. Detalles de anime y resultado de la búsqueda automática. |
| `MalClientIdStore.kt` | Guarda el Client ID en las preferencias de la extensión y en un archivo común, y se repara con el otro si falta uno. |
| `MalPreferences.kt` | `screen.addMalClientIdPreference(preferences)`: el campo de Ajustes, igual en todas. |
| `MalDescription.kt` | Textos de la descripción (ficha, sinopsis, avisos, líneas para eliminar) y `applyMalMetadata`. |
| `MalMatcher.kt`, `MalText.kt`, `MalModels.kt`, `MalResolution.kt` | Emparejamiento por título/temporada, estado, sinopsis y modelos. |

## Integración en una extensión

```kotlin
// build.gradle.kts
implementation(project(":lib:malclient"))

// la fuente
private val malClient by lazy { MalClient(client, { MalClientIdStore.read(preferences) }) }

// al pintar el catálogo (sin red)
val mal = entry.mal?.let { malClient.peek(it, entry.name) }
anime.thumbnail_url = mal?.picture ?: ""
anime.status = resolveStatus(mal, entry.status)

// al abrir los detalles (con red, en IO)
val resolution = malClient.resolve(ref, entry.name)
anime.description = malResolutionDescription(resolution, ref, entry.name, entry.url)
(resolution as? MalResolution.Matched)?.mal?.let { applyMalMetadata(anime, it) }

// Ajustes
screen.addMalClientIdPreference(preferences)
```

El parser de líneas de cada extensión usa `parseLineSuffixes(rest)` y guarda el `MalRef?` en su `Entry`;
al escribir la línea añade `entry.mal?.toSuffix()`.

## Client ID

MAL pide no divulgarlo, así que **no va en el código**. Cada persona lo crea gratis en
`myanimelist.net/apiconfig` (tipo de app: other) y lo pega una vez en Ajustes de cualquier extensión que
use esta lib. Queda disponible para las demás y sobrevive aunque se borre la extensión que lo configuró
(solo se pierde si se borran los datos de la app).

## Caché

- Detalles de un anime: los finalizados no se vuelven a pedir; el resto se renueva cada 24 h. Si MAL falla
  se usa el último dato guardado.
- Búsqueda automática: una coincidencia clara se recuerda para siempre; "sin coincidencia" o "varios
  candidatos" se recuerda 6 h, para no repetir la búsqueda cada vez que se abren los detalles.
- Hasta 600 archivos; al pasarse se borran los menos usados.

## Pruebas

```bash
./gradlew :lib:malclient:testDebugUnitTest
```

Cubren sufijos, emparejamiento, estado, sinopsis y textos de la descripción. La red, la caché en disco y
las preferencias no tienen pruebas automáticas.
