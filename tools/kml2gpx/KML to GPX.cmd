@echo off
rem KML to GPX for Railway Toolkit. Double-click this file.
setlocal
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0KmlToGpx.ps1" %*
if errorlevel 1 pause
