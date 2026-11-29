@echo off
setlocal
rem Keep Windows PowerShell's module resolution independent of the calling shell.
set "PSModulePath="
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0Copy Decks.ps1" %*
set "deck_copy_status=%errorlevel%"
if "%~1"=="" pause
exit /b %deck_copy_status%
