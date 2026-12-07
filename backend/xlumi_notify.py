"""xLumi Notify 事件上报（ETScaper 侧）。

把长任务的终态（完成 / 失败）best-effort 推到统一通知服务：

- 未配置 token 时静默跳过：不抛错、不打印、不阻塞任务；
- 请求在守护线程里发出，任何异常只记一行日志，绝不影响任务本身；
- 字段在客户端就按白名单收口，body / content / raw_log / token 这类键不可能进报文。

只由 ``_finish`` 在状态落定时调用一次；同一任务重复收尾不会重复投递。
"""

from __future__ import annotations

import json
import os
import re
import threading
from typing import Any, Callable

import httpx

DEFAULT_BASE_URL = "https://n0t1fy.xlumi.cn"
EVENTS_PATH = "/api/v1/events"
REQUEST_TIMEOUT_SEC = 5.0

# 服务端只接受这批键；多一个就 400。
_ALLOWED_KEYS = frozenset(
    {
        "event_id",
        "event_type",
        "summary",
        "title",
        "environment",
        "severity",
        "url",
        "secondary_url",
        "meta",
        "monitor_id",
    }
)
# 服务端直接拒绝的键：正文、原始日志、凭据类。
_FORBIDDEN_KEYS = frozenset(
    {
        "body",
        "content",
        "raw_log",
        "logs",
        "stdout",
        "stderr",
        "password",
        "secret",
        "token",
        "cookie",
        "otp",
        "code",
    }
)

SUMMARY_LIMIT = 500
VALUE_LIMIT = 160
META_LIMIT = 10
_EVENT_ID_RE = re.compile(r"^[A-Za-z0-9._:/-]{1,128}$")
_EVENT_ID_STRIP_RE = re.compile(r"[^A-Za-z0-9._:/-]")
# 异常信息里常见的长串（token、签名、URL 里的随机段）一律抹掉再进 summary。
_SCRUB_RE = re.compile(r"[A-Za-z0-9_\-+=]{32,}")

KIND_LABELS = {
    "auto": "自动完成",
    "parse": "解析试卷",
    "prefetch": "预解析",
}
# 默认只推用户显式发起的两类长任务；预解析属于后台缓存预热，不打扰。
DEFAULT_KINDS = ("auto", "parse")

# 测试注入点：赋值后同线程直接调用，不再起守护线程。生产保持 None。
dispatch_override: Callable[[dict], None] | None = None


# ---------------------------------------------------------------------------
# 配置
# ---------------------------------------------------------------------------


def base_url() -> str:
    raw = (os.environ.get("XLUMI_NOTIFY_URL") or "").strip() or DEFAULT_BASE_URL
    return raw.rstrip("/")


def token() -> str:
    """优先应用侧专用变量，再退回与服务端同名的来源 token 变量。"""
    for key in ("XLUMI_NOTIFY_TOKEN", "SOURCE_TOKEN_XLUMI_APPS"):
        value = (os.environ.get(key) or "").strip()
        if value:
            return value
    return ""


def enabled() -> bool:
    return bool(token())


def events_url() -> str:
    return base_url() + EVENTS_PATH


def environment() -> str:
    return (os.environ.get("XLUMI_NOTIFY_ENVIRONMENT") or "prod").strip() or "prod"


def site_url() -> str:
    return (os.environ.get("ETSCAPER_SITE_URL") or "").strip().rstrip("/")


def _task_kinds() -> set[str]:
    raw = os.environ.get("ETSCAPER_NOTIFY_TASK_KINDS")
    if raw is None:
        return set(DEFAULT_KINDS)
    return {item.strip() for item in raw.split(",") if item.strip()}


def _account_allowed(account_key: str) -> bool:
    """ETSCAPER_NOTIFY_ACCOUNTS 为空表示不限账号。"""
    raw = os.environ.get("ETSCAPER_NOTIFY_ACCOUNTS") or ""
    allow = {item.strip() for item in raw.split(",") if item.strip()}
    if not allow:
        return True
    return account_key in allow


# ---------------------------------------------------------------------------
# 字段收口
# ---------------------------------------------------------------------------


def one_line(value: Any, limit: int) -> str:
    flat = " ".join(str(value if value is not None else "").split())
    if len(flat) > limit:
        flat = flat[: limit - 1].rstrip() + "…"
    return flat


def scrub(text: str) -> str:
    return _SCRUB_RE.sub("[redacted]", text)


def sanitize_event_id(raw: str) -> str:
    candidate = (raw or "").strip()
    if not candidate:
        return f"etscaper:{os.urandom(8).hex()}"
    if _EVENT_ID_RE.match(candidate):
        return candidate
    candidate = _EVENT_ID_STRIP_RE.sub("-", candidate).strip("-")[:128]
    return candidate or f"etscaper:{os.urandom(8).hex()}"


def _scalar(value: Any) -> str | int | float | bool | None:
    if value is None:
        return None
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)):
        return value
    text = one_line(value, VALUE_LIMIT)
    return text or None


