"""e听说自动完成 —— 本地 Web 控制台后端。

启动：python -m uvicorn app:app --host 127.0.0.1 --port 8760

会话与任务模型：
1. 多用户会话隔离：每个浏览器通过 `ets_sid` Cookie（或 `X-Session-Id` 头）拥有独立的
   `UserSession` 与持久化凭据文件（`sessions/{sid}.json`），不同用户可同时使用。
2. 单账号单任务互斥：同一个 ETS 账号同一时间只允许运行 1 个解析或自动完成任务，
   防止官方客户端或同账号并发请求互踩。
3. 零静默云端请求（防顶号）：页面加载、切换标签、点选缓存作业均只读取本地会话缓存；
   任何可能触网或刷新登录态（顶号）的操作均需由前端显式触发或经用户确认。
"""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor, as_completed
from collections import OrderedDict
from datetime import datetime
import functools
import hashlib
import hmac
import inspect
import json
import os
import re
import shutil
import sys
import threading
import time
import traceback
from dataclasses import dataclass, field
from typing import Any, Callable

from fastapi import FastAPI, HTTPException, Request, Response
from fastapi.responses import FileResponse, JSONResponse
from pydantic import BaseModel

from ets100 import auth, client, engine, scoring

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
STATE_PATH = os.path.join(BASE_DIR, "session.json")
SESSIONS_DIR = os.path.join(BASE_DIR, "sessions")
FRONTEND = os.path.join(os.path.dirname(BASE_DIR), "frontend", "index.html")

SESSION_COOKIE = "ets_sid"
DEFAULT_SID = "default"
_SID_RE = re.compile(r"^[a-zA-Z0-9_-]{4,64}$")
_site_password_env = os.environ.get("ETSCAPER_SITE_PASSWORD", "")
if _site_password_env:
    SITE_PASSWORD = _site_password_env
else:
    # 不内置默认口令：未配置时每次启动生成临时密码并打印到控制台
    SITE_PASSWORD = os.urandom(9).hex()
    print(f"[ETScape] 未设置 ETSCAPER_SITE_PASSWORD，本次运行临时密码：{SITE_PASSWORD}")

app = FastAPI(title="e听说自动完成")

# 保留模块级对象以兼容原有单机测试（tests_api / tests_features）；拒绝落盘任何登录信息
state = auth.AuthState(device_code=auth.generate_device_code())
homework_cache: dict[str, dict] = {}
task_store: dict[str, Any] = {}
TASK_HISTORY = 50

_lock = threading.Lock()
_sessions_lock = threading.RLock()

# 全局任务闸门：同时最多 TASK_CONCURRENCY_LIMIT 个任务真正运行，其余按到达顺序排队。
# 每个任务在下载阶段都要占住一整份资源包的内存，限量运行是防止多个会话在同一进程里
# 把这台 1.6 GB 的机器打进 swap 抖动的主要手段。默认 3，可用环境变量调整。
TASK_CONCURRENCY_LIMIT = max(1, int(os.environ.get("ETSCAPER_MAX_CONCURRENT_TASKS") or 3))


class _TaskSlots:
    """带排队播报的计数信号量：最多 limit 个任务同时运行。"""

    def __init__(self, limit: int) -> None:
        self._limit = max(1, int(limit))
        self._cond = threading.Condition()
        self._running = 0
        self._waiting = 0

    def acquire(self, cancel=None, on_wait=None) -> bool:
        with self._cond:
            self._waiting += 1
            try:
                while self._running >= self._limit:
                    if cancel is not None and cancel.is_set():
                        return False
                    if on_wait is not None:
                        on_wait(self._waiting, self._running, self._limit)
                    self._cond.wait(0.5)
            finally:
                self._waiting -= 1
            self._running += 1
            return True

    def release(self) -> None:
        with self._cond:
            if self._running > 0:
                self._running -= 1
            self._cond.notify_all()

    def snapshot(self) -> dict:
        with self._cond:
            return {"limit": self._limit, "running": self._running, "waiting": self._waiting}


_task_slots = _TaskSlots(TASK_CONCURRENCY_LIMIT)

# 解析结果缓存：按内容指纹存 blob，按 homework_id 建索引。
# 同一份卷子只存一份，班里任何一台机器/任何一个学生都能命中。
PARSED_CACHE_DIR = os.environ.get("ETSCAPER_PARSED_DIR") or "/var/cache/etscaper/parsed"

_cache_warn_lock = threading.Lock()
_cache_warn_count = 0


def _warn_cache(message: str) -> None:
    """缓存层异常写进 stderr（uvicorn 收进 etscaper-app-error.log），带节流。"""
    global _cache_warn_count
    with _cache_warn_lock:
        _cache_warn_count += 1
        count = _cache_warn_count
    if count in (1, 2, 5) or count % 100 == 0:
        print("[parsed-cache] %s（累计 %d 次）" % (message, count),
              file=sys.stderr, flush=True)


def _content_fingerprint(homework: dict) -> str:
    """资源包 URL 的指纹。

    CDN 上的资源包文件名就是 32 位 MD5（内容寻址），同一份卷子必然相同，
    所以指纹可以跨班级复用；老师重新发布同一 homework_id 时指纹会变，
    旧的 id->指纹 映射因此自动失效。

    拿不到任何资源包 URL 时按作业 id 退化，否则所有空内容的作业会算出同一个
    指纹，互相把对方的解析结果当成自己的。
    """
    urls = sorted(str(c.get("url") or "") for c in (homework.get("contents") or []))
    parts = [u for u in urls if u]
    template = str((homework.get("template") or {}).get("url") or "")
    if template:
        parts.append(template)
    if not parts:
        seed = "id:%s" % (homework.get("id") or "")
        return "id:" + hashlib.sha1(seed.encode("utf-8")).hexdigest()
    parts.append(str(homework.get("engine_area") or ""))
    return hashlib.sha1("\n".join(parts).encode("utf-8")).hexdigest()


