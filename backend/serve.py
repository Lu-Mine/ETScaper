"""生产启动入口：单进程 uvicorn，监听地址与端口由环境变量控制。

用法：
    python serve.py                              # 127.0.0.1:8760，交给 Nginx 反代
    ETS_PORT=8760 ETS_HOST=0.0.0.0 python serve.py   # 直接对外（不推荐，见 DEPLOY.md）

必须单进程：任务表、登录态、TTS 缓存都在进程内存里。多 worker 会各存一份，
前端轮询到别的 worker 就查不到自己的任务，表现为「任务凭空消失」。
"""

from __future__ import annotations

import os

import uvicorn

HOST = os.environ.get("ETS_HOST", "127.0.0.1")
PORT = int(os.environ.get("ETS_PORT", "8760"))


def main() -> None:
    print(f"[serve] http://{HOST}:{PORT}", flush=True)
    uvicorn.run(
        "app:app",
        host=HOST,
        port=PORT,
        workers=1,
        proxy_headers=True,
        forwarded_allow_ips="127.0.0.1",
        log_level=os.environ.get("ETS_LOG_LEVEL", "info"),
    )


if __name__ == "__main__":
    main()
