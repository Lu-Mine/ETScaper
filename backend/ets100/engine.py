"""自动完成执行引擎（对齐 AutoCompleteEngine.run + AutoCompleteUploader）。

流程：
  下载资源包 + 解析出题 → checkstart → 官方 res.json 探针 → /m/homework/info 预读
  → score-drop → 逐题满分归一 → 目标 ISE 分配 + 配平 → ppr-res → 逐题 sync-v2
  → set-use-time → report-score → submit → 回读（必要时裸重试一次 report-score）。
"""

from __future__ import annotations

import inspect
import json
import math
import os
import random
import shutil
import tempfile
import threading
import time
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait
from dataclasses import dataclass, field
from datetime import datetime
from typing import Callable

from . import auth, client, paper, scoring, tts
from .client import Ets100Error, TokenExpired

OFFICIAL_ABS_TOLERANCE = 0.05
OFFICIAL_PERCENT_TOLERANCE = 2.0
OFFICIAL_MISMATCH_MATERIAL = 0.5

STAGE_LABELS = [
    "[1/8] 正在初始化 ETS 会话...",
    "[2/8] 正在拉取作业结构与题目信息...",
    "[3/8] 正在生成作答数据...",
    "[4/8] 正在逐题处理作答...",
    "[5/8] 正在提交作答数据...",
    "[6/8] 正在上报逐题成绩...",
    "[7/8] 正在同步用时并提交作业终审...",
    "[8/8] 正在核对云端作业成绩入库...",
]

# App 里 `voice_mode=silent` 同款静音 mp3 占位：TTS 不可用或未取到文本时兜底
SILENT_MP3_STUB = bytes([0xFF, 0xFB, 0x90, 0x00]) + bytes(32)
TTS_WORKERS = 4



class AutoCompleteError(Ets100Error):
    """可直接展示给用户的业务错误。"""


class TaskCancelled(Exception):
    """用户手动终止任务。"""

    def __init__(self, message: str, payload: dict | None = None):
        super().__init__(message)
        self.payload = payload or {}


@dataclass
class Session:
    token: str
    parent_id: str


@dataclass
class OfficialSnapshot:
    total_point: float = 0.0
    score_rows: list[dict] = field(default_factory=list)
    point_before: float | None = None


@dataclass
class Readback:
    use_time: int | None = None
    submit_time: str | None = None
    point: float | None = None


@dataclass
class FullPoints:
    total: float
    points: list[float]
    orders: list[int]


@dataclass
class Ledger:
    total: float
    ise_contributions: list[float]
    recorded_contributions: list[float]


# ---------------------------------------------------------------------------
# 小工具（对齐 AutoCompleteValueUtils）
# ---------------------------------------------------------------------------


def round2(value: float) -> float:
    """kotlin.math.round 语义：四舍五入远离零（round half up toward +inf）。"""
    return math.floor(value * 100 + 0.5) / 100 if value >= 0 else -math.floor(-value * 100 + 0.5) / 100


def format2(value: float) -> str:
    return f"{round2(value):.2f}"


def _json_double(value) -> float | None:
    if value is None or isinstance(value, bool):
        return None
    try:
        return float(value)
    except (TypeError, ValueError):
        return None


def _json_int(value) -> int | None:
    if value is None or isinstance(value, bool):
        return None
    try:
        return int(value)
    except (TypeError, ValueError):
        return None


ProgressFn = Callable[[int, int, str, int, int], None]

_WORK_DIR_PREFIX = "ets100_auto_"
_WORK_DIR_TTL = 6 * 3600.0


def _prune_stale_work_dirs(max_age: float = _WORK_DIR_TTL) -> None:
    """任务目录只在本次解析里用得上：清掉超过 max_age 的旧目录。

    正常收尾时 pkgcache 里的整包 zip 会被删掉，但解析被取消、进程被重启或
    被 cgroup 杀掉时 finally 来不及跑，残留的 zip 里带着整份音视频素材，
    几十个任务攒下来就是几百 MB，所以每次开工顺手扫一遍。
    """
    base = tempfile.gettempdir()
    now = time.time()
    try:
        names = os.listdir(base)
    except OSError:
        return
    for name in names:
        if not name.startswith(_WORK_DIR_PREFIX):
            continue
        path = os.path.join(base, name)
        try:
            if now - os.path.getmtime(path) < max_age:
                continue
        except OSError:
            continue
        shutil.rmtree(path, ignore_errors=True)