class _ParsedStore:
    """解析结果缓存。

    三种命中路径：
    - 同班同学：homework_id 与指纹都对上，一次间接命中
    - 别班用过同一份卷子：指纹直接命中，顺手补上本班映射
    - 老师重发了同一 homework_id：指纹变了，旧映射不再匹配，自动重解析
    """

    def __init__(
        self, root: str, max_memory_items: int = 24, max_disk_items: int = 2000
    ) -> None:
        self._root = root
        self._blob_dir = os.path.join(root, "blobs")
        self._index_path = os.path.join(root, "index.json")
        self._lock = threading.Lock()
        self._mem: OrderedDict[str, dict] = OrderedDict()
        self._index: dict[str, dict] = {}
        self._inflight: dict[str, threading.Event] = {}
        self._max_items = max(1, int(max_memory_items))
        self._max_disk_items = max(50, int(max_disk_items))
        # 索引快照：/api/tasks 每秒都要问「哪些卷已解析」，不能每次都复制整张表。
        self._known: frozenset | None = None

    # ---- 基础设施 ----
    def _ensure_dirs(self) -> None:
        try:
            os.makedirs(self._blob_dir, exist_ok=True)
        except OSError:
            pass

    def _blob_path(self, fingerprint: str) -> str:
        return os.path.join(self._blob_dir, "%s.json" % fingerprint)

    def load(self) -> None:
        self._ensure_dirs()
        try:
            with open(self._index_path, "r", encoding="utf-8") as fh:
                data = json.load(fh)
        except (OSError, ValueError):
            return
        if not isinstance(data, dict):
            return
        with self._lock:
            self._index = {
                str(k): v for k, v in data.items() if isinstance(v, dict)
            }

    def _save_index_locked(self) -> None:
        self._known = None
        self._ensure_dirs()
        tmp = self._index_path + ".tmp"
        try:
            with open(tmp, "w", encoding="utf-8") as fh:
                json.dump(self._index, fh, ensure_ascii=False)
            os.replace(tmp, self._index_path)
        except OSError:
            pass

    def _load_blob(self, fingerprint: str):
        if not fingerprint:
            return None
        with self._lock:
            hit = self._mem.get(fingerprint)
            if hit is not None:
                self._mem.move_to_end(fingerprint)
                return hit
        try:
            with open(self._blob_path(fingerprint), "r", encoding="utf-8") as fh:
                payload = json.load(fh)
        except (OSError, ValueError):
            return None
        if not isinstance(payload, dict):
            return None
        with self._lock:
            self._mem[fingerprint] = payload
            self._mem.move_to_end(fingerprint)
            while len(self._mem) > self._max_items:
                self._mem.popitem(last=False)
        return payload

    # ---- 查询 ----
    def has(self, homework: dict) -> bool:
        hid = str(homework.get("id") or "")
        fp = _content_fingerprint(homework)
        with self._lock:
            entry = self._index.get(hid) if hid else None
            if entry is not None and entry.get("fingerprint") == fp:
                return True
            if fp in self._mem:
                return True
        return os.path.exists(self._blob_path(fp))

    def get(self, homework: dict):
        hid = str(homework.get("id") or "")
        fp = _content_fingerprint(homework)
        with self._lock:
            entry = self._index.get(hid) if hid else None
            mapped = entry.get("fingerprint") if entry else None
        if mapped == fp:
            payload = self._load_blob(fp)
            if payload is not None:
                return payload
        payload = self._load_blob(fp)
        if payload is None:
            return None
        if hid:
            with self._lock:
                self._index[hid] = {
                    "fingerprint": fp,
                    "name": str(homework.get("name") or ""),
                    "saved_at": time.time(),
                }
                self._save_index_locked()
        return payload

    def get_by_id(self, homework_id: str):
        with self._lock:
            entry = self._index.get(str(homework_id))
        if not entry:
            return None
        return self._load_blob(str(entry.get("fingerprint") or ""))

    def known_ids(self) -> frozenset:
        """索引快照。索引变更时失效重建，轮询接口直接复用同一个不可变集合。"""
        with self._lock:
            if self._known is None:
                self._known = frozenset(self._index.keys())
            return self._known

    def stats(self) -> dict:
        with self._lock:
            return {"indexed": len(self._index), "memory_items": len(self._mem),
                    "inflight": len(self._inflight), "root": self._root}

    # ---- 写入 ----
    def _evict_locked(self) -> None:
        """索引超上限时按 saved_at 淘汰最旧的一批，连同没人再引用的 blob 一起删。"""
        overflow = len(self._index) - self._max_disk_items
        if overflow <= 0:
            return
        victims = sorted(
            self._index.items(),
            key=lambda kv: float((kv[1] or {}).get("saved_at") or 0),
        )[:overflow]
        for hid, entry in victims:
            fp = str((entry or {}).get("fingerprint") or "")
            self._index.pop(hid, None)
            if not fp:
                continue
            still_used = any(
                isinstance(other, dict) and str(other.get("fingerprint") or "") == fp
                for other in self._index.values()
            )
            if still_used:
                continue
            self._mem.pop(fp, None)
            try:
                os.remove(self._blob_path(fp))
            except OSError:
                pass

    def put(self, homework: dict, payload: dict) -> str:
        hid = str(homework.get("id") or "")
        fp = _content_fingerprint(homework)
        self._ensure_dirs()
        tmp = self._blob_path(fp) + ".tmp"
        try:
            with open(tmp, "w", encoding="utf-8") as fh:
                json.dump(payload, fh, ensure_ascii=False)
            os.replace(tmp, self._blob_path(fp))
        except (OSError, ValueError, TypeError) as exc:
            _warn_cache("解析结果落盘失败：%s" % exc)
            try:
                os.remove(tmp)
            except OSError:
                pass
        with self._lock:
            self._mem[fp] = payload
            self._mem.move_to_end(fp)
            while len(self._mem) > self._max_items:
                self._mem.popitem(last=False)
            if hid:
                self._index[hid] = {
                    "fingerprint": fp,
                    "name": str(homework.get("name") or ""),
                    "saved_at": time.time(),
                }
                self._evict_locked()
                self._save_index_locked()
        return fp

    # ---- 单飞：同一份内容只允许一个任务真正下载解析 ----
    def begin(self, homework: dict):
        fp = _content_fingerprint(homework)
        with self._lock:
            existing = self._inflight.get(fp)
            if existing is not None:
                return None, existing
            token = threading.Event()
            self._inflight[fp] = token
            return token, None

    def release(self, token) -> None:
        if token is None:
            return
        with self._lock:
            for key, value in list(self._inflight.items()):
                if value is token:
                    del self._inflight[key]
                    break
        token.set()


_parsed_store = _ParsedStore(PARSED_CACHE_DIR)
_parsed_store.load()


def _remember_parsed(sess: "UserSession", homework: dict) -> None:
    hid = str(homework.get("id") or "")
    if hid:
        sess.parsed_cache[hid] = _content_fingerprint(homework)


def _visible_parsed_ids(sess: "UserSession") -> list:
    """该会话可见的、已经解析好的作业 id（含别班学生跑出来的结果）。"""
    known = _parsed_store.known_ids()
    ids = {hid for hid in sess.homework_cache if hid in known}
    ids.update(sess.parsed_cache.keys())
    return list(ids)



def _queue_reporter(task_id: str):
    def on_wait(waiting: int, running: int, limit: int) -> None:
        _update_task(
            task_id,
            label=f"排队中…（已有 {running}/{limit} 个任务在运行，前面还有 {waiting} 个）",
        )

    return on_wait


