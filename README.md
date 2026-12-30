# ReaccionCam

App Android nativa (Kotlin) para grabar **la pantalla del teléfono con una cámara flotante** encima, pensada para reaccionar a videos (por ejemplo YouTube) mientras la cámara se ve en la esquina que tú elijas.

## Qué hace

- Muestra una **cámara flotante** con esquinas redondeadas sobre cualquier app (YouTube, TikTok, etc.).
- La cámara se puede **arrastrar** y **cambiar de tamaño** con los dedos (forma vertical, como la vista de la cámara).
- Graba la pantalla tal cual se ve: la cámara flotante queda grabada **exactamente en la posición y tamaño** en que la colocaste.
- Un **botón flotante** para empezar; mientras grabas se vuelve un punto pequeño y semitransparente. Al tocarlo se despliegan los botones de **pausa** y **detener**.
- **Pausar / reanudar** la grabación sin dejar huecos en el video.
- Audio: **micrófono**, **audio del sistema** (Android 10+) o **los dos mezclados** a la vez (ideal con audífonos).
- **Actualizador propio**: la app comprueba si hay versión nueva en GitHub, la descarga y abre el instalador.
- Guarda automáticamente en `Movies/ReaccionCam`.
- Sigue grabando en segundo plano con una notificación para pausar o detener.

## Requisitos

- Android 10 o superior (API 29).
- Cámara (frontal o trasera).
- Permisos de cámara, micrófono y notificaciones.
- Permiso **"Mostrar sobre otras apps"** (para la cámara y el botón flotantes).
- Aceptar el permiso de captura de pantalla **una sola vez**, al activar la cámara flotante.

## Instalar el APK

Descarga la última versión (enlace directo, siempre la más reciente):

```
https://github.com/dallinacv2/ReaccionCam/releases/latest/download/ReaccionCam.apk
```

1. Abre el enlace en el teléfono y descarga `ReaccionCam.apk`.
2. Ábrelo y permite "instalar apps de orígenes desconocidos" para el navegador o el explorador de archivos.
3. Abre **ReaccionCam**.

También puedes compilarla tú mismo; el APK queda en `app/build/outputs/apk/debug/app-debug.apk`.

> Es un APK de depuración (debug). Para publicar en Play Store hay que generar un APK/AAB firmado de release.

## Uso

1. Abre la app y concede cámara, micrófono y notificaciones.
2. Pulsa **Activar cámara flotante**. Acepta **"Mostrar sobre otras apps"** y el **permiso de captura de pantalla** (elige **"Toda la pantalla"**).
   - Este permiso se pide **una sola vez**: la sesión de captura queda preparada mientras la cámara flotante esté activa.
3. La cámara aparece flotando. Arrástrala para colocarla.
   - **Tamaño libre**: toca la cámara y arrastra el **tirador de la esquina** (abajo a la derecha). El ancho y el alto se ajustan por separado, así puedes ocupar, por ejemplo, toda la franja superior de la pantalla.
   - **Doble toque** en la cámara: pequeño → grande → franja superior (ancho completo) → pequeño.
   - Con dos dedos también puedes **pellizcar** para escalar (mantiene la forma actual).
   - El control **Tamaño de la cámara** y el botón **Ocupar la parte superior** de la app hacen lo mismo desde los ajustes.
   - **Voltear cámara** cambia entre frontal y trasera.
   - **Zoom de la cámara** (control en la app): acerca o aleja la imagen al instante; también se graba. El máximo lo decide la cámara (en este teléfono la frontal llega a 10×).
4. Elige el audio antes de grabar (los interruptores son independientes):
   - **Micrófono**: tu voz y el ambiente.
   - **Audio del sistema**: lo que reproducen las apps (48 kHz estéreo).
   - **Los dos a la vez**: se mezclan en el video. Para que el micrófono no capte el altavoz, conecta **audífonos**; la app te avisa si activas la mezcla sin ellos y te indica en la notificación cuando la captura del sistema falla.
5. Abre YouTube (o la app que quieras) y toca el **punto flotante rojo**: empieza a grabar al instante, **sin diálogos**.
6. Mientras grabas, el botón se vuelve un punto pequeño. Tócalo para desplegar **pausa** y **detener**; también puedes usar la notificación. Mantén pulsado el punto para detener.
7. El video queda en `Movies/ReaccionCam`. El botón **Ver grabaciones** abre la última.
8. Para cerrar todo usa la **X** de la burbuja o **Cerrar ReaccionCam**. Al cerrar la cámara flotante se libera la captura, así que la próxima vez el sistema pedirá el permiso otra vez.

> La captura siempre es de **toda la pantalla**: la opción de compartir una sola app no incluye la cámara flotante, así que la app pide el modo de pantalla completa.

## Cómo funciona (resumen técnico)

- **MediaProjection + VirtualDisplay** capturan la pantalla directamente. La sesión se abre **una vez**, al activar la cámara flotante, y se mantiene viva: cada grabación solo crea los codificadores y dibuja esa captura en la superficie del codificador. Así el botón flotante nunca vuelve a pedir permiso.
- La **cámara flotante** es una ventana `TYPE_APPLICATION_OVERLAY` con un `TextureView`; **CameraX** entrega la cámara a un compositor **OpenGL ES 2.0** que la dibuja con esquinas redondeadas. Al ser parte de la pantalla, el sistema la incluye en la grabación en su posición real.
- El **botón flotante** es otra ventana superpuesta: punto translúcido mientras graba y acciones de pausa/detener al tocarlo.
- El audio se captura con `AudioRecord`: micrófono (`VOICE_RECOGNITION`, 48 kHz mono, 128 kbps), `AudioPlaybackCaptureConfiguration` para el audio del sistema (48 kHz estéreo, 160 kbps) o ambos mezclados muestra a muestra. Nunca se cambia al micrófono sin avisar. Se codifica en AAC y las marcas de tiempo salen del número de muestras.
- `MediaMuxer` empaqueta video + audio en MP4 y se inserta en MediaStore.
- El video se graba a **864×1920, 30 fps, 5 Mbps en modo VBR** (keyframe cada 5 s), lo que deja el archivo en ~35-37 MB por minuto con el texto nítido. Antes eran 8 Mbps CBR (~60 MB/min).
- Un **servicio en primer plano** mantiene cámara, captura y codificación mientras usas otras apps.
- La pausa **no** libera el display virtual: solo deja de enviar cuadros y un reloj descuenta el tiempo pausado de las marcas de tiempo, así el video final no tiene saltos y no hace falta otro permiso.