class AutoCompleteEngine:
    def __init__(
        self,
        state: auth.AuthState,
        state_path: str = "",
        work_dir: str = "",
        cancel: threading.Event | None = None,
        use_tts: bool = True,
    ):
        self.state = state
        self.state_path = state_path
        self.work_dir = work_dir or tempfile.mkdtemp(prefix=_WORK_DIR_PREFIX)
        if not work_dir:
            _prune_stale_work_dirs()
        self.diagnostics: dict = {}
        self.cancel = cancel
        self.use_tts = use_tts
        self.tts_stats = {"generated": 0, "fallback": 0, "skipped": 0, "reason": ""}
        self._packages: list[dict] = []
        self._contents_total = 0

    # ------------------------------------------------------------------
    # 取消
    # ------------------------------------------------------------------

    def stopped(self) -> bool:
        return bool(self.cancel and self.cancel.is_set())

    def check_cancel(self, where: str = "", payload: dict | None = None) -> None:
        if self.stopped():
            raise TaskCancelled(f"任务已终止（{where}）" if where else "任务已终止", payload)

    # ------------------------------------------------------------------
    # 会话
    # ------------------------------------------------------------------

    def resolve_session(self) -> Session:
        token = self.state.token
        parent_id = self.state.parent_account_id
        if not token:
            raise AutoCompleteError("尚未登录易听说账号")
        if not parent_id:
            raise AutoCompleteError("尚未获取 parent_account_id（请先登录）")
        return Session(token=token, parent_id=parent_id)

    def _renew(self, session: Session) -> str:
        """token 过期：用保存的账号密码重新登录。

        多任务并行时可能同时过期，重登和落盘都放在 token 锁里，避免互相覆盖。
        """
        if not (self.state.phone and self.state.password):
            raise AutoCompleteError("登录态已失效，且没有保存账号密码，无法自动重新登录")
        with auth.token_guard():
            # 别的线程可能已经刷过了，直接用新 token 请求一次即可
            current = self.state.token
            if current and current != session.token:
                session.token = current
                return current
            try:
                token = auth.login_with_fallback(
                    self.state.phone, self.state.password, self.state.device_code
                )
            except Ets100Error as exc:
                raise AutoCompleteError(f"易听说登录已过期，请重新登录后再试（{exc}）") from exc
            session.token = token
            self.state.token = token
            self.state.save(self.state_path)
            return token

    def _call(self, session: Session, fn: Callable[[str], dict]) -> dict:
        try:
            return fn(session.token)
        except TokenExpired:
            token = self._renew(session)
            return fn(token)

    # ------------------------------------------------------------------
    # 官方数据探针
    # ------------------------------------------------------------------

    def probe_official_res(self, paper_result: paper.Paper, homework: dict) -> dict | None:
        if paper_result.res_json:
            parsed = scoring.parse_official_res(paper_result.res_json)
            if parsed:
                return parsed
        try:
            body = client.post(
                "m/homework/struct",
                {
                    **client.common_params(self.state.token),
                    "homework_id": _homework_id_value(homework["id"]),
                    "resource_id": homework.get("resource_id") or "",
                    "parent_account_id": self.state.parent_account_id,
                },
            )
        except Ets100Error:
            return None
        struct = _parse_struct_dict(body)
        if not struct:
            return None
        template_url = struct.get("template_url") or struct.get("url") or ""
        if not template_url:
            return None
        dest = os.path.join(self.work_dir, "template")
        try:
            self._fetch_package(
                client.resolve_cdn_url(client.CDN_BASE_URL, template_url), dest
            )
            res_json = _find_res_json(dest)
        except Ets100Error:
            return None
        if not res_json:
            return None
        return scoring.parse_official_res(res_json)

    def read_official_snapshot(
        self, session: Session, homework: dict, resource_id: str
    ) -> OfficialSnapshot:
        try:
            body = self._call(
                session,
                lambda token: client.post(
                    "m/homework/info",
                    {
                        **client.common_params(token),
                        "version": "2",
                        "homework_id": _homework_id_value(homework["id"]),
                        "resource_id": resource_id or "58",
                        "parent_account_id": session.parent_id,
                    },
                ),
            )
        except Ets100Error:
            return OfficialSnapshot()
        rows = [r for r in (body.get("score") or []) if isinstance(r, dict)]
        return OfficialSnapshot(
            total_point=_json_double(body.get("total_point")) or 0.0,
            score_rows=rows,
            point_before=_json_double(body.get("point")),
        )

    def read_homework_info(
        self, session: Session, homework: dict, resource_id: str
    ) -> Readback:
        try:
            body = self._call(
                session,
                lambda token: client.post(
                    "m/homework/info",
                    {
                        **client.common_params(token),
                        "version": "2",
                        "homework_id": _homework_id_value(homework["id"]),
                        "resource_id": resource_id,
                        "parent_account_id": session.parent_id,
                    },
                ),
            )
        except Ets100Error:
            return Readback()
        use_time = (
            _json_int(body.get("use_time"))
            or _json_int(body.get("submit_use_time"))
            or _json_int(body.get("homework_use_time"))
        )
        submit_time = str(body.get("submit_time") or "") or None
        return Readback(use_time=use_time, submit_time=submit_time, point=_json_double(body.get("point")))

    # ------------------------------------------------------------------
    # 分值归一
    # ------------------------------------------------------------------

    def normalize_full_points(
        self,
        questions: list,
        official_res: dict | None,
        snapshot: OfficialSnapshot,
        raw_paper_point: float,
        is_pk_or_vocab: bool,
        is_beijing: bool,
    ) -> FullPoints:
        count = len(questions)
        points: list[float] = []
        for q in questions:
            value = float(getattr(q, "point", 0.0) or 0.0)
            if value <= 0.0 or abs(value - 100.0) < 0.01:
                value = 1.0
            points.append(round2(value))

        sum_questions_point = round2(sum(points))
        if is_pk_or_vocab:
            paper_total = 100.0
        elif snapshot.total_point > 0:
            paper_total = round2(snapshot.total_point)
        elif sum_questions_point > 0:
            paper_total = sum_questions_point
        elif raw_paper_point > 0 and abs(raw_paper_point - 100.0) >= 0.01:
            paper_total = raw_paper_point
        else:
            paper_total = 40.0 if is_beijing else 30.0

        mapping = scoring.map_official_res_to_questions(official_res, questions)
        orders = list(mapping.get("orders") or [])
        if mapping.get("mode") == "section_scaled" and orders:
            orders = []

        if mapping.get("available") and mapping.get("points"):
            points = [round2(p) for p in mapping["points"]]
            official_sum = round2(sum(points))
            if official_sum > 0:
                if (
                    snapshot.total_point <= 0
                    or abs(official_sum - round2(snapshot.total_point)) <= 0.01
                    or mapping.get("legacy_match")
                ):
                    paper_total = official_sum
                else:
                    paper_total = round2(snapshot.total_point)
        elif count > 0 and paper_total > 0:
            if snapshot.score_rows:
                weights = self.official_weights(questions, snapshot.score_rows)
            else:
                weights = [p if p > 0 else 1.0 for p in points]
            sum_weight = sum(weights) or float(count)
            scale = paper_total / sum_weight
            points = [round2(w * scale) for w in weights]
            diff = round2(paper_total - sum(points))
            if diff != 0.0 and points:
                points[-1] = round2(points[-1] + diff)

        if len(points) != count:
            points = [round2(float(getattr(q, "point", 0.0) or 0.0) or 1.0) for q in questions]

        return FullPoints(
            total=round2(paper_total),
            points=points,
            orders=orders if len(orders) == count else [],
        )

    def official_weights(self, questions: list, rows: list[dict]) -> list[float]:
        by_entity: dict[str, list[dict]] = {}
        for row in rows:
            by_entity.setdefault(str(row.get("entity_id") or ""), []).append(row)

        def section_weight(entity_id: str) -> float:
            section_rows = by_entity.get(entity_id) or []
            values = []
            for row in section_rows:
                for key in ("standard_score", "real_score"):
                    value = _json_double(row.get(key))
                    if value is not None and value > 0:
                        values.append(value)
                        break
            if not values:
                return 0.0
            return sum(values) / len(values) * len(section_rows)

        section_of = []
        for q in questions:
            key = (
                str(getattr(q, "entity_id", "") or "")
                or str(getattr(q, "section_caption", "") or "")
                or f"sec{getattr(q, 'section_order', 0)}"
            )
            section_of.append(key)

        counts: dict[str, int] = {}
        for key in section_of:
            counts[key] = counts.get(key, 0) + 1

        weights_by_section = {}
        for key, value in counts.items():
            weight = section_weight(key)
            weights_by_section[key] = (weight / value) if weight > 0 else 1.0

        return [weights_by_section.get(key, 1.0) for key in section_of]

    # ------------------------------------------------------------------
    # 账本
    # ------------------------------------------------------------------

    def build_ledger(self, question_results: list[dict], points: list[float]) -> Ledger:
        ise_contribs: list[float] = []
        recorded: list[float] = []
        for index, result in enumerate(question_results):
            point = points[index] if index < len(points) else result["max_score"]
            ise_contribs.append(_official_contribution(result["ise_score"], point))
            recorded.append(min(max(0.0, point), max(0.0, result["awarded_score"])))
        return Ledger(
            total=round2(sum(ise_contribs)),
            ise_contributions=ise_contribs,
            recorded_contributions=recorded,
        )

    def classify_official_readback(
        self, point: float | None, reported: float, score_rate_pct: float, paper_total: float
    ) -> tuple[str | None, float | None]:
        if point is None:
            return None, None
        if abs(point - reported) <= OFFICIAL_ABS_TOLERANCE:
            return "absolute", point
        if 0.0 <= point <= 100.0 and abs(point - score_rate_pct) <= OFFICIAL_PERCENT_TOLERANCE:
            absolute = (
                math.floor(point * paper_total / 100.0 * 1000.0 + 0.5) / 1000.0
                if paper_total > 0
                else None
            )
            return "percent", absolute
        return "unknown", None

    def official_minus_reported(
        self,
        unit: str | None,
        point: float | None,
        absolute_point: float | None,
        reported: float,
        paper_total: float,
    ) -> float | None:
        if point is None:
            return None
        if unit in ("absolute", "percent") and absolute_point is not None:
            return round((absolute_point - reported) * 1000.0) / 1000.0
        if unit == "unknown":
            ceiling = max(paper_total, reported)
            if 0.0 <= point <= ceiling:
                return round((point - reported) * 1000.0) / 1000.0
        return None

    def shareable_retry(self, unit: str | None, delta: float | None, paper_total: float) -> bool:
        if delta is None or unit == "percent":
            return False
        material = max(OFFICIAL_MISMATCH_MATERIAL, 0.01 * paper_total)
        return delta < -material

    # ------------------------------------------------------------------
    # TTS 音频
    # ------------------------------------------------------------------

    def prefetch_tts(self, questions: list, stage: ProgressFn | None = None) -> dict[int, bytes]:
        """并发合成口语题音频，返回 下标 → MP3 字节。

        合成失败的题留空，上传时回退静音占位：分数由 `sync-v2` 直接报，
        音频只是过格式与时长检查的载体，不能因为它让整卷失败。
        """
        audio: dict[int, bytes] = {}
        if not self.use_tts:
            self.tts_stats["reason"] = "已关闭"
            return audio
        if not tts.available():
            self.tts_stats["reason"] = "edge-tts 未安装"
            return audio

        targets: list[tuple[int, str]] = []
        for index, question in enumerate(questions):
            is_choose = scoring.classify_question_type(
                str(getattr(question, "category", "") or ""),
                str(getattr(question, "type_name", "") or ""),
                list(getattr(question, "options", []) or []),
            )[1]
            if is_choose:
                self.tts_stats["skipped"] += 1
                continue
            text = tts.normalize(
                str(getattr(question, "tts_text", "") or "")
                or str(getattr(question, "question_text", "") or "")
            )
            if not text:
                self.tts_stats["skipped"] += 1
                continue
            targets.append((index, text))

        if not targets:
            return audio

        total = len(targets)
        done = 0
        with ThreadPoolExecutor(max_workers=TTS_WORKERS) as pool:
            futures = {pool.submit(tts.synthesize, text): index for index, text in targets}
            pending = set(futures)
            while pending:
                if self.stopped():
                    for future in pending:
                        future.cancel()
                    raise TaskCancelled("任务已终止（语音合成阶段）")
                finished, pending = wait(pending, timeout=0.5, return_when=FIRST_COMPLETED)
                for future in finished:
                    index = futures[future]
                    try:
                        payload = future.result()
                    except Exception:  # noqa: BLE001
                        payload = None
                    if payload:
                        audio[index] = payload
                        self.tts_stats["generated"] += 1
                    else:
                        self.tts_stats["fallback"] += 1
                    done += 1
                    if stage:
                        stage(
                            2,
                            int(28 + 20 * done / max(1, total)),
                            f"[3/8] 正在合成语音 {done}/{total}",
                            done,
                            total,
                        )

        self.tts_stats["reason"] = tts.disabled_reason()
        return audio

    # ------------------------------------------------------------------
    # 缺题诊断
    # ------------------------------------------------------------------

    def build_diagnostics(
        self,
        homework: dict,
        paper_result: paper.Paper,
        questions: list,
    ) -> dict:
        """把「期望的大题」与「实际解析出的大题」逐项对齐。

        期望来自官方模板 res.json（exam_type_list），实际来自解析结果按
        section_caption 聚合。缺哪个大题、少几题、少几分，一眼可见。
        """
        expected: list[dict] = []
        res_json = paper_result.res_json or {}
        try:
            sections = paper.template_sections(res_json)
        except Exception:
            sections = []
        # 同一个大题名在官方模板里可能拆成多个 section（北京初中「听后选择」= st2/st3/st4），
        # 解析侧又是按标题合并的，所以期望值也必须先按大题名合并，否则会误报「多题 + 缺题」。
        for section in sections:
            points = [value for value in section.points if value is not None]
            name = section.title or section.structure or f"大题{section.order}"
            count = len(section.question_numbers) or len(points)
            existing = next((item for item in expected if item["name"] == name), None)
            if existing is None:
                expected.append(
                    {
                        "name": name,
                        "structure": section.structure,
                        "count": count,
                        "score": round(sum(points), 2) if points else None,
                    }
                )
            else:
                existing["count"] += count
                if points:
                    existing["score"] = round(
                        float(existing["score"] or 0.0) + sum(points), 2
                    )

        actual: list[dict] = []
        by_caption: dict[str, dict] = {}
        for question in questions:
            caption = str(getattr(question, "section_caption", "") or "") or str(
                getattr(question, "type_name", "") or ""
            )
            row = by_caption.get(caption)
            if row is None:
                row = {
                    "name": caption or "未命名题型",
                    "structure": str(getattr(question, "category", "") or ""),
                    "count": 0,
                    "score": 0.0,
                }
                by_caption[caption] = row
                actual.append(row)
            row["count"] += 1
            try:
                row["score"] += float(getattr(question, "point", 0.0) or 0.0)
            except (TypeError, ValueError):
                pass
        for row in actual:
            row["score"] = round(row["score"], 2)

        rows: list[dict] = []
        unmatched_actual = list(actual)
        for item in expected:
            match = next(
                (row for row in unmatched_actual if row["name"] == item["name"]), None
            )
            if match is None and item["structure"]:
                match = next(
                    (
                        row
                        for row in unmatched_actual
                        if row["structure"] and row["structure"] == item["structure"]
                    ),
                    None,
                )
            if match is not None:
                unmatched_actual.remove(match)
            got = int(match["count"]) if match else 0
            rows.append(
                {
                    "name": item["name"],
                    "structure": item["structure"] or (match or {}).get("structure", ""),
                    "expected_count": int(item["count"]),
                    "actual_count": got,
                    "expected_score": item["score"],
                    "actual_score": round(float((match or {}).get("score") or 0.0), 2),
                    "status": (
                        "ok"
                        if got and got == int(item["count"])
                        else ("缺题" if got else "整个大题缺失")
                        if got < int(item["count"])
                        else "多题"
                    ),
                }
            )
        for row in unmatched_actual:
            rows.append(
                {
                    "name": row["name"],
                    "structure": row["structure"],
                    "expected_count": 0,
                    "actual_count": int(row["count"]),
                    "expected_score": None,
                    "actual_score": row["score"],
                    "status": "模板外题型",
                }
            )

        # 每个资源包是否真的产出了题目：按 content.json 的 info.stid 对 entity_id
        produced = {str(getattr(question, "entity_id", "") or "") for question in questions}
        packages = []
        for package in self._packages:
            entity = str(package.get("entity_id") or "")
            packages.append(
                {
                    "dir": package.get("dir", ""),
                    "structure": package.get("structure", ""),
                    "entity_id": entity,
                    "parsed": bool(entity) and entity in produced,
                }
            )

        missing_questions = sum(
            max(0, row["expected_count"] - row["actual_count"]) for row in rows
        )
        missing_sections = [
            row["name"]
            for row in rows
            if row["status"] in ("整个大题缺失", "缺题")
        ]
        extra_questions = sum(
            max(0, row["actual_count"] - row["expected_count"]) for row in rows
        )
        if not rows:
            summary = "未拿到官方模板，题量无法与官方对账"
        elif not missing_questions and not extra_questions:
            summary = "题量与官方模板一致"
        else:
            parts = []
            if missing_questions:
                parts.append(f"比官方模板少 {missing_questions} 题：" + "、".join(missing_sections))
            if extra_questions:
                parts.append(f"比官方模板多 {extra_questions} 题")
            summary = "；".join(parts)
        unparsed = [pkg["dir"] for pkg in packages if not pkg["parsed"]]

        return {
            "packages": packages,
            "package_count": len(packages),
            "contents_count": self._contents_total,
            "unparsed_packages": unparsed,
            "template": "已命中" if res_json else "未找到",
            "engine_area": homework.get("engine_area") or "",
            "sections": rows,
            "missing_questions": missing_questions,
            "missing_sections": missing_sections,
            "summary": summary,
            "tts": dict(self.tts_stats),
        }

    # ------------------------------------------------------------------
    # 逐题上传产物
    # ------------------------------------------------------------------

    def upload_artifacts(
        self,
        token: str,
        question,
        text: str,
        ise: float,
        is_choose: bool,
        index: int,
        audio: bytes | None = None,
    ) -> dict:
        result = {
            "upload_file_id": "",
            "upload_file_url": "",
            "detail_file_id": "",
            "detail_file_url": "",
        }
        self.check_cancel("上传作答文件前")

        try:
            body = client.post("m/file/pre-upload", client.common_params(token))
            result["upload_file_id"] = str(body.get("id") or "")
        except Ets100Error:
            pass

        if not is_choose and result["upload_file_id"]:
            try:
                config = client.post(
                    "system/oss-config",
                    {**client.common_params(token), "type": "audio", "id": result["upload_file_id"]},
                )
                result["upload_file_url"] = client.oss_upload_form(
                    host=str(config.get("host") or ""),
                    dir_name=str(config.get("dir") or ""),
                    file_name=f"{result['upload_file_id']}.mp3",
                    access_id=str(config.get("accessid") or ""),
                    policy=str(config.get("policy") or ""),
                    signature=str(config.get("signature") or ""),
                    callback=str(config.get("callback") or ""),
                    content=audio or SILENT_MP3_STUB,
                )
            except Ets100Error:
                pass

        profile = scoring.profile_for_ise(ise)
        xml = scoring.generate_score_xml(
            text=text,
            profile=profile,
            category=str(getattr(question, "category", "") or ""),
            seed=index,
        )

        try:
            body = client.post("m/file/pre-upload", client.common_params(token))
            result["detail_file_id"] = str(body.get("id") or "")
        except Ets100Error:
            pass

        if result["detail_file_id"]:
            try:
                config = client.post(
                    "system/oss-config",
                    {**client.common_params(token), "type": "xml", "id": result["detail_file_id"]},
                )
                result["detail_file_url"] = client.oss_upload_form(
                    host=str(config.get("host") or ""),
                    dir_name=str(config.get("dir") or ""),
                    file_name=f"{result['detail_file_id']}.xml",
                    access_id=str(config.get("accessid") or ""),
                    policy=str(config.get("policy") or ""),
                    signature=str(config.get("signature") or ""),
                    callback=str(config.get("callback") or ""),
                    content=xml.encode("utf-8"),
                )
            except Ets100Error:
                pass

        return result

    # ------------------------------------------------------------------
    # 主流程
    # ------------------------------------------------------------------

    def run(
        self,
        homework: dict,
        target_ratio: float = 0.95,
        on_stage: ProgressFn | None = None,
        use_time: int | None = None,
        section_scores: list[dict] | None = None,
        listening_strong: bool = False,
    ) -> dict:
        stage = on_stage or (lambda *args: None)
        self.check_cancel("启动前")
        session = self.resolve_session()

        stage(0, 5, STAGE_LABELS[0], 0, 0)

        # ── 阶段 2：下载资源包 + 解析出题 ──
        stage(1, 10, STAGE_LABELS[1], 0, 0)
        if "on_progress" in inspect.signature(self.download_paper).parameters:
            paper_result = self.download_paper(
                homework,
                on_progress=lambda info: stage(
                    1,
                    10 + int(info.get("progress", 0) * 0.15),
                    f"[2/8] {info.get('label') or '正在下载资源包...'}",
                    int(info.get("pkg_index") or 0),
                    int(info.get("pkg_total") or 0),
                ),
            )
        else:
            paper_result = self.download_paper(homework)
        questions = list(paper_result.questions)
        if not questions:
            raise AutoCompleteError("作业解析后没有任何题目，请确认该作业包含可作答的题型")
        self.check_cancel("解析完成后")

        resource_id = homework.get("resource_id") or "58"
        set_type = int(homework.get("set_type") or 0)
        status_code = homework.get("status") or auth.STATUS_CURRENT
        name_lower = str(homework.get("name") or "").lower()
        is_pk_or_vocab = int(homework.get("pk") or 0) == 1 or set_type == 6 or any(
            key in name_lower for key in ("词汇", "单词", "默写", "pk", "word")
        )
        is_beijing = "北京" in str(homework.get("name") or "")

        # checkstart：官方会下发最新的 resource_id
        try:
            started = self._call(
                session,
                lambda token: client.post(
                    "g/homework/checkstart",
                    {
                        **client.common_params(token),
                        "homework_id": _homework_id_value(homework["id"]),
                    },
                ),
            )
            nxt = str(started.get("resource_id") or started.get("id") or "")
            if nxt and nxt != "0":
                resource_id = nxt
        except Ets100Error:
            pass

        official_res = self.probe_official_res(paper_result, homework)
        official_orders = list((official_res or {}).get("orders") or [])

        snapshot = self.read_official_snapshot(session, homework, resource_id)

        try:
            self._call(
                session,
                lambda token: client.post(
                    "g/homework/score-drop",
                    {
                        **client.common_params(token),
                        "homework_id": _homework_id_value(homework["id"]),
                        "resource_id": "",
                        "seq_id": "",
                    },
                ),
            )
        except Ets100Error:
            pass

        stage(2, 25, STAGE_LABELS[2], len(questions), 0)

        # ── 逐题满分归一 ──
        full_points = self.normalize_full_points(
            questions=questions,
            official_res=official_res,
            snapshot=snapshot,
            raw_paper_point=float(paper_result.total_score or 0.0),
            is_pk_or_vocab=is_pk_or_vocab,
            is_beijing=is_beijing,
        )
        official_orders = full_points.orders or official_orders

        paper_total = full_points.total
        if paper_total <= 0:
            raise AutoCompleteError("该作业缺少卷面总分，无法生成目标分")

        ratio = max(0.0, min(target_ratio, 0.95))

        # ── 目标 ISE + 配平（客观题只给 0 / 满分）──
        all_or_nothing = [
            scoring.classify_question_type(
                str(getattr(q, "category", "") or ""),
                str(getattr(q, "type_name", "") or ""),
                list(getattr(q, "options", []) or []),
            )[1]
            for q in questions
        ]
        custom_sections = [dict(item) for item in (section_scores or []) if isinstance(item, dict)]
        score_mode = "sections" if custom_sections else "ratio"
        section_results: list[dict] = []
        listening_bias: dict = {}

        if custom_sections:
            ise_scores, awarded_scores, section_results = scoring.allocate_by_section_targets(
                questions=questions,
                section_targets=custom_sections,
                full_points=full_points.points,
                objective_flags=all_or_nothing,
                default_ratio=ratio,
                seed=random.randrange(1 << 62),
            )
            target_total = round2(sum(awarded_scores))
        else:
            target_total = round2(paper_total * ratio)
            if listening_strong:
                # 听力做得好：先把听力失分锁死在指定几道上，缺口留给口语大题
                ise_scores, awarded_scores, listening_bias = scoring.allocate_with_listening_bias(
                    questions=questions,
                    full_points=full_points.points,
                    objective_flags=all_or_nothing,
                    target_total=target_total,
                    target_rate_percent=ratio * 100.0,
                    is_shanghai=_is_shanghai_paper(homework, paper_result),
                    seed=random.randrange(1 << 62),
                )
            else:
                auto_target_rate = (target_total / paper_total * 100.0) if paper_total > 0 else 0.0
                ise_scores, awarded_scores = scoring.calc_target_ise_scores_by_full(
                    target_rate_percent=auto_target_rate,
                    full_points=full_points.points,
                    all_or_nothing=all_or_nothing,
                    seed=random.randrange(1 << 62),
                )
                ise_scores, awarded_scores = scoring.reconcile_ise_scores_to_target(
                    ise_scores=ise_scores,
                    awarded_scores=awarded_scores,
                    full_points=full_points.points,
                    target_total=target_total,
                    objective_flags=all_or_nothing,
                )
        if len(ise_scores) != len(questions) or len(awarded_scores) != len(questions):
            ise_scores = [0.0] * len(questions)
            awarded_scores = list(full_points.points)
        if not section_results:
            for sec in scoring.group_questions_into_sections(questions, full_points.points, all_or_nothing):
                idxs = sec["question_indices"]
                sec_awarded = round2(sum(awarded_scores[i] for i in idxs if i < len(awarded_scores)))
                section_results.append({
                    "index": sec["index"],
                    "name": sec["name"],
                    "kind": sec["kind"],
                    "question_count": sec["question_count"],
                    "target_score": sec_awarded,
                    "awarded_score": sec_awarded,
                    "max_score": sec["max_score"],
                })

        # ppr-res：非 PK / 非模拟卷才有
        if not is_pk_or_vocab and questions:
            self.check_cancel("绑定题目顺序前")
            batch = [
                {"entity_id": str(getattr(q, "entity_id", "") or ""), "order": index}
                for index, q in enumerate(questions)
            ]
            try:
                self._call(
                    session,
                    lambda token: client.post(
                        "g/set/ppr-res", {**client.common_params(token), "batch": batch}
                    ),
                )
            except Ets100Error:
                pass

        # ── TTS：先并发合成口语题音频，再进提交循环 ──
        stage(2, 22, "[3/8] 正在合成语音...", 0, 0)
        audio_by_index = self.prefetch_tts(questions, stage)
        self.check_cancel("语音合成完成后")

        # ── 逐题 sync-v2 ──
        actual_set_id = homework.get("set_id") or homework["id"]
        homework_id_value = _homework_id_value(homework["id"])
        session_seq_id = f"{int(time.time() * 1000)}{random.randint(0, 9999):04d}"
        section_wise_orders = _section_wise_orders(questions)

        cumulative_use_time = 0
        custom_total_time = max(1, int(use_time)) if use_time is not None and int(use_time) > 0 else None
        time_weights = [10 if flag else 15 for flag in all_or_nothing]
        total_time_weight = sum(time_weights) or max(1, len(questions))
        cum_time_weight = 0
        question_results: list[dict] = []

        for index, question in enumerate(questions):
            # 一旦动过 sync-v2，服务端就已经记账；终止要如实告诉用户进度到哪
            self.check_cancel(
                f"第 {index + 1} 题提交前",
                {
                    "synced": len(question_results),
                    "total": len(questions),
                    "note": "已提交的题目已写入官方记录，未上报总分",
                },
            )
            q_point = full_points.points[index] if index < len(full_points.points) else 0.0
            q_score = ise_scores[index] if index < len(ise_scores) else 5.0
            awarded = awarded_scores[index] if index < len(awarded_scores) else round2(q_point)

            _, is_choose = scoring.classify_question_type(
                str(getattr(question, "category", "") or ""),
                str(getattr(question, "type_name", "") or ""),
                list(getattr(question, "options", []) or []),
            )
            cum_time_weight += time_weights[index] if index < len(time_weights) else (10 if is_choose else 15)
            if custom_total_time is not None:
                if index == len(questions) - 1:
                    cumulative_use_time = custom_total_time
                else:
                    projected = max(1, int(round(custom_total_time * cum_time_weight / total_time_weight)))
                    cumulative_use_time = max(cumulative_use_time, min(custom_total_time, projected))
            else:
                cumulative_use_time += 10 if is_choose else 15

            client_time = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
            answers = list(getattr(question, "answers", []) or [])
            if is_choose:
                ans_val = str(getattr(question, "choose", "") or "")
                if not ans_val:
                    ans_val = (answers[0].strip()[:1] if answers else "") or "A"
            else:
                ans_val = str(getattr(question, "tts_text", "") or "") or str(
                    getattr(question, "question_text", "") or ""
                )

            choose_id = str(getattr(question, "choose_id", "") or "") if is_choose else ""
            category_for_detail = "choose" if is_choose else str(getattr(question, "category", "") or "")
            detail_json = scoring.build_score_detail(
                ise=q_score, category=category_for_detail, choose=ans_val if is_choose else "", choose_id=choose_id
            )

            if is_choose:
                answer_text = str(getattr(question, "question_text", "") or "") or ans_val
            else:
                answer_text = str(getattr(question, "tts_text", "") or "") or str(
                    getattr(question, "question_text", "") or ""
                )

            artifacts = self.upload_artifacts(
                token=session.token,
                question=question,
                text=answer_text,
                ise=q_score,
                is_choose=is_choose,
                index=index,
                audio=audio_by_index.get(index),
            )

            sync_order = _resolve_sync_order(index, question, official_orders, section_wise_orders)

            sync_params = {
                "homework_id": homework_id_value,
                "resource_id": resource_id,
                "set_id": actual_set_id,
                "entity_id": str(getattr(question, "entity_id", "") or ""),
                "order": sync_order,
                "score": format2(q_score),
                "correct": 1,
                "auto_submit": 1,
                "use_time": cumulative_use_time,
                "graduation": 0.125,
                "upload_file_id": artifacts["upload_file_id"],
                "upload_file_url": artifacts["upload_file_url"],
                "detail_file_id": artifacts["detail_file_id"],
                "detail_file_url": artifacts["detail_file_url"],
                "score_detail": detail_json,
                "serial_id": "0",
                "mistake_id": "",
                "client_time": client_time,
                "version": "2",
                "mark_service": 1,
                "seq_id": session_seq_id,
                "spx_file_url": "",
                "mark_trace_id": json.dumps({"engine": "cloud"}, separators=(",", ":")),
            }

            try:
                self._call(
                    session,
                    lambda token: client.post(
                        "m/audio/sync-v2", {**client.common_params(token), **sync_params}
                    ),
                )
            except Ets100Error as exc:
                if isinstance(exc, TokenExpired):
                    raise AutoCompleteError("第 %d 题同步时登录态失效且刷新失败" % (index + 1)) from exc
                raise AutoCompleteError(
                    f"第 {index + 1} 题云端答题同步失败：{exc}"
                ) from exc

            question_results.append(
                {
                    "order": index + 1,
                    "type_name": str(getattr(question, "type_name", "") or ""),
                    "text": str(getattr(question, "question_text", "") or "")[:80],
                    "awarded_score": round2(awarded),
                    "max_score": round2(q_point),
                    "ise_score": round2(q_score),
                }
            )

            stage(
                3,
                int(48 + 37 * (index + 1) / max(1, len(questions))),
                f"[4/8] 正在处理第 {index + 1}/{len(questions)} 题: "
                + (str(getattr(question, "question_text", "") or "")[:24]
                   or str(getattr(question, "type_name", "") or "")),
                index + 1,
                len(questions),
            )

        # ── 上报总分 ──
        self.check_cancel("上报总分前")
        ledger = self.build_ledger(question_results, full_points.points)
        recorded_total = round2(sum(ledger.recorded_contributions))
        drift = max(
            (abs(ledger.ise_contributions[i] - ledger.recorded_contributions[i])
             for i in range(len(ledger.ise_contributions))),
            default=0.0,
        )
        final_score = ledger.total
        if drift > 0.011:
            final_score = min(final_score, recorded_total)
        final_use_time = cumulative_use_time
        reported_score = min(paper_total, final_score)

        stage(5, 88, STAGE_LABELS[6], len(questions), len(questions))

        # set-use-time：失败仅告警
        try:
            self._call(
                session,
                lambda token: client.post(
                    "m/homework/set-use-time",
                    {
                        **client.common_params(token),
                        "homework_id": homework_id_value,
                        "resource_id": resource_id,
                        "use_time": final_use_time,
                        "reset": 0,
                        "end": 1,
                        "correct": 0,
                        "version": 2,
                    },
                ),
            )
        except Ets100Error:
            pass

        score_rate = min(
            1000000,
            max(0, int(round(final_score / max(1.0, paper_total) * 1000000.0))),
        )
        report_params = {
            "homework_id": homework_id_value,
            "homework_score_rate": score_rate,
            "homework_complete_rate": 1000000,
            "homework_use_time": final_use_time,
            "seq_id": "",
            "is_confirm_commit": 1,
            "resource_id": resource_id,
            "parent_account_id": session.parent_id,
        }

        try:
            self._call(
                session,
                lambda token: client.post(
                    "g/homework/report-score", {**client.common_params(token), **report_params}
                ),
            )
        except Ets100Error as exc:
            raise AutoCompleteError(f"上报成绩失败：{exc}") from exc

        # 辅助提交（忽略失败）
        try:
            self._call(
                session,
                lambda token: client.post(
                    "m/homework/submit",
                    {
                        **client.common_params(token),
                        "homework_id": homework_id_value,
                        "resource_id": resource_id,
                        "seq_id": "",
                        "use_time": final_use_time,
                    },
                ),
            )
        except Ets100Error:
            pass

        stage(6, 95, STAGE_LABELS[7], len(questions), len(questions))
        time.sleep(0.5)

        readback = self.read_homework_info(session, homework, resource_id)
        official_point = readback.point
        score_rate_pct = round(reported_score / max(1.0, paper_total) * 1000.0) / 10.0
        unit, absolute = self.classify_official_readback(
            official_point, reported_score, score_rate_pct, paper_total
        )
        delta = self.official_minus_reported(
            unit, official_point, absolute, reported_score, paper_total
        )

        if self.shareable_retry(unit, delta, paper_total):
            try:
                self._call(
                    session,
                    lambda token: client.post(
                        "g/homework/report-score", {**client.common_params(token), **report_params}
                    ),
                )
                time.sleep(0.5)
                readback = self.read_homework_info(session, homework, resource_id)
                official_point = readback.point
                unit, absolute = self.classify_official_readback(
                    official_point, reported_score, score_rate_pct, paper_total
                )
                delta = self.official_minus_reported(
                    unit, official_point, absolute, reported_score, paper_total
                )
            except Ets100Error:
                pass

        stage(7, 100, "作业自动完成已顺利完成并提交成功！", len(questions), len(questions))

        return {
            "homework_id": homework["id"],
            "homework_name": homework.get("name") or "",
            "score": reported_score,
            "max_score": paper_total,
            "score_rate": round4(reported_score / paper_total) if paper_total > 0 else 0.0,
            "score_mode": score_mode,
            "target_total": target_total,
            "listening": listening_bias,
            "target_use_time": custom_total_time,
            "use_time": readback.use_time if readback.use_time is not None else final_use_time,
            "reported_use_time": final_use_time,
            "official_point": official_point,
            "official_use_time": readback.use_time,
            "official_submit_time": readback.submit_time,
            "completed_at": datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
            "tts": dict(self.tts_stats),
            "diagnostics": self.diagnostics,
            "section_results": section_results,
            "question_results": question_results,
        }

    # ------------------------------------------------------------------
    # 下载 + 解析
    # ------------------------------------------------------------------

    @staticmethod
    def _fmt_bytes(num: int) -> str:
        if num < 1024:
            return f"{num} B"
        if num < 1024 * 1024:
            return f"{num / 1024:.1f} KB"
        return f"{num / (1024 * 1024):.2f} MB"

    def fetch_template_res(
        self,
        homework: dict,
        on_progress: Callable[[dict], None] | None = None,
    ) -> dict | None:
        """下载官方模板包，取其中的 res.json。

        作业列表的 `struct.template.url` 指向这份包。res.json 里 exam_type_list
        定义了每个大题（{{stN}}）的题型名、题数、分值和题号，是逐题满分的权威来源。
        """
        template = homework.get("template") or {}
        url = str(template.get("url") or "")
        if not url:
            return None
        base = homework.get("base_url") or client.CDN_BASE_URL
        last_emit = 0.0
        last_bytes = 0
        last_time = time.monotonic()
        speed_bps = 0

        def on_dl(done_b: int, total_b: int) -> None:
            nonlocal last_emit, last_bytes, last_time, speed_bps
            if not on_progress:
                return
            now = time.monotonic()
            dt = now - last_time
            if dt >= 0.25:
                inst = (done_b - last_bytes) / dt
                speed_bps = int(inst if speed_bps == 0 else speed_bps * 0.6 + inst * 0.4)
                last_bytes = done_b
                last_time = now
            if now - last_emit < 0.08 and (total_b <= 0 or done_b < total_b):
                return
            last_emit = now
            frac = min(1.0, done_b / total_b) if total_b > 0 else min(0.9, 1.0 - 1.0 / (1.0 + done_b / 131072.0))
            size_text = (
                f"{self._fmt_bytes(done_b)} / {self._fmt_bytes(total_b)}"
                if total_b > 0
                else self._fmt_bytes(done_b)
            )
            on_progress(
                {
                    "phase": "template",
                    "progress": max(1, int(1 + 5 * frac)),
                    "pkg_index": 0,
                    "pkg_total": len(homework.get("contents") or []),
                    "bytes_done": done_b,
                    "bytes_total": total_b,
                    "total_bytes_done": done_b,
                    "speed_bps": speed_bps,
                    "label": f"正在下载官方模板 ({size_text})…",
                }
            )

        try:
            if on_progress:
                on_progress(
                    {
                        "phase": "template",
                        "progress": 1,
                        "pkg_index": 0,
                        "pkg_total": len(homework.get("contents") or []),
                        "bytes_done": 0,
                        "bytes_total": 0,
                        "total_bytes_done": 0,
                        "speed_bps": 0,
                        "label": "正在连接官方模板…",
                    }
                )
            dest = os.path.join(self.work_dir, "template")
            if os.path.isdir(dest):
                shutil.rmtree(dest, ignore_errors=True)
            tpl_size = self._fetch_package(
                client.resolve_cdn_url(base, url),
                dest,
                on_dl if on_progress else None,
            )
            if on_progress:
                on_progress(
                    {
                        "phase": "template",
                        "progress": 7,
                        "pkg_index": 0,
                        "pkg_total": len(homework.get("contents") or []),
                        "bytes_done": tpl_size,
                        "bytes_total": tpl_size,
                        "total_bytes_done": tpl_size,
                        "speed_bps": 0,
                        "label": "正在解压官方模板…",
                    }
                )
            return _find_res_json(dest)
        except Ets100Error:
            return None

    def _fetch_package(self, url: str, dest: str, on_progress=None) -> int:
        """把一个资源包里的 json 落到 dest，返回写入字节数。

        优先走 HTTP Range 只取需要的那几 KB（资源包 99.8% 的体积是音视频素材）；
        CDN 不支持分段下载时回退到整包下载 + 全量解压，两条路产出完全一致。
        """
        try:
            entries = client.fetch_zip_entries(url, cancel=self.cancel)
        except client.RangeUnavailable:
            entries = None
        if entries is not None:
            written = client.write_zip_entries(entries, dest)
            if on_progress is not None:
                on_progress(written, written)
            return written

        archive_path = os.path.join(
            self.work_dir, "pkgcache", os.urandom(6).hex() + ".zip"
        )
        try:
            size = client.download_to_file(
                url, archive_path, cancel=self.cancel, on_progress=on_progress
            )
            client.extract_zip_from_path(archive_path, dest, skip_media=True)
            return size
        finally:
            try:
                os.remove(archive_path)
            except OSError:
                pass

    def download_paper(
        self,
        homework: dict,
        on_progress: Callable[[dict], None] | None = None,
    ) -> paper.Paper:
        base_url = homework.get("base_url") or client.CDN_BASE_URL
        contents = homework.get("contents") or []
        questions: list = []
        self._contents_total = len(contents)

        def emit(info: dict) -> None:
            if on_progress:
                on_progress(info)

        # 官方模板包 res.json：逐题分值、题型名、题号顺序的权威来源。
        # 有了它就不需要把卷面分往题数上摊平了（上海卷 1 分题、1.5 分题混排全靠这份表）。
        res_json = self.fetch_template_res(homework, on_progress=on_progress)
        total_score = float(
            homework.get("total_point") or homework.get("total_score") or 0.0
        )
        region = homework.get("engine_area") or ""

        dest = os.path.join(self.work_dir, "paper")
        if os.path.isdir(dest):
            shutil.rmtree(dest, ignore_errors=True)
        os.makedirs(dest, exist_ok=True)

        pkg_total = len(contents)
        cumulative_bytes = 0
        base_pct = 8.0 if (homework.get("template") or {}).get("url") else 3.0
        span_pct = 88.0 - base_pct

        for index, content in enumerate(contents):
            self.check_cancel(f"下载第 {index + 1}/{pkg_total} 个资源包前")
            url = content.get("url") or ""
            if not url:
                continue
            full_url = client.resolve_cdn_url(base_url, url)

            pkg_base = base_pct + (span_pct * index / max(1, pkg_total))
            pkg_span = span_pct / max(1, pkg_total)
            dl_span = pkg_span * 0.85

            last_emit = 0.0
            last_bytes = 0
            last_time = time.monotonic()
            speed_bps = 0

            def on_pkg_dl(
                done_b: int,
                total_b: int,
                idx: int = index,
                p_base: float = pkg_base,
                d_span: float = dl_span,
                cum_b: int = cumulative_bytes,
            ) -> None:
                nonlocal last_emit, last_bytes, last_time, speed_bps
                if not on_progress:
                    return
                now = time.monotonic()
                dt = now - last_time
                if dt >= 0.25:
                    inst = (done_b - last_bytes) / dt
                    speed_bps = int(inst if speed_bps == 0 else speed_bps * 0.6 + inst * 0.4)
                    last_bytes = done_b
                    last_time = now
                if now - last_emit < 0.08 and (total_b <= 0 or done_b < total_b):
                    return
                last_emit = now
                frac = (
                    min(1.0, done_b / total_b)
                    if total_b > 0
                    else min(0.9, 1.0 - 1.0 / (1.0 + done_b / 524288.0))
                )
                pct = int(p_base + d_span * frac)
                size_text = (
                    f"{self._fmt_bytes(done_b)} / {self._fmt_bytes(total_b)}"
                    if total_b > 0
                    else self._fmt_bytes(done_b)
                )
                emit(
                    {
                        "phase": "downloading",
                        "progress": pct,
                        "pkg_index": idx + 1,
                        "pkg_total": pkg_total,
                        "bytes_done": done_b,
                        "bytes_total": total_b,
                        "total_bytes_done": cum_b + done_b,
                        "speed_bps": speed_bps,
                        "label": f"正在下载资源包 {idx + 1}/{pkg_total} ({size_text})",
                    }
                )

            staging = os.path.join(dest, f".staging_{index:02d}")
            target = os.path.join(dest, f"paper_{index:02d}")
            try:
                pkg_size = self._fetch_package(
                    full_url,
                    staging,
                    on_pkg_dl if on_progress else None,
                )
            except Ets100Error as exc:
                if self.stopped():
                    raise TaskCancelled("任务已终止（下载资源包）") from exc
                raise AutoCompleteError(f"下载作业资源失败：{exc}") from exc

            cumulative_bytes += pkg_size
            emit(
                {
                    "phase": "extracting",
                    "progress": int(pkg_base + dl_span),
                    "pkg_index": index + 1,
                    "pkg_total": pkg_total,
                    "bytes_done": pkg_size,
                    "bytes_total": pkg_size,
                    "total_bytes_done": cumulative_bytes,
                    "speed_bps": 0,
                    "label": f"正在解密解压资源包 {index + 1}/{pkg_total}…",
                }
            )

            # 云端每份资源包解压后是「平铺的一个大题包」：content.json + info.json +
            # material/。同名文件会互相覆盖，所以每份必须落在自己的子目录里。
            # 解析器正是把「根目录下的每个子目录」当成一份资源包，并据此判定地区
            # （3/7/10/13 份），因此这里不能合并到同一个目录。
            # 个别包会多套一层包装目录，压平成「paper_i 就是包根」，
            # 否则解析器会把包装目录当成包、在里面找不到 content.json 而整包跳过。
            true_root = _paper_root(staging)
            if os.path.abspath(true_root) == os.path.abspath(staging):
                os.replace(staging, target)
            else:
                os.replace(true_root, target)
                shutil.rmtree(staging, ignore_errors=True)

            emit(
                {
                    "phase": "extracting",
                    "progress": int(pkg_base + pkg_span),
                    "pkg_index": index + 1,
                    "pkg_total": pkg_total,
                    "bytes_done": pkg_size,
                    "bytes_total": pkg_size,
                    "total_bytes_done": cumulative_bytes,
                    "speed_bps": 0,
                    "label": f"资源包 {index + 1}/{pkg_total} 已就绪",
                }
            )

        if not os.listdir(dest):
            raise AutoCompleteError("下载到的资源包里没有任何文件")

        emit(
            {
                "phase": "parsing",
                "progress": 90,
                "pkg_index": pkg_total,
                "pkg_total": pkg_total,
                "bytes_done": 0,
                "bytes_total": 0,
                "total_bytes_done": cumulative_bytes,
                "speed_bps": 0,
                "label": f"正在解析 {pkg_total} 份资源包题目…",
            }
        )

        # 记录每个包的题型与 entity_id：解析完之后用它判断哪些包没有产出题目。
        self._packages = []
        for name in sorted(os.listdir(dest)):
            pkg_dir = os.path.join(dest, name)
            if not os.path.isdir(pkg_dir):
                continue
            structure = ""
            entity_id = ""
            content_path = os.path.join(pkg_dir, "content.json")
            if os.path.exists(content_path):
                try:
                    with open(content_path, "r", encoding="utf-8") as fh:
                        payload = json.load(fh)
                    structure = str(payload.get("structure_type") or "")
                    info = payload.get("info") or {}
                    if isinstance(info, dict):
                        entity_id = str(
                            info.get("stid") or info.get("real_id") or info.get("entity_id") or ""
                        )
                except Exception:
                    structure = ""
            self._packages.append(
                {"dir": name, "structure": structure, "entity_id": entity_id}
            )

        try:
            # paper_00 / paper_01 ... 每个都已经是包根，解析器把 dest 下的
            # 每个子目录当成一份资源包，并按包数（3/7/10/13）判定地区。
            parsed = paper.parse_paper_dir(dest, res_json)
        except Exception as exc:
            raise AutoCompleteError(f"解析试卷失败：{exc}") from exc

        questions = list(parsed.questions)
        for index, question in enumerate(questions):
            question.order = index
        if parsed.res_json and not res_json:
            res_json = parsed.res_json
        if parsed.total_score > 0:
            total_score = parsed.total_score
        if parsed.region:
            region = parsed.region
        # 作业列表的 engine_area 是权威地区：上海卷即便被结构名猜成北京，
        # 也要按上海卷呈现（大题名、Section A/B 合并、口语题型都以它为准）。
        area = str(homework.get("engine_area") or "").strip().lower()
        if area and ("shanghai" in area or "上海" in area) and "上海" not in str(region):
            region = "上海高中"

        result = paper.Paper(
            questions=questions,
            total_score=total_score,
            res_json=res_json,
            region=region,
        )
        if hasattr(paper, "generate_questions"):
            try:
                result.questions = paper.generate_questions(result)
            except Exception:
                pass

        emit(
            {
                "phase": "parsing",
                "progress": 95,
                "pkg_index": pkg_total,
                "pkg_total": pkg_total,
                "bytes_done": 0,
                "bytes_total": 0,
                "total_bytes_done": cumulative_bytes,
                "speed_bps": 0,
                "label": f"已解析 {len(result.questions)} 题，正在与官方模板对账…",
            }
        )
        self.diagnostics = self.build_diagnostics(homework, result, result.questions)
        return result


