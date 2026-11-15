"""e听说自动完成 —— 本地 Web 控制台后端。

启动：python -m uvicorn app:app --host 127.0.0.1 --port 8760
"""

from __future__ import annotations

import os
import threading
import traceback
from typing import Any

from fastapi import FastAPI, HTTPException
from fastapi.responses import FileResponse, JSONResponse
from pydantic import BaseModel

from ets100 import auth, client, engine, paper

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
STATE_PATH = os.path.join(BASE_DIR, "session.json")
FRONTEND = os.path.join(os.path.dirname(BASE_DIR), "frontend", "index.html")

app = FastAPI(title="e听说自动完成")

state = auth.AuthState.load(STATE_PATH)
homework_cache: dict[str, dict] = {}
task_store: dict[str, Any] = {}

_lock = threading.Lock()


# ---------------------------------------------------------------------------
# 数据模型
# ---------------------------------------------------------------------------


class LoginPayload(BaseModel):
    phone: str
    password: str
    sms_code: str | None = None


class ParsePayload(BaseModel):
    homework_id: str
    status: str = auth.STATUS_CURRENT


class AutoPayload(BaseModel):
    homework_id: str
    status: str = auth.STATUS_CURRENT
    ratio: float = 0.95

# ---------------------------------------------------------------------------
# 任务
# ---------------------------------------------------------------------------


def _new_task(kind: str, homework: dict) -> str:
    task_id = f"{kind}-{homework['id']}-{os.urandom(4).hex()}"
    with _lock:
        task_store.clear()
        task_store[task_id] = {
            "id": task_id,
            "kind": kind,
            "state": "running",
            "step": 0,
            "progress": 0,
            "label": "准备中...",
            "current": 0,
            "total": 0,
            "homework_id": homework["id"],
            "homework_name": homework.get("name") or "",
            "result": None,
            "error": None,
        }
    return task_id


def _update_task(task_id: str, **fields) -> None:
    with _lock:
        task = task_store.get(task_id)
        if task:
            task.update(fields)


def _stage_callback(task_id: str):
    def on_stage(step: int, progress: int, label: str, current: int, total: int) -> None:
        _update_task(
            task_id,
            step=step,
            progress=progress,
            label=label,
            current=current,
            total=total,
        )

    return on_stage


def _run_parse(task_id: str, homework: dict) -> None:
    try:
        eng = engine.AutoCompleteEngine(state, STATE_PATH)
        result = eng.download_paper(homework)
        payload = {
            "region": result.region,
            "total_score": result.total_score,
            "question_count": len(result.questions),
            "diagnostics": eng.diagnostics,
            "questions": [
                {
                    "order": q.order,
                    "type_name": q.type_name,
                    "category": q.category,
                    "question_text": q.question_text,
                    "answers": q.answers,
                    "choose": q.choose,
                    "options": q.options,
                    "point": q.point,
                    "entity_id": q.entity_id,
                    "is_choose": q.is_choose,
                    "is_oral": q.is_oral,
                }
                for q in result.questions
            ],
        }
        _update_task(task_id, state="done", progress=100, label="解析完成", result=payload)
    except Exception as exc:  # noqa: BLE001
        _update_task(task_id, state="error", error=str(exc), label="解析失败")
        traceback.print_exc()


def _run_auto(task_id: str, homework: dict, ratio: float) -> None:
    try:
        eng = engine.AutoCompleteEngine(state, STATE_PATH)
        result = eng.run(homework, target_ratio=ratio, on_stage=_stage_callback(task_id))
        _update_task(task_id, state="done", progress=100, label="提交完成", result=result)
    except Exception as exc:  # noqa: BLE001
        _update_task(task_id, state="error", error=str(exc), label="执行失败")
        traceback.print_exc()


# ---------------------------------------------------------------------------
# 路由
# ---------------------------------------------------------------------------


@app.get("/")
def index() -> FileResponse:
    if not os.path.exists(FRONTEND):
        raise HTTPException(500, "前端页面缺失")
    return FileResponse(FRONTEND)


