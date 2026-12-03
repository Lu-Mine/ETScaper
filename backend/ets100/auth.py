"""账号认证与作业列表。

对齐 上游客户端 的 ETS100Api.kt（登录 / 设备绑定 / ecard / homework list）
与 ETS100AuthManager.kt（device_code 生成与持久化）。
"""

from __future__ import annotations

import json
import os
import random
import re
import string
import threading
from dataclasses import asdict, dataclass, field
from datetime import datetime, timedelta, timezone
from typing import Any

from . import client
from .client import Ets100Error, TokenExpired

STATUS_CURRENT = "1"
STATUS_HISTORY = "2"
STATUS_EXPIRED = "3"

# 多个任务并行时共用一份登录态：刷新 token 与写 session.json 必须在同一把锁里，
# 否则两个线程同时重登会互相覆盖 token，后一个拿着作废的 token 去发请求。
_TOKEN_LOCK = threading.RLock()


def token_guard() -> threading.RLock:
    return _TOKEN_LOCK


# ---------------------------------------------------------------------------
# 设备机器码
# ---------------------------------------------------------------------------


def _random_hex(length: int) -> str:
    return "".join(random.choice("0123456789ABCDEF") for _ in range(length))


def generate_device_code() -> str:
    """data_md5|mac_md5，各取 md5 的 [8:24]。"""
    data_md5 = client.md5hex(_random_hex(16))[8:24]
    mac_md5 = client.md5hex(_random_hex(16))[8:24]
    return f"{data_md5}|{mac_md5}"


# ---------------------------------------------------------------------------
# 会话状态
# ---------------------------------------------------------------------------


@dataclass
class EcardAccount:
    key: str
    id: str
    parent_id: str
    user_account_id: str
    name: str
    grade: str
    status: str
    mobile_status: str
    out_of_date: str
    class_id: str
    class_name: str
    machine_code_status: str

    @property
    def is_valid(self) -> bool:
        return (
            self.status == "0"
            and self.out_of_date == "0"
            and bool(self.class_id)
            and self.mobile_status == "1"
        )

    def to_dict(self) -> dict:
        data = asdict(self)
        data["is_valid"] = self.is_valid
        return data


@dataclass
class AuthState:
    device_code: str = ""
    token: str = ""
    parent_account_id: str = ""
    phone: str = ""
    password: str = ""
    selected_ecard_id: str = ""
    accounts: list[dict] = field(default_factory=list)
    # 手动切卡记录：登录时只有「今天」手动换过才沿用，否则回到最高年级
    ecard_switch_id: str = ""
    ecard_switch_at: float = 0.0

    @classmethod
    def load(cls, path: str) -> "AuthState":
        state = cls()
        if path and os.path.exists(path):
            try:
                with open(path, "r", encoding="utf-8") as fh:
                    data = json.load(fh)
                for key, value in data.items():
                    if hasattr(state, key):
                        setattr(state, key, value)
            except Exception:
                pass
        if not state.device_code:
            state.device_code = generate_device_code()
            state.save(path)
        return state

    def save(self, path: str) -> None:
        if not path:
            return
        os.makedirs(os.path.dirname(path) or ".", exist_ok=True)
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as fh:
            json.dump(asdict(self), fh, ensure_ascii=False, indent=2)
        os.replace(tmp, path)


# ---------------------------------------------------------------------------
# 登录 / 绑定
# ---------------------------------------------------------------------------


def send_bind_code(phone: str) -> None:
    """code/send-user-exist：发送设备绑定短信验证码。"""
    client.post(
        "code/send-user-exist",
        {
            "sn": client.SN,
            "phone": phone,
            "email": "",
            "class_id": "1",
            "use": "3",
            "system": client.SYSTEM,
            "global_client_version": "",
            "sign_response": 1,
        },
    )


def login(phone: str, password: str, device_code: str) -> str:
    """POST /user/login，返回 token。30014/30008 会抛对应异常。"""
    body = client.post(
        "user/login",
        {
            "sn": client.SN,
            "phone": phone,
            "password": password,
            "device_code": device_code,
            "device_name": client.DEVICE_NAME,
            "version": client.VERSION_LOGIN,
            "local_ip": client.LOCAL_IP,
            "system": client.SYSTEM,
            "global_client_version": client.GLOBAL_CLIENT_VERSION,
            "sign_response": 1,
        },
    )
    token = str(body.get("token") or "")
    if not token:
        raise client.LoginError("登录失败：响应里没有 token")
    return token


def bind_device(phone: str, password: str, device_code: str, code: str = "0") -> str:
    """POST /user/rebind-code：设备绑定，成功后直接返回新 token。"""
    body = client.post(
        "user/rebind-code",
        {
            "sn": client.SN,
            "phone": phone,
            "email": "",
            "password": password,
            "code": code,
            "version": client.VERSION_REBIND,
            "device_name": client.REBIND_DEVICE_NAME,
            "device_code": device_code,
            "local_ip": client.LOCAL_IP,
            "system": client.SYSTEM,
            "global_client_version": client.GLOBAL_CLIENT_VERSION,
            "sign_response": 1,
        },
    )
    token = str(body.get("token") or "")
    if not token:
        raise Ets100Error("设备绑定成功但响应里没有 token")
    return token