def finalize(event: dict) -> dict:
    """按服务端契约裁剪并校验，返回可直接发送的报文。"""
    unknown = set(event) - _ALLOWED_KEYS
    if unknown:
        raise ValueError(f"不支持的字段：{sorted(unknown)}")
    lowered = {str(key).lower() for key in event}
    forbidden = lowered & _FORBIDDEN_KEYS
    if forbidden:
        raise ValueError(f"禁止上报的字段：{sorted(forbidden)}")

    payload: dict[str, Any] = {
        "event_id": sanitize_event_id(str(event.get("event_id") or "")),
    }
    for key in ("event_type", "summary", "title", "environment", "severity"):
        value = one_line(event.get(key), SUMMARY_LIMIT if key == "summary" else VALUE_LIMIT)
        if value:
            payload[key] = value
    if "summary" not in payload:
        raise ValueError("summary 必填")
    for key in ("url", "secondary_url", "monitor_id"):
        value = one_line(event.get(key), VALUE_LIMIT)
        if value:
            payload[key] = value

    meta = event.get("meta")
    if meta:
        if not isinstance(meta, dict):
            raise ValueError("meta 必须是对象")
        if len(meta) > META_LIMIT:
            raise ValueError("meta 键数量超限")
        cleaned: dict[str, Any] = {}
        for key, value in meta.items():
            name = str(key).strip()
            if not name:
                continue
            if name.lower() in _FORBIDDEN_KEYS:
                continue
            scalar = _scalar(value)
            if scalar is not None:
                cleaned[name] = scalar
        if cleaned:
            payload["meta"] = cleaned
    return payload


# ---------------------------------------------------------------------------
# 投递
# ---------------------------------------------------------------------------


def _post(payload: dict) -> None:
    try:
        with httpx.Client(timeout=REQUEST_TIMEOUT_SEC) as client:
            response = client.post(
                events_url(),
                headers={
                    "Authorization": f"Bearer {token()}",
                    "Content-Type": "application/json",
                },
                content=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            )
        if response.status_code >= 400:
            print(
                f"[xlumi-notify] 上报被拒 status={response.status_code} "
                f"event={payload.get('event_id')}"
            )
    except Exception as exc:  # noqa: BLE001
        print(f"[xlumi-notify] 上报异常 {type(exc).__name__} event={payload.get('event_id')}")


def emit(event: dict) -> None:
    """best-effort 发出：没配 token 就什么都不做，任何异常都吞掉。"""
    try:
        if not enabled():
            return
        payload = finalize(event)
    except Exception:  # noqa: BLE001
        print("[xlumi-notify] 事件字段不合规，已跳过")
        return
    override = dispatch_override
    if override is not None:
        override(payload)
        return
    threading.Thread(
        target=_post, args=(payload,), name="xlumi-notify", daemon=True
    ).start()


# ---------------------------------------------------------------------------
# 任务终态
# ---------------------------------------------------------------------------


def fmt_duration(seconds: float) -> str:
    total = int(round(max(0.0, seconds)))
    if total < 60:
        return f"{total} 秒"
    minutes, rest = divmod(total, 60)
    if minutes < 60:
        return f"{minutes} 分 {rest} 秒"
    hours, minutes = divmod(minutes, 60)
    return f"{hours} 小时 {minutes} 分"


def report_task_terminal(task: dict) -> None:
    """长任务终态上报。task 是 ``_finish`` 在锁外给出的快照。"""
    try:
        kind = str(task.get("kind") or "")
        if kind not in _task_kinds():
            return
        state = str(task.get("state") or "")
        if state not in ("done", "error"):
            # 用户主动终止不算需要推送的终态。
            return
        account_key = str(task.get("account_key") or "").strip()
        if not account_key or not _account_allowed(account_key):
            # 归属不明确的任务不推。
            return

        task_id = str(task.get("id") or "")
        started = float(task.get("started_at") or 0.0)
        finished = float(task.get("finished_at") or 0.0)
        duration = round(max(0.0, finished - started), 1) if started and finished else 0.0
        name = one_line(task.get("homework_name"), 60) or one_line(
            task.get("homework_id"), 40
        )
        label = KIND_LABELS.get(kind, kind or "任务")

        if state == "done":
            event_type = "task.finished"
            title = f"ETScaper {label}完成"
            summary = f"{label}完成：{name}（用时 {fmt_duration(duration)}）"
            severity = "info"
        else:
            event_type = "task.failed"
            detail = scrub(one_line(task.get("error"), 120)) or "未知错误"
            title = f"ETScaper {label}失败"
            summary = f"{label}失败：{name} · {detail}"
            severity = "error"

        emit(
            {
                "event_id": f"etscaper:task:{task_id}:{state}",
                "event_type": event_type,
                "title": title,
                "summary": summary,
                "severity": severity,
                "environment": environment(),
                "url": site_url(),
                "meta": {
                    "project_id": "etscaper",
                    "task_id": task_id,
                    "kind": kind,
                    "duration_seconds": duration,
                },
            }
        )
    except Exception:  # noqa: BLE001
        print("[xlumi-notify] 任务终态上报失败，已跳过")