@app.get("/api/state")
def api_state() -> dict:
    accounts = state.accounts or []
    return {
        "logged_in": bool(state.token and state.parent_account_id),
        "phone": state.phone,
        "parent_account_id": state.parent_account_id,
        "accounts": accounts,
        "device_code": state.device_code,
    }


@app.post("/api/login")
def api_login(payload: LoginPayload) -> dict:
    global state
    phone = payload.phone.strip()
    password = payload.password
    if not phone or not password:
        raise HTTPException(400, "手机号和密码都不能为空")

    try:
        token = auth.login_with_fallback(
            phone, password, state.device_code, payload.sms_code
        )
    except client.SmsVerificationRequired as exc:
        return JSONResponse(
            status_code=428,
            content={"need_sms": True, "message": str(exc)},
        )
    except client.Ets100Error as exc:
        raise HTTPException(400, str(exc)) from exc

    try:
        selection = auth.get_ecard_selection(token, state.selected_ecard_id or None)
    except client.Ets100Error as exc:
        raise HTTPException(400, f"获取账号信息失败：{exc}") from exc

    state.token = token
    state.phone = phone
    state.password = password
    state.parent_account_id = selection["parent_account_id"]
    state.selected_ecard_id = selection["selected"]["id"]
    state.accounts = selection["accounts"]
    state.save(STATE_PATH)

    return {
        "ok": True,
        "selected": selection["selected"],
        "accounts": selection["accounts"],
    }


@app.post("/api/logout")
def api_logout() -> dict:
    global state
    state.token = ""
    state.parent_account_id = ""
    state.password = ""
    state.accounts = []
    state.save(STATE_PATH)
    homework_cache.clear()
    return {"ok": True}


@app.get("/api/homeworks")
def api_homeworks(status: str = auth.STATUS_CURRENT) -> dict:
    if not (state.token and state.parent_account_id):
        raise HTTPException(401, "请先登录")
    try:
        result = auth.get_homework_list(state.token, state.parent_account_id, status)
    except client.TokenExpired:
        _refresh_login()
        result = auth.get_homework_list(state.token, state.parent_account_id, status)
    except client.Ets100Error as exc:
        raise HTTPException(400, str(exc)) from exc

    base_url = result["base_url"]
    for homework in result["homeworks"]:
        homework["base_url"] = base_url
        homework_cache[homework["id"]] = homework
    return {"base_url": base_url, "homeworks": result["homeworks"]}


def _refresh_login() -> None:
    global state
    if not (state.phone and state.password):
        raise HTTPException(401, "登录态已失效，请重新登录")
    token = auth.login_with_fallback(state.phone, state.password, state.device_code)
    state.token = token
    state.save(STATE_PATH)


def _require_homework(homework_id: str) -> dict:
    homework = homework_cache.get(homework_id)
    if homework is None:
        raise HTTPException(400, "作业信息已过期，请刷新作业列表")
    return homework


@app.post("/api/parse")
def api_parse(payload: ParsePayload) -> dict:
    if not state.token:
        raise HTTPException(401, "请先登录")
    homework = _require_homework(payload.homework_id)
    task_id = _new_task("parse", homework)
    threading.Thread(target=_run_parse, args=(task_id, homework), daemon=True).start()
    return {"task_id": task_id}


@app.post("/api/auto")
def api_auto(payload: AutoPayload) -> dict:
    if not state.token:
        raise HTTPException(401, "请先登录")
    homework = _require_homework(payload.homework_id)
    ratio = max(0.1, min(payload.ratio, 0.95))
    task_id = _new_task("auto", homework)
    threading.Thread(
        target=_run_auto, args=(task_id, homework, ratio), daemon=True
    ).start()
    return {"task_id": task_id}


@app.get("/api/task")
def api_task(task_id: str | None = None) -> dict:
    with _lock:
        if task_id:
            task = task_store.get(task_id)
            if task is None:
                raise HTTPException(404, "任务不存在")
            return dict(task)
        if not task_store:
            return {"state": "idle"}
        return dict(next(reversed(task_store.values())))


@app.post("/api/stop")
def api_stop() -> dict:
    with _lock:
        for task in task_store.values():
            if task["state"] == "running":
                task["state"] = "stopped"
                task["label"] = "已终止"
    return {"ok": True}
