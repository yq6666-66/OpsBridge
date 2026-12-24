@echo off
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0demo.ps1" -V3 -Port 18120 %*
if errorlevel 1 pause
