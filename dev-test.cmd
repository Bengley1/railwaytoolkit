@echo off
REM Dev loop wrapper: builds, installs and positions the app on the local emulator.
REM Usage: dev-test.cmd [-SkipBuild] [-Headless] [-Simulate] [-Screenshot] [-Lat x] [-Lon y]
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0dev-test.ps1" %*