def _limit_concurrency(func):
    """任务线程入口：拿到并发名额才执行，超出的按到达顺序排队。"""

    @functools.wraps(func)
    def wrapper(task_id: str, *args, **kwargs):
        cancel = None
        try:
            bound = inspect.signature(func).bind_partial(task_id, *args, **kwargs)
            cancel = bound.arguments.get("cancel")
        except TypeError:
            cancel = None
        if not _task_slots.acquire(cancel, _queue_reporter(task_id)):
            _finish(task_id, "stopped", label="排队时已取消")
            return None
        try:
            return func(task_id, *args, **kwargs)
        finally:
            _task_slots.release()

    return wrapper


@dataclass
class UserSession:
    sid: str
    state: auth.AuthState
    state_path: str
    homework_cache: dict[str, dict] = field(default_factory=dict)
    homework_lists: dict[str, list[dict]] = field(default_factory=dict)
    homework_synced_at: dict[str, float] = field(default_factory=dict)
    parsed_cache: dict[str, str] = field(default_factory=dict)  # homework_id -> 内容指纹
    last_auto_cache: dict[str, dict] = field(default_factory=dict)


_sessions: dict[str, UserSession] = {}


def _get_default_session() -> UserSession:
    with _sessions_lock:
        sess = _sessions.get(DEFAULT_SID)
        if sess is None:
            sess = UserSession(
                sid=DEFAULT_SID,
                state=state,
                state_path="",
                homework_cache=homework_cache,
            )
            _sessions[DEFAULT_SID] = sess
        else:
            sess.state = state
            sess.homework_cache = homework_cache
        return sess


def _get_or_create_session(sid: str) -> UserSession:
    if sid == DEFAULT_SID:
        return _get_default_session()
    with _sessions_lock:
        sess = _sessions.get(sid)
        if sess is None:
            sess = UserSession(
                sid=sid,
                state=auth.AuthState(device_code=auth.generate_device_code()),
                state_path="",
            )
            _sessions[sid] = sess
        return sess


def _resolve_session(
    request: Request | None, response: Response | None = None
) -> UserSession:
    if request is None:
        return _get_default_session()

    header_sid = (request.headers.get("x-session-id") or "").strip()
    cookie_sid = (request.cookies.get(SESSION_COOKIE) or "").strip()
    candidate = header_sid or cookie_sid

    if candidate and _SID_RE.match(candidate):
        sess = _get_or_create_session(candidate)
        if (
            response is not None
            and candidate != DEFAULT_SID
            and cookie_sid != candidate
        ):
            response.set_cookie(
                SESSION_COOKIE,
                candidate,
                httponly=True,
                samesite="lax",
            )
        return sess

    ua = (request.headers.get("user-agent") or "").lower()
    if ua.startswith("testclient"):
        return _get_default_session()

    new_sid = os.urandom(12).hex()
    sess = _get_or_create_session(new_sid)
    if response is not None:
        response.set_cookie(
            SESSION_COOKIE,
            new_sid,
            httponly=True,
            samesite="lax",
        )
    return sess


def _account_key(sess: UserSession) -> str:
    return (
        str(sess.state.parent_account_id or "").strip()
        or str(sess.state.phone or "").strip()
    )


def _json_response(
    status_code: int, content: dict, source_response: Response | None
) -> JSONResponse:
    resp = JSONResponse(status_code=status_code, content=content)
    if source_response is not None:
        for cookie_header in source_response.headers.getlist("set-cookie"):
            resp.headers.append("set-cookie", cookie_header)
    return resp


def _task_belongs_to_session(task: dict, sess: UserSession) -> bool:
    task_sid = task.get("session_id")
    if not task_sid:
        return sess.sid == DEFAULT_SID
    return task_sid == sess.sid


def _active_task_for_account_locked(
    sess: UserSession, include_prefetch: bool = False
) -> dict | None:
    acct_key = _account_key(sess)
    prefetch_match: dict | None = None
    for task in task_store.values():
        if task.get("state") not in ("running", "stopping"):
            continue
        belongs = _task_belongs_to_session(task, sess) or (
            acct_key and task.get("account_key") == acct_key
        )
        if not belongs:
            continue
        if task.get("kind") == "prefetch":
            if include_prefetch and prefetch_match is None:
                prefetch_match = task
            continue
        return task
    return prefetch_match


def _cancel_session_prefetch_locked(sess: UserSession, reason: str) -> None:
    for task in task_store.values():
        if (
            _task_belongs_to_session(task, sess)
            and task.get("kind") == "prefetch"
            and task.get("state") in ("running", "stopping")
        ):
            task["cancel"].set()
            if task["state"] == "running":
                task["state"] = "stopping"
                task["label"] = reason


# ---------------------------------------------------------------------------
# 数据模型
# ---------------------------------------------------------------------------


class LoginPayload(BaseModel):
    phone: str
    password: str
    site_password: str = ""
    sms_code: str | None = None


class ReloginPayload(BaseModel):
    sms_code: str | None = None


class SelectAccountPayload(BaseModel):
    ecard_id: str


class ParsePayload(BaseModel):
    homework_id: str
    status: str = auth.STATUS_CURRENT


class SectionScoreTarget(BaseModel):
    index: int | None = None
    name: str = ""
    target_score: float
    max_score: float | None = None
    question_indices: list[int] | None = None


class AutoPayload(BaseModel):
    homework_id: str
    status: str = auth.STATUS_CURRENT
    ratio: float = 0.95
    tts: bool = True
    use_time: int | None = None
    score_mode: str = "ratio"
    section_scores: list[SectionScoreTarget] | None = None


class SyncPayload(BaseModel):
    allow_relogin: bool = False
    prefetch_recent: int = 5


# ---------------------------------------------------------------------------
# 任务
# ---------------------------------------------------------------------------


def _new_task(
    kind: str,
    homework: dict,
    session_id: str = DEFAULT_SID,
    account_key: str = "",
) -> str:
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
            "session_id": session_id,
            "account_key": account_key,
            "result": None,
            "error": None,
            "started_at": time.time(),
            "finished_at": None,
            "cancel": threading.Event(),
        }
        _prune_tasks()
    return task_id


def _try_start_task(
    sess: UserSession, kind: str, homework: dict
) -> tuple[str | None, threading.Event | None, dict | None]:
    """原子检查当前 ETS 账号是否已有在跑任务，若空闲则创建新任务。"""
    acct_key = _account_key(sess)
    with _lock:
        busy = _active_task_for_account_locked(sess)
        if busy is not None:
            return None, None, _task_summary(busy)
        task_id = f"{kind}-{homework['id']}-{os.urandom(3).hex()}"
        cancel = threading.Event()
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
            "session_id": sess.sid,
            "account_key": acct_key,
            "result": None,
            "error": None,
            "started_at": time.time(),
            "finished_at": None,
            "cancel": cancel,
        }
        _prune_tasks()
        return task_id, cancel, None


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
    def on_stage(
        step: int, progress: int, label: str, current: int, total: int
    ) -> None:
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
    summary = {key: value for key, value in task.items() if key != "cancel"}
    if isinstance(summary.get("lanes"), list):
        summary["lanes"] = [dict(lane) for lane in summary["lanes"]]
    if isinstance(summary.get("detail"), dict):
        summary["detail"] = dict(summary["detail"])
    return summary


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


