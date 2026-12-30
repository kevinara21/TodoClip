<div align="center">

<img src="docs/logo.svg" alt="Logo de TodoClip" width="140">

# TodoClip

**Descargue, convierta y edite su contenido multimedia desde una sola aplicación.**

Android 8.0 o posterior · Kotlin · Material Design 3 · Versión 4.2

</div>

---

TodoClip es una aplicación para Android que reúne en un mismo lugar las tareas más habituales con videos, audio, imágenes y documentos PDF. Todo el procesamiento se realiza en el propio teléfono: los archivos no se envían a servidores externos para convertirlos ni editarlos.

## Contenido

- [Funciones](#funciones)
- [Instalación](#instalación)
- [Uso básico](#uso-básico)
- [Privacidad](#privacidad)
- [Estructura del proyecto](#estructura-del-proyecto)
- [Tecnologías](#tecnologías)
- [Pruebas](#pruebas)
- [Uso responsable](#uso-responsable)
- [Créditos](#créditos)

## Funciones

### Descargar

- Videos, audio y fotos de YouTube, TikTok, Instagram, Facebook, X, Pinterest, Reddit y más de 1000 sitios.
- Vista previa con sonido antes de descargar.
- Selección de calidad y formato: video, solo audio o GIF.
- Publicaciones de fotos de TikTok e Instagram en un video con su música, o solo las fotos.
- Listas de reproducción completas, fragmentos de un video o separación por capítulos.
- Subtítulos, portada, título y autor.
- Pausa y reanudación, descargas simultáneas, modo solo wifi e historial.

### Convertir

- Conversión de formato de videos, audios e imágenes, de forma individual o por lotes.
- Recorte de precisión con vista previa y forma de onda.
- Extracción de audio, compresión, unión, rotación y cambio de velocidad.
- Creación de GIF y extracción de imágenes de un video.

### PDF

- Organización de páginas mediante arrastre, con giro, eliminación y opción de deshacer.
- Unión de varios PDF e imágenes, o extracción de las páginas seleccionadas.
- Conversión de PDF a imágenes JPG o PNG, y viceversa.
- Apertura de documentos protegidos, con su contraseña.

### Editor

- Línea de tiempo con varias pistas y edición fotograma a fotograma.
- Capas de video, imagen, texto, formas y dibujo vectorial.
- Animaciones, keyframes con curvas editables, efectos y máscaras.
- Eliminación automática de silencios y extracción de audio.
- Velocidad y tono independientes, en semitonos, con escucha previa y estilos como Slowed o Nightcore.
- Giro de 90° en 90° o libre, centrado, ajuste al cuadro y formato horizontal o vertical.
- Varios proyectos con nombre y exportación con resolución y FPS configurables.

### Biblioteca

- Búsqueda, filtrado y eliminación de archivos.
- Reproductor de video y audio integrado.
- Edición de título, artista, álbum y portada.
- Envío a otras aplicaciones, con el texto de la publicación de forma opcional.

## Instalación

### Requisitos

- Un teléfono o emulador con Android 8.0 (API 26) o posterior.
- Una versión reciente de Android Studio, con el SDK de Android 34.
- JDK 17 o posterior (Android Studio lo incluye).

### Compilación

```bash
git clone https://github.com/kevinara21/TodoClip.git
cd TodoClip
./gradlew :app:assembleDebug
```

En Windows, utilice `gradlew.bat` en lugar de `./gradlew`. El archivo resultante se encuentra en `app/build/outputs/apk/debug/app-debug.apk`.

También puede abrir la carpeta en Android Studio y ejecutar la configuración `app`.

## Uso básico

1. Copie el enlace de una publicación y abra TodoClip: el enlace se pega automáticamente.
2. Revise la vista previa y seleccione el formato y la calidad.
3. Toque **Descargar**. El archivo se guarda en `Descargas/TodoClip` y aparece en la biblioteca.

Para trabajar con un PDF, abra **Convertir → Herramientas PDF**. Las operaciones de conversión, edición y PDF crean archivos nuevos y conservan los originales.

## Privacidad

- La conversión, la edición y las herramientas PDF funcionan en el dispositivo.
- La conexión a internet se utiliza para acceder a los enlaces indicados y para actualizar el motor de descarga.
- El inicio de sesión es opcional y se realiza en la página oficial de cada sitio. La sesión se guarda únicamente en el teléfono.

## Estructura del proyecto

El código se encuentra en `app/src/main/java/com/example/universalmediainstaller/`:

| Paquete | Contenido |
| --- | --- |
| `core` | Ajustes, estado general, sesiones y cola de descargas |
| `download` | Servicio de descargas y almacenamiento |
| `gallery` | Publicaciones de fotos, historias y perfiles |
| `convert` | Conversión y recorte con FFmpeg |
| `pdf` | Herramientas para documentos PDF |
| `editor` | Línea de tiempo, capas, animaciones y exportación |
| `player` | Reproductor y vista previa del sonido |
| `shortcut` | Accesos directos y botón de ajustes rápidos |
| `ui` | Pantallas de la aplicación |

## Tecnologías

| Componente | Uso |
| --- | --- |
| [yt-dlp](https://github.com/yt-dlp/yt-dlp) y [gallery-dl](https://github.com/mikf/gallery-dl) | Descargas |
| [youtubedl-android](https://github.com/JunkFood02/youtubedl-android) | Integración de yt-dlp y FFmpeg en Android |
| [FFmpeg](https://ffmpeg.org/) | Conversión y exportación |
| [Media3 (ExoPlayer)](https://developer.android.com/media/media3) | Reproducción |
| [PdfBox-Android](https://github.com/TomRoush/PdfBox-Android) | Documentos PDF |
| [Coil](https://github.com/coil-kt/coil) | Carga de imágenes |

Cada componente conserva su propia licencia.

## Pruebas

```bash
./gradlew :app:testDebugUnitTest
```

Algunas pruebas del editor utilizan FFmpeg y se omiten si no está instalado en el equipo.

## Uso responsable

Descargue únicamente contenido propio, de libre distribución o para el que disponga de autorización, y respete los derechos de autor y las condiciones de uso de cada plataforma. TodoClip no está afiliada a ninguno de los servicios mencionados.

## Créditos

Idea original: **kevin_ara21** · [kevinara21.netlify.app](https://kevinara21.netlify.app/)