def refresh_token(old_token: str) -> str | None:
    """POST /user/rebind-code（只带 token）刷新登录态。"""
    try:
        body = client.post(
            "user/rebind-code",
            {
                "token": old_token,
                "version": client.VERSION_REBIND,
                "system": client.SYSTEM,
            },
        )
        token = str(body.get("token") or "")
        return token or None
    except Exception:
        return None


def login_with_fallback(
    phone: str,
    password: str,
    device_code: str,
    sms_code: str | None = None,
) -> str:
    """登录，必要时自动走设备绑定。返回 token。

    30014 → 尝试 bind_device(code="0")；60001 → 抛 SmsVerificationRequired，
    需要用户提供 sms_code 再调一次。
    """
    try:
        return login(phone, password, device_code)
    except Ets100Error as exc:
        message = str(exc)
        if "30014" not in message and "绑定" not in message:
            raise
    # 需要绑定设备
    try:
        return bind_device(phone, password, device_code, sms_code or "0")
    except Ets100Error as exc:
        if "60001" in str(exc) or "验证码" in str(exc):
            raise client.SmsVerificationRequired(
                "该账号需要在畅言/e听说官方端完成一次设备绑定短信验证",
                phone=phone,
                password=password,
                device_code=device_code,
            ) from exc
        raise


# ---------------------------------------------------------------------------
# 父账户（ecard）
# ---------------------------------------------------------------------------

_CST = timezone(timedelta(hours=8))
_CN_DIGITS = {
    "零": 0, "〇": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4,
    "五": 5, "六": 6, "七": 7, "八": 8, "九": 9,
}
_STAGE_OFFSETS = (("小", 0), ("初", 6), ("高", 9))
_ECARD_FIELDS = (
    "key", "id", "parent_id", "user_account_id", "name", "grade", "status",
    "mobile_status", "out_of_date", "class_id", "class_name", "machine_code_status",
)


def _cn_number(text: str) -> int | None:
    """「三」「十」「十二」「二十三」→ 整数；认不出返回 None。"""
    if not text:
        return None
    if "十" not in text:
        return _CN_DIGITS.get(text) if len(text) == 1 else None
    head, _, tail = text.partition("十")
    if head and head not in _CN_DIGITS:
        return None
    if tail and tail not in _CN_DIGITS:
        return None
    return (_CN_DIGITS.get(head, 1) if head else 1) * 10 + (_CN_DIGITS.get(tail, 0) if tail else 0)


def grade_rank(value: str) -> int:
    """年级折成 1–12 的序数（小一 1 … 高三 12），认不出返回 -1。"""
    text = str(value or "").strip()
    if not text:
        return -1
    match = re.search(r"\d+", text)
    if match:
        year = int(match.group())
    else:
        match = re.search(r"[零〇一二两三四五六七八九十]+", text)
        year = _cn_number(match.group()) if match else None
    if not year:
        return -1
    for prefix, offset in _STAGE_OFFSETS:
        if prefix in text:
            return offset + year
    return year


def manual_switch_is_today(timestamp: float) -> bool:
    try:
        stamp = float(timestamp or 0.0)
    except (TypeError, ValueError):
        return False
    if stamp <= 0.0:
        return False
    try:
        return datetime.fromtimestamp(stamp, _CST).date() == datetime.now(_CST).date()
    except (OverflowError, OSError, ValueError):
        return False


def accounts_from_dicts(items: list[dict] | None) -> list[EcardAccount]:
    accounts: list[EcardAccount] = []
    for item in items or []:
        if isinstance(item, dict):
            accounts.append(
                EcardAccount(**{name: str(item.get(name) or "") for name in _ECARD_FIELDS})
            )
    return accounts


def _account_rank(account: EcardAccount) -> int:
    return max(grade_rank(account.grade), grade_rank(account.name))


def pick_default_account(accounts: list[EcardAccount]) -> EcardAccount | None:
    """最高年级的学生卡；有效卡优先，年级相同时保持接口顺序。"""
    if not accounts:
        return None
    valid = [account for account in accounts if account.is_valid]
    pool = valid or accounts
    best, best_rank = pool[0], _account_rank(pool[0])
    for account in pool[1:]:
        rank = _account_rank(account)
        if rank > best_rank:
            best, best_rank = account, rank
    return best


def select_account(
    accounts: list[EcardAccount],
    manual_id: str = "",
    manual_switch_at: float = 0.0,
) -> EcardAccount | None:
    """今天手动换过卡就沿用那张，否则回到最高年级。"""
    if manual_id and manual_switch_is_today(manual_switch_at):
        hit = next((account for account in accounts if account.id == str(manual_id)), None)
        if hit is not None:
            return hit
    return pick_default_account(accounts)