def _build_parsed_payload(eng: engine.AutoCompleteEngine, result: Any) -> dict:
    questions = list(getattr(result, "questions", []) or [])
    points = [float(getattr(q, "point", 0.0) or 0.0) for q in questions]
    objective_flags = [
        scoring.classify_question_type(
            str(getattr(q, "category", "") or ""),
            str(getattr(q, "type_name", "") or ""),
            list(getattr(q, "options", []) or []),
        )[1]
        for q in questions
    ]
    sections = scoring.group_questions_into_sections(questions, points, objective_flags)
    return {
        "region": result.region,
        "total_score": result.total_score,
        "question_count": len(questions),
        "diagnostics": eng.diagnostics,
        "parsed_at": time.strftime("%Y-%m-%d %H:%M:%S"),
        "sections": sections,
        "questions": [
            {
                "order": q.order,
                "section_caption": getattr(q, "section_caption", "") or "",
                "type_name": q.type_name,
                "category": q.category,
                "question_text": q.question_text,
                "tts_text": getattr(q, "tts_text", "") or "",
                "answers": q.answers,
                "choose": q.choose,
                "options": q.options,
                "point": q.point,
                "entity_id": q.entity_id,
                "is_choose": q.is_choose,
                "is_oral": q.is_oral,
                "is_objective": objective_flags[idx],
            }
            for idx, q in enumerate(questions)
        ],
    }


def _parse_one_homework(
    sess: UserSession,
    homework: dict,
    cancel: threading.Event,
    on_progress: Callable[[dict], None] | None = None,
    expected_ecard_id: str | None = None,
) -> dict:
    cached = _parsed_store.get(homework)
    if cached is not None:
        _remember_parsed(sess, homework)
        return cached

    token, waiter = _parsed_store.begin(homework)
    if waiter is not None:
        # 同班（或别班同一份卷子）已经有人在解析：等它出结果，别重复下载。
        while not waiter.wait(0.5):
            if cancel.is_set():
                raise engine.TaskCancelled("任务已终止（等待同一份试卷的解析）")
        cached = _parsed_store.get(homework)
        if cached is not None:
            _remember_parsed(sess, homework)
            return cached
        token = None

    eng = engine.AutoCompleteEngine(sess.state, sess.state_path, cancel=cancel)
    try:
        if on_progress:
            on_progress(
                {
                    "phase": "connecting",
                    "progress": 1,
                    "pkg_index": 0,
                    "pkg_total": len(homework.get("contents") or []),
                    "bytes_done": 0,
                    "bytes_total": 0,
                    "total_bytes_done": 0,
                    "speed_bps": 0,
                    "label": "正在准备下载试卷资源包…",
                }
            )
        if on_progress and "on_progress" in inspect.signature(eng.download_paper).parameters:
            result = eng.download_paper(homework, on_progress=on_progress)
        else:
            result = eng.download_paper(homework)
        if on_progress:
            on_progress(
                {
                    "phase": "finalizing",
                    "progress": 97,
                    "pkg_index": len(homework.get("contents") or []),
                    "pkg_total": len(homework.get("contents") or []),
                    "bytes_done": 0,
                    "bytes_total": 0,
                    "total_bytes_done": 0,
                    "speed_bps": 0,
                    "label": "正在整理题目与缓存结果…",
                }
            )
        payload = _build_parsed_payload(eng, result)
        if not cancel.is_set() and (
            expected_ecard_id is None
            or sess.state.selected_ecard_id == expected_ecard_id
        ):
            _parsed_store.put(homework, payload)
            _remember_parsed(sess, homework)
        return payload
    finally:
        _parsed_store.release(token)
        shutil.rmtree(eng.work_dir, ignore_errors=True)


@_limit_concurrency
def _run_parse(
    task_id: str, sess: UserSession, homework: dict, cancel: threading.Event
) -> None:
    try:
        def on_progress(info: dict) -> None:
            _update_task(
                task_id,
                progress=int(info.get("progress") or 0),
                label=str(info.get("label") or "正在解析…"),
                current=int(info.get("pkg_index") or 0),
                total=int(info.get("pkg_total") or 0),
                detail=dict(info),
            )

        payload = _parse_one_homework(
            sess,
            homework,
            cancel,
            on_progress=on_progress,
        )
        _finish(
            task_id,
            "done",
            progress=100,
            label="解析完成",
            detail={"phase": "done", "progress": 100, "label": "解析完成"},
            result=payload,
        )
    except engine.TaskCancelled as exc:
        _finish(task_id, "stopped", label=str(exc))
    except Exception as exc:  # noqa: BLE001
        _finish(task_id, "error", error=str(exc), label="解析失败")
        traceback.print_exc()


def _init_prefetch_lanes(targets: list[dict]) -> list[dict]:
    return [
        {
            "index": idx + 1,
            "homework_id": str(hw.get("id") or ""),
            "homework_name": str(hw.get("name") or f"试卷 {idx + 1}"),
            "state": "waiting",
            "phase": "queued",
            "progress": 0,
            "label": "排队中…",
            "pkg_index": 0,
            "pkg_total": len(hw.get("contents") or []),
            "bytes_done": 0,
            "bytes_total": 0,
            "total_bytes_done": 0,
            "speed_bps": 0,
            "error": None,
        }
        for idx, hw in enumerate(targets)
    ]


def _recompute_prefetch_summary_locked(task: dict, total: int) -> None:
    lanes = task.get("lanes") or []
    if not lanes:
        return
    done_count = len(task.get("completed_ids") or []) + len(task.get("failed_ids") or [])
    sum_pct = sum(int(lane.get("progress") or 0) for lane in lanes)
    overall_pct = int(round(sum_pct / max(1, len(lanes))))
    if done_count < total:
        overall_pct = min(99, overall_pct)
    total_speed = sum(
        int(lane.get("speed_bps") or 0)
        for lane in lanes
        if lane.get("state") == "running"
    )
    speed_suffix = (
        f" · {engine.AutoCompleteEngine._fmt_bytes(total_speed)}/s"
        if total_speed > 0
        else ""
    )
    task["progress"] = overall_pct
    task["current"] = done_count
    task["speed_bps"] = total_speed
    task["label"] = f"正在预解析试卷（已完成 {done_count}/{total}）{speed_suffix}"


