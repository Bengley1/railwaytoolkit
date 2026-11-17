@echo off
REM Build a small recording with the app's own recorder and check the GPX text it writes,
REM in particular that every pass over a place carries its own speed.
setlocal
set JAVA_HOME=%LOCALAPPDATA%\Programs\temurin-21
set OUT=%~dp0out-gpx
if exist "%OUT%" rmdir /s /q "%OUT%"
mkdir "%OUT%"
set APP=%~dp0..\..\app\src\main\java\uk\co\rg21\mileposts\mod
for /r "%~dp0stubs" %%f in (*.java) do set STUBS=!STUBS! "%%f"
"%JAVA_HOME%\bin\javac" -nowarn -d "%OUT%" "%APP%\GpxRecorder.java" "%~dp0src\GpxRecorderTest.java" "%~dp0stubs\android\util\Log.java" "%~dp0stubs\android\content\ContentValues.java" "%~dp0stubs\android\content\Context.java" "%~dp0stubs\android\content\ContentResolver.java" "%~dp0stubs\android\net\Uri.java" "%~dp0stubs\android\os\Environment.java" "%~dp0stubs\android\provider\MediaStore.java" "%~dp0stubs\android\provider\DocumentsContract.java" || exit /b 1
"%JAVA_HOME%\bin\java" -cp "%OUT%" GpxRecorderTest || exit /b 1
