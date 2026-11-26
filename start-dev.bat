@echo off
rem Dev server: reload on Python and frontend/index.html changes
rem Usage: start-dev.bat [port]   default 8761
setlocal
cd /d "%~dp0backend"
if exist ".env.local" for /f "usebackq tokens=1,* delims==" %%a in (".env.local") do set "%%a=%%b"

set "PORT=%~1"
if "%PORT%"=="" set "PORT=8761"

python dev.py %PORT%