@_limit_concurrency
def _run_prefetch(
    task_id: str,
    sess: UserSession,
    targets: list[dict],
    expected_ecard_id: str,
    cancel: threading.Event,
) -> None:
    total = len(targets)
    completed_ids: list[str] = []
    failed_ids: list[str] = []
    errors: dict[str, str] = {}

    def make_lane_cb(lane_idx: int):
        def on_lane_progress(info: dict) -> None:
            with _lock:
                task = task_store.get(task_id)
                if not task or cancel.is_set():
                    return
                lanes = task.get("lanes")
                if not isinstance(lanes, list) or lane_idx >= len(lanes):
                    return
                lane = lanes[lane_idx]
                if lane.get("state") in ("done", "error", "stopped"):
                    return
                lane["state"] = "running"
                lane["phase"] = info.get("phase") or "downloading"
                lane["progress"] = int(info.get("progress") or 0)
                lane["label"] = str(info.get("label") or "处理中…")
                lane["pkg_index"] = int(info.get("pkg_index") or 0)
                lane["pkg_total"] = int(info.get("pkg_total") or 0)
                lane["bytes_done"] = int(info.get("bytes_done") or 0)
                lane["bytes_total"] = int(info.get("bytes_total") or 0)
                lane["total_bytes_done"] = int(info.get("total_bytes_done") or 0)
                lane["speed_bps"] = int(info.get("speed_bps") or 0)
                _recompute_prefetch_summary_locked(task, total)

        return on_lane_progress

    try:
        # 预解析一次只跑一张，串行执行即可，避免同进程里多路下载抢内存。
        workers = 1
        with ThreadPoolExecutor(max_workers=workers) as pool:
            future_map = {
                pool.submit(
                    _parse_one_homework,
                    sess,
                    hw,
                    cancel,
                    make_lane_cb(idx),
                    expected_ecard_id,
                ): (idx, hw)
                for idx, hw in enumerate(targets)
            }
            for future in as_completed(future_map):
                idx, hw = future_map[future]
                hw_id = str(hw.get("id") or "")
                lane_state = "done"
                lane_label = "解析完成"
                lane_error: str | None = None
                try:
                    future.result()
                    if not cancel.is_set():
                        completed_ids.append(hw_id)
                    else:
                        lane_state = "stopped"
                        lane_label = "已终止"
                except engine.TaskCancelled:
                    lane_state = "stopped"
                    lane_label = "已终止"
                except Exception as exc:  # noqa: BLE001
                    failed_ids.append(hw_id)
                    errors[hw_id] = str(exc)
                    lane_state = "error"
                    lane_label = f"失败：{exc}"
                    lane_error = str(exc)

                with _lock:
                    task = task_store.get(task_id)
                    if task:
                        lanes = task.get("lanes") or []
                        if idx < len(lanes):
                            lane = lanes[idx]
                            lane["state"] = lane_state
                            lane["phase"] = lane_state
                            lane["speed_bps"] = 0
                            lane["label"] = lane_label
                            lane["error"] = lane_error
                            if lane_state == "done":
                                lane["progress"] = 100
                        task["completed_ids"] = list(completed_ids)
                        task["failed_ids"] = list(failed_ids)
                        if not cancel.is_set():
                            _recompute_prefetch_summary_locked(task, total)

        summary = {
            "completed_ids": completed_ids,
            "failed_ids": failed_ids,
            "errors": errors,
        }
        if cancel.is_set():
            _finish(
                task_id,
                "stopped",
                completed_ids=completed_ids,
                failed_ids=failed_ids,
                label=f"已终止预解析（已完成 {len(completed_ids)}/{total}）",
                result=summary,
            )
        elif completed_ids or not failed_ids:
            label = (
                "最新试卷已预解析完成"
                if not failed_ids
                else f"预解析失败（{len(failed_ids)} 张）"
            )
            _finish(
                task_id,
                "done",
                progress=100,
                current=total,
                completed_ids=completed_ids,
                failed_ids=failed_ids,
                label=label,
                result=summary,
            )
        else:
            first_err = next(iter(errors.values()), "并发检索失败")
            _finish(
                task_id,
                "error",
                error=first_err,
                completed_ids=completed_ids,
                failed_ids=failed_ids,
                label="并发检索试卷失败",
                result=summary,
            )
    except Exception as exc:  # noqa: BLE001
        _finish(task_id, "error", error=str(exc), label="并发检索试卷失败")
        traceback.print_exc()


def _update_cached_homework_score(sess: UserSession, homework_id: str, result: dict) -> None:
    point = result.get("official_point")
    if point is None:
        point = result.get("score")
    if point is None:
        return
    try:
        numeric_point = float(point)
    except (TypeError, ValueError):
        return
    if homework_id in sess.homework_cache:
        sess.homework_cache[homework_id]["point"] = numeric_point
    for items in sess.homework_lists.values():
        for item in items:
            if item.get("id") == homework_id:
                item["point"] = numeric_point


@_limit_concurrency
def _run_auto(
    task_id: str,
    sess: UserSession,
    homework: dict,
    ratio: float,
    use_tts: bool,
    cancel: threading.Event,
    use_time: int | None = None,
    section_scores: list[dict] | None = None,
) -> None:
    try:
        eng = engine.AutoCompleteEngine(
            sess.state, sess.state_path, cancel=cancel, use_tts=use_tts
        )
        run_kwargs: dict[str, Any] = {
            "target_ratio": ratio,
            "on_stage": _stage_callback(task_id),
        }
        run_params = inspect.signature(eng.run).parameters
        if "use_time" in run_params and use_time is not None:
            run_kwargs["use_time"] = use_time
        if "section_scores" in run_params and section_scores:
            run_kwargs["section_scores"] = section_scores
        result = eng.run(homework, **run_kwargs)
        sess.last_auto_cache[homework["id"]] = result
        _update_cached_homework_score(sess, homework["id"], result)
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
def index(request: Request = None) -> FileResponse:
    if not os.path.exists(FRONTEND):
        raise HTTPException(500, "前端页面缺失")
    resp = FileResponse(
        FRONTEND,
        headers={
            "Cache-Control": "no-store, no-cache, must-revalidate, max-age=0",
            "Pragma": "no-cache",
        },
    )
    resp.delete_cookie(SESSION_COOKIE)
    return resp


