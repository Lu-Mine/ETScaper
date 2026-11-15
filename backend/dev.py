"""开发服务器：Python 改动自动重载，前端改动自动刷新浏览器。

用法：python dev.py [端口]        默认 8761

两件事分开做，因为可靠性不同：

1. **Python 重载**交给 uvicorn 的 `--reload`。命令行不能传 `--reload-include "*.py"`：
   reload 模式下 uvicorn 用 `sys.argv` 重建子进程命令行，`*.py` 这种不含空格的参数
   不会重新加引号，Windows 再解析时被当作通配符展开成目录里的文件名，click 就多收
   一个位置参数报「Got unexpected extra argument」。用 API 传列表绕开这一层。
2. **前端刷新**不用 reload 的多目录监视（实测平级 backend/frontend 两个根时
   frontend 的事件进不来），改成页面自己轮询 `/api/dev/revision`：dev.py 设好
   `ETS_DEV=1`，app 里注册这个只读路由，页面发现 mtime 变了就 reload 自己。
"""

from __future__ import annotations

import os
import sys

import uvicorn

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)


def main() -> None:
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8761
    os.environ["ETS_DEV"] = "1"
    print(f"[dev] http://127.0.0.1:{port}", flush=True)
    uvicorn.run(
        "app:app",
        host="127.0.0.1",
        port=port,
        reload=True,
        reload_dirs=[ROOT],
        reload_includes=["*.py"],
        reload_excludes=[".git/*", "__pycache__", "*.pyc"],
        log_level="info",
    )


if __name__ == "__main__":
    main()
