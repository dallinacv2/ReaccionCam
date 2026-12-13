# Publica una actualización de ReaccionCam en GitHub.
#
# Uso:
#   .\tools\publicar.ps1                       -> mensaje automático con fecha
#   .\tools\publicar.ps1 "Arreglo del pellizco"
#
# Hace: sube la versión, compila el APK, lo copia a la raíz, guarda los cambios
# y los sube. GitHub Actions compila y publica el APK como release vX.Y, que es
# lo que usan los usuarios (y Obtainium) para actualizar.

param(
    [string]$Mensaje = ""
)

$ErrorActionPreference = "Stop"
$raiz = Split-Path -Parent $PSScriptRoot
Set-Location $raiz

if (-not $Mensaje) {
    $Mensaje = "Actualización " + (Get-Date -Format "yyyy-MM-dd HH:mm")
}

Write-Host "== Comprobando cambios ==" -ForegroundColor Cyan
$cambios = & git status --porcelain
if (-not $cambios) {
    Write-Host "No hay cambios que publicar. Nada que hacer." -ForegroundColor Yellow
    exit 0
}

Write-Host "== Subiendo la versión ==" -ForegroundColor Cyan
$archivoVersion = Join-Path $raiz "version.properties"
$codigo = 1
if (Test-Path $archivoVersion) {
    foreach ($linea in Get-Content $archivoVersion) {
        if ($linea -match '^versionCode=(\d+)') { $codigo = [int]$Matches[1] }
    }
}
$nuevoCodigo = $codigo + 1
$nuevaVersion = "1.$nuevoCodigo"
# Se escribe una plantilla fija en ASCII para no arrastrar problemas de
# codificación entre PowerShell y Gradle.
$contenido = @(
    "# Version de la app. tools/publicar.ps1 la incrementa en cada publicacion.",
    "# No editar a mano salvo que sepas lo que haces.",
    "versionCode=$nuevoCodigo",
    "versionName=$nuevaVersion"
)
[System.IO.File]::WriteAllLines(
    $archivoVersion,
    [string[]]$contenido,
    (New-Object System.Text.UTF8Encoding($false))
)
Write-Host "Versión $nuevaVersion (código $nuevoCodigo)" -ForegroundColor Green

Write-Host "== Compilando APK ==" -ForegroundColor Cyan
$env:JAVA_HOME = "D:\AndroidBuild\jdk-17.0.21.1+2"
$env:ANDROID_HOME = "D:\AndroidBuild\sdk"
$env:ANDROID_SDK_ROOT = "D:\AndroidBuild\sdk"
& "D:\AndroidBuild\gradle-8.9\bin\gradle.bat" -p $raiz assembleDebug --console=plain
if ($LASTEXITCODE -ne 0) {
    throw "La compilación falló; no se publica nada."
}

Copy-Item "$raiz\app\build\outputs\apk\debug\app-debug.apk" `
    "$raiz\ReaccionCam-debug.apk" -Force

Write-Host "== Guardando y subiendo cambios ==" -ForegroundColor Cyan
& git add -A
& git commit -m "$Mensaje (v$nuevaVersion)" | Out-Null
& git push
if ($LASTEXITCODE -ne 0) {
    throw "No se pudo subir a GitHub."
}

Write-Host "Listo. GitHub publicará la versión v$nuevaVersion." -ForegroundColor Green
Write-Host "Descarga: https://github.com/dallinacv2/ReaccionCam/releases/latest/download/ReaccionCam.apk" -ForegroundColor Green