@app.get("/api/state")
def api_state(request: Request = None, response: Response = None) -> dict:
    """只读本地会话状态与缓存，不发起任何云端请求。"""
    sess = _resolve_session(request, response)
    with _lock:
        active = _active_task_for_account_locked(sess, include_prefetch=True)
        active_summary = _task_summary(active) if active else None

    return {
        "logged_in": bool(sess.state.token and sess.state.parent_account_id),
        "session_id": sess.sid,
        "phone": sess.state.phone,
        "parent_account_id": sess.state.parent_account_id,
        "accounts": sess.state.accounts or [],
        "selected_ecard_id": sess.state.selected_ecard_id,
        "device_code": sess.state.device_code,
        "cached_homeworks": sess.homework_lists,
        "synced_at": sess.homework_synced_at,
        "parsed_ids": _visible_parsed_ids(sess),
        "auto_ids": list(sess.last_auto_cache.keys()),
        "active_task": active_summary,
    }


@app.post("/api/login")
def api_login(
    payload: LoginPayload,
    request: Request = None,
    response: Response = None,
) -> dict:
    global state
    sess = _resolve_session(request, response)
    site_password = payload.site_password or ""
    if not site_password:
        raise HTTPException(403, "请输入网站登录密码")
    if not hmac.compare_digest(
        site_password.encode("utf-8"), SITE_PASSWORD.encode("utf-8")
    ):
        raise HTTPException(403, "网站登录密码错误")

    phone = payload.phone.strip()
    password = payload.password
    if not phone or not password:
        raise HTTPException(400, "手机号和密码都不能为空")

    with auth.token_guard():
        try:
            token = auth.login_with_fallback(
                phone, password, sess.state.device_code, payload.sms_code
            )
        except client.SmsVerificationRequired as exc:
            return _json_response(
                428,
                {"need_sms": True, "message": str(exc)},
                response,
            )
        except client.Ets100Error as exc:
            raise HTTPException(400, str(exc)) from exc

        try:
            selection = auth.get_ecard_selection(
                token, sess.state.selected_ecard_id or None
            )
        except client.Ets100Error as exc:
            raise HTTPException(400, f"获取账号信息失败：{exc}") from exc

        sess.state.token = token
        sess.state.phone = phone
        sess.state.password = password
        sess.state.parent_account_id = selection["parent_account_id"]
        sess.state.selected_ecard_id = selection["selected"]["id"]
        sess.state.accounts = selection["accounts"]
        if sess.sid == DEFAULT_SID:
            state = sess.state

    sess.homework_cache.clear()
    sess.homework_lists.clear()
    sess.homework_synced_at.clear()
    sess.parsed_cache.clear()
    sess.last_auto_cache.clear()

    return {
        "ok": True,
        "session_id": sess.sid,
        "selected": selection["selected"],
        "accounts": selection["accounts"],
    }


@app.post("/api/relogin")
def api_relogin(
    payload: ReloginPayload | None = None,
    request: Request = None,
    response: Response = None,
) -> dict:
    """用户明确确认顶号后，使用保存的账号密码重新登录刷新 token。"""
    global state
    sess = _resolve_session(request, response)
    if not (sess.state.phone and sess.state.password):
        raise HTTPException(401, "未保存账号密码，请退出后重新登录")

    sms_code = payload.sms_code if payload else None
    with auth.token_guard():
        try:
            token = auth.login_with_fallback(
                sess.state.phone,
                sess.state.password,
                sess.state.device_code,
                sms_code,
            )
        except client.SmsVerificationRequired as exc:
            return _json_response(
                428,
                {"need_sms": True, "message": str(exc)},
                response,
            )
        except client.Ets100Error as exc:
            raise HTTPException(400, f"重新登录失败：{exc}") from exc

        sess.state.token = token
        if sess.sid == DEFAULT_SID:
            state = sess.state

    return {"ok": True}


@app.post("/api/select-account")
def api_select_account(
    payload: SelectAccountPayload,
    request: Request = None,
    response: Response = None,
) -> dict:
    """切换当前会话绑定的学生卡（ecard），仅改本地会话状态，不触网。"""
    sess = _resolve_session(request, response)
    if not (sess.state.token and sess.state.accounts):
        raise HTTPException(401, "请先登录")

    with _lock:
        busy = _active_task_for_account_locked(sess)
        if busy is not None:
            return _json_response(
                409,
                {
                    "code": "TASK_BUSY",
                    "active_task": _task_summary(busy),
                    "detail": "当前有任务正在执行，请等待完成或终止后再切换学生账号",
                },
                response,
            )
        _cancel_session_prefetch_locked(sess, "切换学生账号，已终止并发检索")

    target = next(
        (a for a in sess.state.accounts if str(a.get("id")) == str(payload.ecard_id)),
        None,
    )
    if target is None:
        raise HTTPException(404, "未找到对应的学生账号")
    if not target.get("parent_id"):
        raise HTTPException(400, "该学生账号缺少 parent_id")

    sess.state.selected_ecard_id = str(target["id"])
    sess.state.parent_account_id = str(target["parent_id"])

    sess.homework_cache.clear()
    sess.homework_lists.clear()
    sess.homework_synced_at.clear()
    sess.parsed_cache.clear()
    sess.last_auto_cache.clear()

    return {"ok": True, "selected": target}


@app.post("/api/logout")
def api_logout(request: Request = None, response: Response = None) -> dict:
    global state
    sess = _resolve_session(request, response)
    with _lock:
        for task in task_store.values():
            if _task_belongs_to_session(task, sess) and task["state"] in (
                "running",
                "stopping",
            ):
                task["cancel"].set()
                task["state"] = "stopping"
                task["label"] = "已退出登录，正在终止任务…"

    with auth.token_guard():
        sess.state.token = ""
        sess.state.parent_account_id = ""
        sess.state.password = ""
        sess.state.selected_ecard_id = ""
        sess.state.accounts = []
        if sess.sid == DEFAULT_SID:
            state = sess.state

    sess.homework_cache.clear()
    sess.homework_lists.clear()
    sess.homework_synced_at.clear()
    sess.parsed_cache.clear()
    sess.last_auto_cache.clear()
    return {"ok": True}


@app.get("/api/homeworks")
def api_homeworks(
    status: str = auth.STATUS_CURRENT,
    allow_relogin: bool = False,
    request: Request = None,
    response: Response = None,
) -> Any:
    sess = _resolve_session(request, response)
    if not (sess.state.token and sess.state.parent_account_id):
        raise HTTPException(401, "请先登录")

    try:
        result = auth.get_homework_list(
            sess.state.token, sess.state.parent_account_id, status
        )
    except client.TokenExpired:
        if not allow_relogin:
            return _json_response(
                401,
                {
                    "code": "TOKEN_EXPIRED",
                    "need_relogin_confirm": True,
                    "detail": "云端登录态已失效（可能已在手机或官方客户端登录）。继续重连将顶掉其他设备，请确认。",
                },
                response,
            )
        _refresh_session_login(sess)
        result = auth.get_homework_list(
            sess.state.token, sess.state.parent_account_id, status
        )
    except client.Ets100Error as exc:
        raise HTTPException(400, str(exc)) from exc

    base_url = result["base_url"]
    for homework in result["homeworks"]:
        homework["base_url"] = base_url
        sess.homework_cache[homework["id"]] = homework
    sess.homework_lists[status] = result["homeworks"]
    sess.homework_synced_at[status] = time.time()

    return {
        "base_url": base_url,
        "homeworks": result["homeworks"],
        "synced_at": sess.homework_synced_at[status],
    }