# ---------------------------------------------------------------------------
# 辅助
# ---------------------------------------------------------------------------


def _homework_id_value(value) -> object:
    text = str(value or "")
    try:
        return int(text)
    except ValueError:
        return text


def _is_shanghai_paper(homework: dict, paper_result) -> bool:
    """上海卷由作业列表的 engine_area=shanghai 判定；解析出的地区名兜底。"""
    candidates = (homework.get("engine_area"), getattr(paper_result, "region", ""))
    for value in candidates:
        text = str(value or "").strip().lower()
        if text and ("shanghai" in text or "上海" in text):
            return True
    return False


def _parse_struct_dict(body: dict) -> dict | None:
    """从 /m/homework/struct 响应里找出模板包地址。"""
    for key in ("struct", "data", "contents", "sets", "paper"):
        value = body.get(key)
        if isinstance(value, dict):
            if value.get("template_url") or value.get("url"):
                return value
            found = _parse_struct_dict(value)
            if found:
                return found
        elif isinstance(value, list):
            for item in value:
                if isinstance(item, dict):
                    if item.get("template_url") or item.get("url"):
                        return item
                    found = _parse_struct_dict(item)
                    if found:
                        return found
    if body.get("template_url") or body.get("url"):
        return body
    return None


def _find_res_json(root: str) -> dict | None:
    for dir_path, _dirs, files in os.walk(root):
        if "res.json" in files:
            try:
                with open(os.path.join(dir_path, "res.json"), "r", encoding="utf-8") as fh:
                    return json.load(fh)
            except Exception:
                continue
    return None

