"""e听说自动完成 —— 本地 Web 控制台后端。

启动：python -m uvicorn app:app --host 127.0.0.1 --port 8760

任务模型：每个「预览 / 自动完成」都是独立后台线程，任务表以 task_id 为键，
不做单例覆盖，因此可以同时跑多份作业；每个任务带自己的取消标记，终止只影响
自己。除试卷本身外不落盘任何内容，任务结果只存在内存里。
"""

from __future__ import annotations

import os
import threading
import time
import traceback
from typing import Any

from fastapi import FastAPI, HTTPException
from fastapi.responses import FileResponse, JSONResponse, Response
from pydantic import BaseModel

from ets100 import auth, client, engine, paper

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
STATE_PATH = os.path.join(BASE_DIR, "session.json")
FRONTEND = os.path.join(os.path.dirname(BASE_DIR), "frontend", "index.html")

app = FastAPI(title="e听说自动完成")

state = auth.AuthState.load(STATE_PATH)
homework_cache: dict[str, dict] = {}
task_store: dict[str, Any] = {}
TASK_HISTORY = 50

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
    tts: bool = True


# ---------------------------------------------------------------------------
# 任务
# ---------------------------------------------------------------------------


def _new_task(kind: str, homework: dict) -> str:
    task_id = f"{kind}-{homework['id']}-{os.urandom(3).hex()}"
    with _lock:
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
            "started_at": time.time(),
            "finished_at": None,
            "cancel": threading.Event(),
        }
        _prune_tasks()
    return task_id


def _prune_tasks() -> None:
    """只保留最近的 N 条已结束任务；调用方需持锁。"""
    finished = [
        task_id
        for task_id, task in task_store.items()
        if task["state"] not in ("running", "stopping")
    ]
    if len(finished) <= TASK_HISTORY:
        return
    finished.sort(key=lambda task_id: task_store[task_id]["started_at"])
    for task_id in finished[: len(finished) - TASK_HISTORY]:
        task_store.pop(task_id, None)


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


def _task_summary(task: dict) -> dict:
    return {key: value for key, value in task.items() if key != "cancel"}


def _finish(task_id: str, state_name: str, **fields) -> None:
    with _lock:
        task = task_store.get(task_id)
        if not task:
            return
        # 已经标记为终止的任务，不要被后续的 done/error 覆盖
        if task["state"] == "stopped" and state_name != "stopped":
            fields.pop("label", None)
            task.update(state="stopped", **fields)
            task["finished_at"] = task.get("finished_at") or time.time()
            return
        task.update(state=state_name, **fields)
        task["finished_at"] = time.time()


def _run_parse(task_id: str, homework: dict, cancel: threading.Event) -> None:
    try:
        eng = engine.AutoCompleteEngine(state, STATE_PATH, cancel=cancel)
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
        _finish(task_id, "done", progress=100, label="解析完成", result=payload)
    except engine.TaskCancelled as exc:
        _finish(task_id, "stopped", label=str(exc))
    except Exception as exc:  # noqa: BLE001
        _finish(task_id, "error", error=str(exc), label="解析失败")
        traceback.print_exc()


def _run_auto(task_id: str, homework: dict, ratio: float, use_tts: bool, cancel: threading.Event) -> None:
    try:
        eng = engine.AutoCompleteEngine(state, STATE_PATH, cancel=cancel, use_tts=use_tts)
        result = eng.run(homework, target_ratio=ratio, on_stage=_stage_callback(task_id))
        _finish(task_id, "done", progress=100, label="提交完成", result=result)
    except engine.TaskCancelled as exc:
        _finish(
            task_id,
            "stopped",
            label=str(exc),
            error=str(exc),
            result={"cancelled": True, **(exc.payload or {})},
        )
    except Exception as exc:  # noqa: BLE001
        _finish(task_id, "error", error=str(exc), label="执行失败")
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
        "selected_ecard_id": state.selected_ecard_id,
        "device_code": state.device_code,
    }


@app.post("/api/login")
def api_login(payload: LoginPayload) -> dict:
    global state
    phone = payload.phone.strip()
    password = payload.password
    if not phone or not password:
        raise HTTPException(400, "手机号和密码都不能为空")

    with auth.token_guard():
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
    with auth.token_guard():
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
    with auth.token_guard():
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
    cancel = task_store[task_id]["cancel"]
    threading.Thread(target=_run_parse, args=(task_id, homework, cancel), daemon=True).start()
    return {"task_id": task_id}


@app.post("/api/auto")
def api_auto(payload: AutoPayload) -> dict:
    if not state.token:
        raise HTTPException(401, "请先登录")
    homework = _require_homework(payload.homework_id)
    ratio = max(0.1, min(payload.ratio, 0.95))
    task_id = _new_task("auto", homework)
    cancel = task_store[task_id]["cancel"]
    threading.Thread(
        target=_run_auto,
        args=(task_id, homework, ratio, bool(payload.tts), cancel),
        daemon=True,
    ).start()
    return {"task_id": task_id}


@app.get("/api/task")
def api_task(task_id: str | None = None) -> dict:
    with _lock:
        if task_id:
            task = task_store.get(task_id)
            if task is None:
                raise HTTPException(404, "任务不存在")
            return _task_summary(task)
        if not task_store:
            return {"state": "idle"}
        latest = max(task_store.values(), key=lambda item: item["started_at"])
        return _task_summary(latest)


@app.get("/api/tasks")
def api_tasks() -> dict:
    with _lock:
        items = sorted(task_store.values(), key=lambda item: item["started_at"])
        running = sum(1 for item in items if item["state"] in ("running", "stopping"))
        return {"tasks": [_task_summary(item) for item in items], "running": running}


