@echo off
REM Decode the shipped track detail asset with the app's own parser, and check that a
REM truncated file and a foreign file are refused rather than crashing.
setlocal
set JAVA_HOME=%LOCALAPPDATA%\Programs\temurin-21
set OUT=%~dp0out
if exist "%OUT%" rmdir /s /q "%OUT%"
mkdir "%OUT%"
set APP=%~dp0..\..\app\src\main\java\uk\co\rg21\mileposts\mod
"%JAVA_HOME%\bin\javac" -d "%OUT%" "%APP%\TrackDetail.java" "%~dp0stubs\android\util\Log.java" "%~dp0stubs\android\content\res\AssetManager.java" "%~dp0src\TrackDetailTest.java" || exit /b 1
set ASSET=%~dp0..\..\app\src\main\assets\trackdetail_gb.bin
"%JAVA_HOME%\bin\java" -cp "%OUT%" uk.co.rg21.mileposts.mod.TrackDetailTest "%ASSET%" 371200 354600 1200 || exit /b 1
"%JAVA_HOME%\bin\java" -cp "%OUT%" uk.co.rg21.mileposts.mod.TrackDetailTest "%~dp0damaged.bin" 371200 354600 1200 expect-fail || exit /b 1
echo OK