@echo off
chcp 65001 >nul
cd /d "%~dp0backend"
echo 正在启动 e听说自动完成控制台...
echo 打开浏览器访问 http://127.0.0.1:8760
python -m uvicorn app:app --host 127.0.0.1 --port 8760
