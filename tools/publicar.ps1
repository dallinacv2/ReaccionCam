# Publica una actualización de ReaccionCam en GitHub.
#
# Uso:
#   .\tools\publicar.ps1                       -> mensaje automático con fecha
#   .\tools\publicar.ps1 "Arreglo del pellizco"
#
# Hace: compila el APK, lo copia a la raíz, guarda los cambios y los sube.
# GitHub Actions compila y publica el APK nuevo en la release "latest".

param(
    [string]$Mensaje = ""
)

$ErrorActionPreference = "Stop"
$raiz = Split-Path -Parent $PSScriptRoot
Set-Location $raiz

if (-not $Mensaje) {
    $Mensaje = "Actualización " + (Get-Date -Format "yyyy-MM-dd HH:mm")
}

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
& git commit -m $Mensaje
if ($LASTEXITCODE -ne 0) {
    Write-Host "No hay cambios nuevos para guardar." -ForegroundColor Yellow
}
& git push
if ($LASTEXITCODE -ne 0) {
    throw "No se pudo subir a GitHub."
}

Write-Host "Listo. GitHub Actions publicará el APK en la release 'latest'." -ForegroundColor Green