@app.post("/api/stop")
def api_stop(task_id: str | None = None) -> dict:
    """终止指定任务；不传 task_id 时终止所有在跑的任务。"""
    stopped: list[str] = []
    with _lock:
        if task_id:
            task = task_store.get(task_id)
            if task is None:
                raise HTTPException(404, "任务不存在")
            targets = [task]
        else:
            targets = list(task_store.values())
        for task in targets:
            if task["state"] in ("running", "stopping"):
                task["cancel"].set()
                if task["state"] == "running":
                    task["state"] = "stopping"
                    task["label"] = "正在终止…"
                stopped.append(task["id"])
    return {"ok": True, "stopped": stopped}


# ---------------------------------------------------------------------------
# 导出
# ---------------------------------------------------------------------------


def _fmt(value) -> str:
    if value is None:
        return "—"
    try:
        number = float(value)
    except (TypeError, ValueError):
        return str(value)
    return str(int(number)) if number == int(number) else f"{number:.2f}".rstrip("0").rstrip(".")


def _export_parse(task: dict) -> str:
    result = task.get("result") or {}
    diagnostics = result.get("diagnostics") or {}
    lines = [
        f"作业：{task.get('homework_name') or ''}",
        f"地区：{result.get('region') or '通用'} · 卷面 {_fmt(result.get('total_score'))} 分 · "
        f"{result.get('question_count') or 0} 题",
        f"导出时间：{time.strftime('%Y-%m-%d %H:%M:%S')}",
    ]
    if diagnostics.get("summary"):
        lines.append(f"解析核对：{diagnostics['summary']}")
    if diagnostics.get("unparsed_packages"):
        lines.append(f"未产出题目的资源包：{'、'.join(diagnostics['unparsed_packages'])}")
    lines.append("")

    sections: list[str] = []
    current = None
    for question in result.get("questions") or []:
        caption = question.get("type_name") or question.get("category") or "题目"
        if caption != current:
            current = caption
            sections.append(caption)
            lines.append(f"== {caption} ==")
        number = int(question.get("order", 0)) + 1
        lines.append(f"{number}. ({_fmt(question.get('point'))} 分) {question.get('question_text') or ''}".rstrip())
        options = question.get("options") or []
        if options:
            lines.append("   " + "   ".join(str(option) for option in options))
        if question.get("choose"):
            lines.append(f"   答案：{question['choose']}")
        answers = question.get("answers") or []
        if answers:
            lines.append("   参考：" + " / ".join(str(answer) for answer in answers))
        lines.append("")
    return "\n".join(lines)


def _export_auto(task: dict) -> str:
    result = task.get("result") or {}
    if result.get("cancelled"):
        return (
            f"作业：{task.get('homework_name') or ''}\n"
            f"状态：已终止（已提交 {result.get('synced', 0)}/{result.get('total', 0)} 题，"
            f"未上报总分）\n"
        )
    lines = [
        f"作业：{task.get('homework_name') or ''}",
        f"上报成绩：{_fmt(result.get('score'))} / {_fmt(result.get('max_score'))}"
        f"（得分率 {(float(result.get('score_rate') or 0) * 100):.1f}%）",
        f"官方回读：{_fmt(result.get('official_point'))} · 用时 {result.get('use_time')} 秒",
        f"完成时间：{result.get('completed_at') or ''}",
    ]
    tts_info = result.get("tts") or {}
    if tts_info:
        lines.append(
            f"语音合成：生成 {tts_info.get('generated', 0)} 条 · 回退静音 {tts_info.get('fallback', 0)} 条"
        )
    lines.append("")
    lines.append("#\t题型\t题干\t得分\t满分\tISE")
    for row in result.get("question_results") or []:
        lines.append(
            f"{row.get('order')}\t{row.get('type_name')}\t{row.get('text')}\t"
            f"{_fmt(row.get('awarded_score'))}\t{_fmt(row.get('max_score'))}\t{_fmt(row.get('ise_score'))}"
        )
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# 开发辅助（只在 dev.py 启动时注册，生产运行没有这个路由）
# ---------------------------------------------------------------------------

DEV_MODE = os.environ.get("ETS_DEV") == "1"

if DEV_MODE:

    @app.get("/api/dev/revision")
    def api_dev_revision() -> dict:
        """前端文件的修改时间戳；页面轮询到变化就自动刷新。"""
        try:
            return {"rev": os.stat(FRONTEND).st_mtime_ns}
        except OSError:
            return {"rev": 0}

    @app.get("/api/dev/info")
    def api_dev_info() -> dict:
        return {
            "dev": True,
            "tts": engine.tts.available() if hasattr(engine, "tts") else False,
            "frontend": FRONTEND,
        }


@app.get("/api/export")
def api_export(task_id: str) -> Response:
    with _lock:
        task = task_store.get(task_id)
        if task is None:
            raise HTTPException(404, "任务不存在")
        if task["state"] not in ("done", "stopped"):
            raise HTTPException(409, "任务还没结束，无法导出")
        snapshot = _task_summary(task)

    if snapshot.get("kind") == "auto":
        body = _export_auto(snapshot)
    else:
        body = _export_parse(snapshot)

    name = f"{snapshot.get('homework_name') or '作业'}-{'提交结果' if snapshot.get('kind') == 'auto' else '题目与答案'}.txt"
    ascii_name = "ets100-export.txt"
    from urllib.parse import quote

    disposition = (
        f"attachment; filename=\"{ascii_name}\"; filename*=UTF-8''{quote(name)}"
    )
    return Response(
        content=body.encode("utf-8-sig"),
        media_type="text/plain; charset=utf-8",
        headers={"Content-Disposition": disposition},
    )