def _parse_homework_timestamp(homework: dict) -> float:
    for key in ("end_time", "start_time", "create_time", "publish_time"):
        raw = str(homework.get(key) or "").strip()
        if not raw:
            continue
        if raw.isdigit():
            val = float(raw)
            return val / 1000.0 if val > 1e12 else val
        normalized = raw.replace("/", "-").replace("T", " ")
        for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y-%m-%d"):
            try:
                return datetime.strptime(normalized[:19], fmt).timestamp()
            except ValueError:
                continue
    return 0.0


def _parse_homework_id(homework: dict) -> int:
    raw = str(homework.get("id") or "").strip()
    return int(raw) if raw.isdigit() else 0


def _select_recent_homeworks(homeworks: list[dict], limit: int | None = 5) -> list[dict]:
    by_id: dict[str, dict] = {}
    for hw in homeworks:
        hw_id = str(hw.get("id") or "")
        if hw_id and hw_id not in by_id:
            by_id[hw_id] = hw
    ordered = sorted(
        by_id.values(),
        key=lambda hw: (_parse_homework_timestamp(hw), _parse_homework_id(hw)),
        reverse=True,
    )
    if limit is None:
        return ordered
    return ordered[: max(0, limit)]


def _fetch_status_pair(token: str, parent_account_id: str) -> tuple[dict, dict]:
    with ThreadPoolExecutor(max_workers=2) as pool:
        f_cur = pool.submit(
            auth.get_homework_list, token, parent_account_id, auth.STATUS_CURRENT
        )
        f_his = pool.submit(
            auth.get_homework_list, token, parent_account_id, auth.STATUS_HISTORY
        )
        return f_cur.result(), f_his.result()


@app.post("/api/sync")
def api_sync(
    payload: SyncPayload | None = None,
    request: Request = None,
    response: Response = None,
) -> Any:
    """同步当前与历史全部作业，并在后台预解析时间最新的一张未提交成绩试卷。"""
    sess = _resolve_session(request, response)
    if not (sess.state.token and sess.state.parent_account_id):
        raise HTTPException(401, "请先登录")

    allow_relogin = bool(payload.allow_relogin) if payload else False
    limit = max(0, min(int(payload.prefetch_recent) if payload else 5, 10))

    try:
        res_current, res_history = _fetch_status_pair(
            sess.state.token, sess.state.parent_account_id
        )
    except client.TokenExpired:
        if not allow_relogin:
            return _json_response(
                401,
                {
                    "code": "TOKEN_EXPIRED",
                    "need_relogin_confirm": True,
                    "detail": "云端登录态已失效（可能已在手机或官方客户端登录）。继续重连将顶掉其他设备，请确认。",
                },
                response,
            )
        _refresh_session_login(sess)
        try:
            res_current, res_history = _fetch_status_pair(
                sess.state.token, sess.state.parent_account_id
            )
        except client.Ets100Error as exc:
            raise HTTPException(400, str(exc)) from exc
    except client.Ets100Error as exc:
        raise HTTPException(400, str(exc)) from exc

    now = time.time()
    for status_code, result in (
        (auth.STATUS_CURRENT, res_current),
        (auth.STATUS_HISTORY, res_history),
    ):
        base_url = result["base_url"]
        for homework in result["homeworks"]:
            homework["base_url"] = base_url
            sess.homework_cache[homework["id"]] = homework
        sess.homework_lists[status_code] = result["homeworks"]
        sess.homework_synced_at[status_code] = now

    ordered = _select_recent_homeworks(
        list(res_current["homeworks"]) + list(res_history["homeworks"]),
        limit=None,
    )
    already_parsed_ids = [hw["id"] for hw in ordered if _parsed_store.has(hw)]
    # 预解析只跑一张：时间最新的一张「还没提交过成绩」的试卷。
    # 它要是已经在解析缓存里，结果本来就现成，不必再下载解析一遍。
    unsubmitted = [hw for hw in ordered if hw["id"] not in sess.last_auto_cache]
    latest_unsubmitted = unsubmitted[0] if unsubmitted else None
    targets = (
        [latest_unsubmitted]
        if (
            limit > 0
            and latest_unsubmitted is not None
            and not _parsed_store.has(latest_unsubmitted)
        )
        else []
    )

    prefetch_task_id: str | None = None
    if targets:
        expected_ecard_id = sess.state.selected_ecard_id
        acct_key = _account_key(sess)
        cancel = threading.Event()
        prefetch_task_id = f"prefetch-recent-{os.urandom(3).hex()}"
        with _lock:
            _cancel_session_prefetch_locked(sess, "重新同步，已取消上一轮并发检索")
            task_store[prefetch_task_id] = {
                "id": prefetch_task_id,
                "kind": "prefetch",
                "state": "running",
                "step": 1,
                "progress": 0,
                "speed_bps": 0,
                "label": f"正在并发检索近 {len(targets)} 张试卷 (0/{len(targets)})...",
                "current": 0,
                "total": len(targets),
                "homework_id": "",
                "homework_name": targets[0].get("name") or "最新试卷",
                "target_ids": [hw["id"] for hw in targets],
                "completed_ids": [],
                "failed_ids": [],
                "lanes": _init_prefetch_lanes(targets),
                "session_id": sess.sid,
                "account_key": acct_key,
                "result": None,
                "error": None,
                "started_at": time.time(),
                "finished_at": None,
                "cancel": cancel,
            }
            _prune_tasks()
        threading.Thread(
            target=_run_prefetch,
            args=(prefetch_task_id, sess, targets, expected_ecard_id, cancel),
            daemon=True,
        ).start()

    return {
        "homeworks_by_status": {
            auth.STATUS_CURRENT: res_current["homeworks"],
            auth.STATUS_HISTORY: res_history["homeworks"],
        },
        "synced_at": {
            auth.STATUS_CURRENT: sess.homework_synced_at[auth.STATUS_CURRENT],
            auth.STATUS_HISTORY: sess.homework_synced_at[auth.STATUS_HISTORY],
        },
        "recent_ids": [hw["id"] for hw in targets],
        "already_parsed_ids": already_parsed_ids,
        "prefetch_task_id": prefetch_task_id,
        "parsed_ids": _visible_parsed_ids(sess),
    }


