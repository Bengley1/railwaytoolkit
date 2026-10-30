@echo off
REM Build + sign + install the mod on the connected phone.
REM Usage: deploy-phone.cmd [-SkipBuild] [-Screenshot] [-Serial R5CXC3602QZ]
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0deploy-phone.ps1" %*
