@echo off
setlocal enabledelayedexpansion
rem ============================================================
rem  Green-bundle one-click launcher (Windows) - Task 45
rem  Java detection order:
rem    1) jre\ next to the bundle (portable JRE, no system install)
rem    2) %JAVA_HOME%\bin\java.exe
rem    3) common Windows JRE/JDK paths (Program Files\Java, C:\tools)
rem  Working directory = bundle root (parent of launcher\).
rem  Usage: double-click, or  start-eqparts.bat [--port 8765] [--no-tray]
rem ============================================================

cd /d "%~dp0.."

set "JAR=equipment-parts-transfer.jar"
set "JAVA_EXE="

if exist "jre\bin\java.exe" set "JAVA_EXE=jre\bin\java.exe"

if not defined JAVA_EXE if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"

if not defined JAVA_EXE (
  for %%D in ("C:\Program Files\Java" "C:\Program Files (x86)\Java" "C:\tools") do (
    if exist %%D (
      for /d %%J in (%%D\jdk*) do (
        if exist "%%~J\bin\java.exe" if not defined JAVA_EXE set "JAVA_EXE=%%~J\bin\java.exe"
      )
      for /d %%J in (%%D\jre*) do (
        if exist "%%~J\bin\java.exe" if not defined JAVA_EXE set "JAVA_EXE=%%~J\bin\java.exe"
      )
    )
  )
)

if not defined JAVA_EXE (
  echo [launcher] Java 17+ not found.
  echo [launcher] Put a portable JRE into the jre\ folder next to this bundle,
  echo [launcher] or set JAVA_HOME, then run this script again.
  pause
  exit /b 1
)

if not exist "%JAR%" (
  echo [launcher] %JAR% not found in the bundle root.
  pause
  exit /b 1
)

echo [launcher] Using %JAVA_EXE%
echo [launcher] Workbench: http://127.0.0.1:8765/  (Ctrl+C or close window to stop)
"%JAVA_EXE%" -jar "%JAR%" %*
endlocal