@app.get("/api/homework-cache")
def api_homework_cache(
    homework_id: str,
    request: Request = None,
    response: Response = None,
) -> dict:
    """只读本地缓存的解析结果、提交结果及任务记录，不触网。"""
    sess = _resolve_session(request, response)
    with _lock:
        hw_tasks = [
            _task_summary(t)
            for t in sorted(task_store.values(), key=lambda item: item["started_at"])
            if _task_belongs_to_session(t, sess) and t.get("homework_id") == homework_id
        ]
    return {
        "homework_id": homework_id,
        "parsed": _parsed_store.get_by_id(homework_id),
        "auto_result": sess.last_auto_cache.get(homework_id),
        "tasks": hw_tasks,
    }


def _refresh_session_login(sess: UserSession) -> None:
    global state
    if not (sess.state.phone and sess.state.password):
        raise HTTPException(401, "登录态已失效，请重新登录")
    with auth.token_guard():
        try:
            token = auth.login_with_fallback(
                sess.state.phone, sess.state.password, sess.state.device_code
            )
        except client.SmsVerificationRequired as exc:
            raise HTTPException(428, str(exc)) from exc
        except client.Ets100Error as exc:
            raise HTTPException(401, f"自动重连失败：{exc}") from exc
        sess.state.token = token
        if sess.sid == DEFAULT_SID:
            state = sess.state


def _require_homework(sess: UserSession, homework_id: str) -> dict:
    homework = sess.homework_cache.get(homework_id)
    if homework is None:
        raise HTTPException(400, "作业信息不在本地缓存中，请先点击「同步云端作业」")
    return homework


@app.post("/api/parse")
def api_parse(
    payload: ParsePayload,
    request: Request = None,
    response: Response = None,
) -> Any:
    sess = _resolve_session(request, response)
    if not sess.state.token:
        raise HTTPException(401, "请先登录")
    homework = _require_homework(sess, payload.homework_id)
    task_id, cancel, busy = _try_start_task(sess, "parse", homework)
    if busy is not None:
        return _json_response(
            409,
            {
                "code": "TASK_BUSY",
                "active_task": busy,
                "detail": f"当前账号正在执行「{busy.get('homework_name') or busy['id']}」，同一 ETS 账号不能同时运行两个任务",
            },
            response,
        )
    threading.Thread(
        target=_run_parse, args=(task_id, sess, homework, cancel), daemon=True
    ).start()
    return {"task_id": task_id}


@app.post("/api/auto")
def api_auto(
    payload: AutoPayload,
    request: Request = None,
    response: Response = None,
) -> Any:
    sess = _resolve_session(request, response)
    if not sess.state.token:
        raise HTTPException(401, "请先登录")
    homework = _require_homework(sess, payload.homework_id)
    ratio = max(0.1, min(payload.ratio, 0.95))
    custom_use_time: int | None = None
    if payload.use_time is not None:
        custom_use_time = max(1, min(int(payload.use_time), 86400))
    custom_section_scores: list[dict] | None = None
    if payload.score_mode == "sections" and payload.section_scores:
        custom_section_scores = [
            item.model_dump() if hasattr(item, "model_dump") else dict(item)
            for item in payload.section_scores
        ]
    task_id, cancel, busy = _try_start_task(sess, "auto", homework)
    if busy is not None:
        return _json_response(
            409,
            {
                "code": "TASK_BUSY",
                "active_task": busy,
                "detail": f"当前账号正在执行「{busy.get('homework_name') or busy['id']}」，同一 ETS 账号不能同时运行两个任务",
            },
            response,
        )
    auto_kwargs: dict[str, Any] = {}
    run_auto_params = inspect.signature(_run_auto).parameters
    if "use_time" in run_auto_params and custom_use_time is not None:
        auto_kwargs["use_time"] = custom_use_time
    if "section_scores" in run_auto_params and custom_section_scores:
        auto_kwargs["section_scores"] = custom_section_scores
    threading.Thread(
        target=_run_auto,
        args=(task_id, sess, homework, ratio, bool(payload.tts), cancel),
        kwargs=auto_kwargs,
        daemon=True,
    ).start()
    return {"task_id": task_id}


@app.get("/api/task")
def api_task(
    task_id: str | None = None,
    request: Request = None,
    response: Response = None,
) -> dict:
    sess = _resolve_session(request, response)
    with _lock:
        if task_id:
            task = task_store.get(task_id)
            if task is None or not _task_belongs_to_session(task, sess):
                raise HTTPException(404, "任务不存在")
            return _task_summary(task)
        items = [
            item for item in task_store.values() if _task_belongs_to_session(item, sess)
        ]
        if not items:
            return {"state": "idle"}
        latest = max(items, key=lambda item: item["started_at"])
        return _task_summary(latest)


@app.get("/api/tasks")
def api_tasks(request: Request = None, response: Response = None) -> dict:
    sess = _resolve_session(request, response)
    with _lock:
        items = sorted(
            (
                item
                for item in task_store.values()
                if _task_belongs_to_session(item, sess)
            ),
            key=lambda item: item["started_at"],
        )
        running = sum(1 for item in items if item["state"] in ("running", "stopping"))
        return {
            "tasks": [_task_summary(item) for item in items],
            "running": running,
            "parsed_ids": _visible_parsed_ids(sess),
        }


@app.post("/api/stop")
def api_stop(
    task_id: str | None = None,
    request: Request = None,
    response: Response = None,
) -> dict:
    """终止当前会话的指定任务；不传 task_id 时终止当前会话全部在跑任务。"""
    sess = _resolve_session(request, response)
    stopped: list[str] = []
    with _lock:
        if task_id:
            task = task_store.get(task_id)
            if task is None or not _task_belongs_to_session(task, sess):
                raise HTTPException(404, "任务不存在")
            targets = [task]
        else:
            targets = [
                item
                for item in task_store.values()
                if _task_belongs_to_session(item, sess)
            ]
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
    return (
        str(int(number))
        if number == int(number)
        else f"{number:.2f}".rstrip("0").rstrip(".")
    )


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
        lines.append(
            f"未产出题目的资源包：{'、'.join(diagnostics['unparsed_packages'])}"
        )
    lines.append("")

    current = None
    for question in result.get("questions") or []:
        caption = question.get("type_name") or question.get("category") or "题目"
        if caption != current:
            current = caption
            lines.append(f"== {caption} ==")
        number = int(question.get("order", 0)) + 1
        lines.append(
            f"{number}. ({_fmt(question.get('point'))} 分) {question.get('question_text') or ''}".rstrip()
        )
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
def api_export(
    task_id: str,
    request: Request = None,
    response: Response = None,
) -> Response:
    sess = _resolve_session(request, response)
    with _lock:
        task = task_store.get(task_id)
        if task is None or not _task_belongs_to_session(task, sess):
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