## Estructura del proyecto

```
app/src/main/java/com/reaccioncam/app/
├── MainActivity.kt                    Interfaz, permisos y ajustes
├── ProjectionPermissionActivity.kt    Diálogo invisible de captura de pantalla
├── RecorderService.kt                 Cámara flotante, botón, captura y grabación
├── camera/CameraController.kt         CameraX, zoom y cambio de cámara
├── gl/                                EGL, shaders y compositor OpenGL
├── encode/                            Reloj, MediaCodec (H.264/AAC) y MediaMuxer
└── ui/AspectRatioFrameLayout.kt       Vista con proporción fija (heredada)
```

## Compilar

Con Android Studio (recomendado):

1. Abre la carpeta `ReaccionCam` con Android Studio (Ladybug o superior).
2. Usa JDK 17 (Android Studio lo incluye).
3. `Build > Build App Bundle(s) / APK(s) > Build APK(s)`.

Por línea de comandos:

```bash
./gradlew assembleDebug
```

APK resultante:

```
app/build/outputs/apk/debug/app-debug.apk
```

## Actualizaciones automáticas (GitHub)

El proyecto es público: <https://github.com/dallinacv2/ReaccionCam>.

Cada `push` a `main` ejecuta GitHub Actions (`.github/workflows/android.yml`), que compila el APK y lo publica como release **vX.Y**. Enlace fijo de descarga:

```
https://github.com/dallinacv2/ReaccionCam/releases/latest/download/ReaccionCam.apk
```

Ese enlace siempre descarga la última versión y se instala encima de la anterior (la firma es fija, guardada en `signing/debug.keystore`).

### Actualizador propio (sin Obtainium)

La app incluye un botón **Buscar actualización** (y comprueba sola al abrirse):

1. Consulta la última release en la API de GitHub y compara la versión.
2. Si hay una nueva, muestra **Actualizar a vX.Y**, descarga el APK y verifica su SHA-256.
3. La primera vez Android pide permitir "instalar apps desconocidas" para ReaccionCam; después solo hay que confirmar **Instalar**.

### Actualizar con Obtainium (opcional)

1. Instala **Obtainium** (F-Droid: <https://f-droid.org/packages/dev.imranr.obtainium/>).
2. Añade la URL del repositorio: `https://github.com/dallinacv2/ReaccionCam`.
3. Listo: Obtainium revisa las releases y avisa/instala cada versión nueva.

Android siempre pide confirmar la instalación; no existe actualización totalmente silenciosa fuera de Play Store.

Para publicar un cambio desde este equipo:

```powershell
cd C:\Users\ACV2\ReaccionCam
.\tools\publicar.ps1 "Descripción del cambio"
```

El script sube la versión en `version.properties`, compila, hace commit y sube. GitHub se encarga de lo demás.

Si Gradle no encuentra el SDK, crea `local.properties` con:

```
sdk.dir=C:\\ruta\\a\\tu\\Android\\Sdk
```

En este equipo ya hay un toolchain portátil en `D:\AndroidBuild` (JDK 17 + Android SDK 35 + Gradle 8.9). Para compilar sin Android Studio:

```powershell
$env:JAVA_HOME="D:\AndroidBuild\jdk-17.0.21.1+2"
$env:ANDROID_HOME="D:\AndroidBuild\sdk"
$env:ANDROID_SDK_ROOT="D:\AndroidBuild\sdk"
& "D:\AndroidBuild\gradle-8.9\bin\gradle.bat" -p C:\Users\ACV2\ReaccionCam assembleDebug
```

Para instalar en un teléfono conectado por USB (con depuración USB activada):

```powershell
& "D:\AndroidBuild\sdk\platform-tools\adb.exe" install -r C:\Users\ACV2\ReaccionCam\ReaccionCam-debug.apk
```

## Limitaciones conocidas

- **Audio del sistema**: Android 10+ permite capturarlo, pero cada app puede bloquearlo. YouTube puede impedir que se capture su audio; en ese caso usa el micrófono.
- **Contenido protegido (DRM)**: Netflix, Disney+, etc. se graban en negro por diseño del sistema.
- **Orientación**: se fija al iniciar la grabación. Si giras el teléfono a mitad, la captura no rota.
- **El botón flotante** también aparece en el video (es parte de la pantalla), pero es un punto pequeño y translúcido.
- Grabar videos de YouTube puede infringir sus términos de servicio o derechos de autor. Úsalo con contenido propio o con autorización.

## Notas de desarrollo

- `minSdk 29`, `targetSdk 35`, Kotlin 2.0.21, AGP 8.7.3, CameraX 1.4.1.
- El APK de debug está firmado con la clave de depuración; no sirve para publicar en Play Store.
- Esa clave está incluida en `signing/debug.keystore` (la necesita GitHub Actions) para que todas las versiones tengan la misma firma. Si distribuyes a mucha gente, conviene crear una clave propia y guardarla como secreto de GitHub.
- La app no pide root ni usa accesibilidad.