def _has_package_files(path: str) -> bool:
    """该目录本身就是一份资源包（含 content.json / content2.json）。"""
    return any(
        os.path.exists(os.path.join(path, name))
        for name in ("content.json", "content2.json")
    )


def _paper_root(root: str) -> str:
    """在解压结果里找到真正含 content.json 的那一层，剥掉多余的包装目录。

    云端资源包大多是平铺的（content.json 直接在最外层），但个别会多套一层
    包装目录。解析器把「父目录下的每个子目录」当成一份资源包，所以这里必须
    返回包根本身，否则整包会被跳过。
    """
    current = root
    for _ in range(4):
        if _has_package_files(current):
            return current
        entries = [e for e in os.listdir(current) if not e.startswith(".")]
        if len(entries) != 1:
            return current
        candidate = os.path.join(current, entries[0])
        if not os.path.isdir(candidate):
            return current
        current = candidate
    return current


def _section_wise_orders(questions: list) -> list[int]:
    """每节内部从 1 开始的题号。

    官方按 `entity_id + order` 定位某题，所以节键优先用 entity_id；
    缺 entity_id 时才退回 section_order（等价于 Kotlin 的 sectionWiseOrdersOf）。
    按 entity_id 分组可以免疫多资源包合并后 section_order 重号的问题。
    """
    counter: dict[str, int] = {}
    orders: list[int] = []
    for question in questions:
        entity = str(getattr(question, "entity_id", "") or "")
        key = entity or f"sec{int(getattr(question, 'section_order', 0) or 0)}"
        nxt = counter.get(key, 0) + 1
        counter[key] = nxt
        orders.append(nxt)
    return orders


def _resolve_sync_order(
    index: int, question, official_orders: list[int], section_wise_orders: list[int]
) -> int:
    if official_orders and index < len(official_orders):
        return official_orders[index]
    if index < len(section_wise_orders):
        return section_wise_orders[index]
    return int(getattr(question, "sub_order", 0) or 0) + 1


def _official_contribution(ise: float, point: float) -> float:
    """官方口径的逐题贡献分（对齐 AutoCompleteScoring.officialContribution）。"""
    fn = getattr(scoring, "official_contribution", None) or getattr(
        scoring, "_official_contribution"
    )
    return fn(ise, point)


def round4(value: float) -> float:
    return math.floor(value * 10000 + 0.5) / 10000
