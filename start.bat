@echo off
chcp 65001 >nul
cd /d "%~dp0backend"
if exist ".env.local" for /f "usebackq tokens=1,* delims==" %%a in (".env.local") do set "%%a=%%b"
if "%ETS100_SECRET_KEY%"=="" (
  echo [错误] 未设置 ETS100_SECRET_KEY。
  echo 请在 backend\.env.local 中写入 ETS100_SECRET_KEY=你的密钥，或先 set 该环境变量。
  pause
  exit /b 1
)
echo 正在启动 e听说自动完成控制台...
echo 打开浏览器访问 http://127.0.0.1:8760
python -m uvicorn app:app --host 127.0.0.1 --port 8760
