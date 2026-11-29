@echo off
setlocal
if not exist "%~dp0NeoForge.exe" goto incomplete
if not exist "%~dp0app\neo.jar" goto incomplete
if not exist "%~dp0runtime\bin\server\jvm.dll" goto incomplete
if not exist "%~dp0res\" goto incomplete
if /i "%~1"=="--check" (
    echo NeoForge launcher, game files and bundled runtime are present.
    exit /b 0
)
start "" /D "%~dp0." "%~dp0NeoForge.exe"
exit /b %errorlevel%

:incomplete
echo Extract the entire NeoForge ZIP before running this command.
if /i not "%~1"=="--check" pause
exit /b 1