def apply_default_account(state: AuthState) -> bool:
    """不触网地把会话切回默认学生卡；确有切换时返回 True。"""
    target = select_account(
        accounts_from_dicts(state.accounts), state.ecard_switch_id, state.ecard_switch_at
    )
    if target is None or not target.parent_id:
        return False
    changed = (
        target.id != state.selected_ecard_id
        or target.parent_id != state.parent_account_id
    )
    state.selected_ecard_id = target.id
    state.parent_account_id = target.parent_id
    return changed


def get_ecard_selection(
    token: str,
    manual_id: str = "",
    manual_switch_at: float = 0.0,
) -> dict:
    """POST /m/ecard/list，返回 {parent_account_id, selected, accounts}。"""
    body = client.post(
        "m/ecard/list",
        {
            "sn": client.SN,
            "token": token,
            "version": client.VERSION_LOGIN,
            "system": client.SYSTEM,
            "global_client_version": client.GLOBAL_CLIENT_VERSION,
            "sign_response": 1,
        },
    )

    accounts: list[EcardAccount] = []
    for key, raw in body.items():
        if not isinstance(raw, dict):
            continue
        accounts.append(
            EcardAccount(
                key=key,
                id=str(raw.get("id") or ""),
                parent_id=str(raw.get("parent_id") or ""),
                user_account_id=str(raw.get("user_account_id") or ""),
                name=str(raw.get("name") or ""),
                grade=str(raw.get("grade") or ""),
                status=str(raw.get("status") or ""),
                mobile_status=str(raw.get("mobile_status") or ""),
                out_of_date=str(raw.get("out_of_date") or ""),
                class_id=str(raw.get("class_id") or ""),
                class_name=str(raw.get("class_name") or ""),
                machine_code_status=str(raw.get("machine_code_status") or ""),
            )
        )

    if not accounts:
        raise Ets100Error("未找到任何 e 听说账号信息（ecard/list 为空）")

    selected = select_account(accounts, manual_id, manual_switch_at) or accounts[0]

    if not selected.parent_id:
        raise Ets100Error("账户信息里缺少 parent_id")

    return {
        "parent_account_id": selected.parent_id,
        "selected": selected.to_dict(),
        "accounts": [a.to_dict() for a in accounts],
    }


# ---------------------------------------------------------------------------
# 作业列表
# ---------------------------------------------------------------------------


def get_homework_list(token: str, parent_account_id: str, status: str = STATUS_CURRENT) -> dict:
    """POST /g/homework/list，返回 {base_url, homeworks:[...]}。"""
    body = client.post(
        "g/homework/list",
        {
            "sn": client.SN,
            "token": token,
            "parent_account_id": parent_account_id,
            "limit": "0",
            "status": status,
            "offset": "0",
            "max_end_time": "",
            "max_homework_id": "",
            "min_end_time": "",
            "min_homework_id": "",
            "get_to_do_count": 1,
            "show_old_homework": 1,
            "parent_homework_id": "",
            "get_all_count": 1,
            "check_pass": 1,
            "get_to_overtime_count": 1,
            "version": client.VERSION_LOGIN,
            "system": client.SYSTEM,
            "global_client_version": client.GLOBAL_CLIENT_VERSION,
            "sign_response": 1,
        },
    )

    base_url = str(body.get("base_url") or client.CDN_BASE_URL)
    homeworks: list[dict] = []
    for item in body.get("data") or []:
        if not isinstance(item, dict):
            continue
        struct = item.get("struct") or {}
        contents = []
        for content in struct.get("contents") or []:
            if not isinstance(content, dict):
                continue
            contents.append(
                {
                    "group_name": str(content.get("group_name") or ""),
                    "url": str(content.get("url") or ""),
                    "real_id": str(content.get("real_id") or content.get("entity_id") or ""),
                    "code_id": str(content.get("code_id") or ""),
                    "first_type_name": str(content.get("first_type_name") or ""),
                }
            )
        point = item.get("point")
        homeworks.append(
            {
                "id": str(item.get("id") or ""),
                "name": str(item.get("name") or "未命名作业"),
                "contents": contents,
                "set_type": int(item.get("set_type") or 0),
                "pk": int(item.get("pk") or 0),
                "resource_id": str(item.get("resource_id") or ""),
                "set_id": str(item.get("set_id") or ""),
                "total_score": float(item.get("total_score") or 0.0),
                "point": None if point is None else float(point),
                "use_time": int(item.get("use_time") or 0),
                "status": str(item.get("status") or status),
                "end_time": str(item.get("end_time") or ""),
                "start_time": str(
                    item.get("start_time")
                    or item.get("begin_time")
                    or item.get("create_time")
                    or item.get("publish_time")
                    or ""
                ),
                # 官方模板包：逐题分值 / 题型名 / 题号顺序的权威来源
                "template": {
                    "url": str((struct.get("template") or {}).get("url") or ""),
                    "size": int((struct.get("template") or {}).get("size") or 0),
                    "id": str((struct.get("template") or {}).get("id") or ""),
                },
                # 官方卷面总分与考试地区（上海卷 engine_area=shanghai）
                "total_point": float(item.get("total_point") or 0.0),
                "engine_area": str(item.get("engine_area") or ""),
            }
        )

    return {"base_url": base_url, "homeworks": homeworks}
