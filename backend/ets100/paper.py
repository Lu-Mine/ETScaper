"""Parse locally extracted ETS100 resource packages, without network access.

A directory may contain one package or several packages.  When it contains
multiple distinguishable papers, their sections are concatenated in ``Paper``;
``total_score`` is the sum of the available paper totals.
"""

from __future__ import annotations

from collections import Counter, defaultdict
from dataclasses import dataclass, field, replace
from html import unescape
import json
import math
from pathlib import Path
import re
from typing import Any


@dataclass
class Question:
    order: int
    section_order: int
    section_caption: str
    type_name: str
    question_text: str
    category: str
    point: float
    options: list[str] = field(default_factory=list)
    entity_id: str = ""
    sub_order: int = 0
    tts_text: str = ""
    answers: list[str] = field(default_factory=list)
    choose: str = ""
    choose_id: str = ""
    is_oral: bool = False
    is_choose: bool = False
    sync_order: int = 0


@dataclass
class Paper:
    questions: list[Question] = field(default_factory=list)
    total_score: float = 0.0
    res_json: dict | None = None
    region: str = ""


_ST_NAMES = {
    1: "模仿朗读", 2: "听选信息", 3: "听选信息", 4: "听选信息",
    5: "回答问题", 6: "信息转述", 7: "询问信息",
}
_REGION_ORDER = {
    "上海高中": ["Section A", "Section B", "朗读句子", "朗读段落", "情景提问", "图片描述", "快速应答", "简述和回答"],
    "广东高中": ["模仿朗读", "3问5答"],
    "广东初中": ["模仿朗读", "听选信息", "回答问题", "信息转述", "询问信息", "提问"],
    "北京初中": ["听后选择", "听后回答", "听后转述", "短文朗读"],
    "北京高中": ["听后选择", "听后记录", "听后转述", "回答问题", "短文朗读"],
}
# 上海卷的大题名自带签名：听力按 Section A/B 编号，口语是朗读句子/朗读段落/
# 情景提问/图片描述/快速应答/简述和回答。官方模板里出现这些名字，地区就是上海。
_SHANGHAI_TITLE_RE = re.compile(
    r"^\s*(section\s*[A-C]\b|朗读句子|朗读段落|情景提问|图片描述|快速应答|简述和回答)", re.I)
_SHANGHAI_SECTION_RE = re.compile(r"^\s*section\s*[A-C]\b", re.I)
_GENERIC_NAMES = {
    "collector.read": "朗读", "collector.word": "句子朗读",
    "collector.role": "问答",
    "collector.3q5a": "3问5答", "collector.choose": "选择题",
    "collector.fill": "填空", "collector.dialogue": "回答问题",
    "collector.picture": "转述", "collector.repeat_essay": "短文复述",
    "collector.repeat_dialogue": "短文复述", "word.choice": "词汇选择",
    "word.write": "单词拼写", "word.read": "单词跟读",
    "word.dictation": "词汇听写", "word.translate_en_cn": "英译中",
    "word.translate_cn_en": "中译英",
}
_CATEGORIES = {
    "collector.read": "read_sentence", "collector.word": "read_sentence",
    "collector.role": "role", "collector.choose": "choose",
    "collector.picture": "read_sentence", "collector.fill": "fill",
    "collector.3q5a": "read_sentence", "collector.dialogue": "dialogue",
    "collector.repeat_essay": "read_sentence", "collector.repeat_dialogue": "read_sentence",
    "word.choice": "choose", "word.write": "fill", "word.read": "word.read",
    "word.dictation": "word.dictation", "word.translate_en_cn": "fill",
    "word.translate_cn_en": "fill",
}
_ORAL_CATEGORIES = {
    "role", "read_sentence", "dialogue", "picture", "3q5a", "read_chapter",
    "talk_recite", "talk_free", "repeat_essay", "repeat_dialogue", "word_read",
    "word.read", "word.dictation",
}
_ORAL_KEYWORDS = (
    "听选信息", "模仿朗读", "信息转述", "三问五答", "3问5答", "回答问题",
    "短文复述", "跟读", "口语", "朗读", "角色扮演", "提问", "询问", "看图说", "听后回答", "听后转述",
)
_CHOICE_CATEGORIES = {"choose", "select", "choice", "fill"}
_CHOICE_KEYWORDS = ("听后选择", "听选信息", "选择", "单选", "多选", "词汇选择", "填空", "记录")


def _dict(value: Any) -> dict:
    return value if isinstance(value, dict) else {}


def _list(value: Any) -> list:
    return value if isinstance(value, list) else []


def _text(value: Any) -> str:
    return "" if value is None or isinstance(value, (dict, list)) else str(value).strip()


def _clean(value: Any, *, split_pipes: bool = False) -> str:
    text = unescape(_text(value)).replace("\u200b", "")
    if split_pipes:
        text = text.replace("|", "\n")
    text = re.sub(r"</p>\s*<p\b[^>]*>", "\n", text, flags=re.I)
    text = re.sub(r"<br\s*/?>|</br>|</p>|<p\b[^>]*>", "\n", text, flags=re.I)
    text = re.sub(r"<[^>]+>", "", text)
    text = re.sub(r"\bets_th\d+\b\s*[:：.、]?[ \t]*", "", text, flags=re.I)
    return "\n".join(line.strip() for line in text.splitlines() if line.strip())


def _looks_like_stem(text: str) -> bool:
    """`xt_value` 里有时是题面、有时是整段对话原文：只认短、无说话人前缀、
    不含多题编号的文本，剩下的宁可按没题干处理。"""
    body = (text or "").strip()
    if not body or len(body) > 240:
        return False
    if re.search(r"(^|\n)\s*[MWmw]\s*[：:]", body):
        return False
    if re.search(r"(^|\n)\s*\d+\s*[.、]", body):
        return False
    return True


def _positive_number(value: Any) -> float | None:
    try:
        number = float(value)
    except (TypeError, ValueError):
        return None
    return number if math.isfinite(number) and number > 0 else None


def _positive_int(value: Any) -> int | None:
    number = _positive_number(value)
    return int(number) if number is not None and int(number) == number else None


def _read_json(path: Path) -> Any:
    try:
        with path.open(encoding="utf-8-sig") as file:
            return json.load(file)
    except (OSError, UnicodeError, json.JSONDecodeError):
        return None


def _supplement(primary: Any, secondary: Any) -> Any:
    """Fill missing values from content2 without replacing content's answers."""
    if isinstance(primary, dict) and isinstance(secondary, dict):
        merged = dict(primary)
        for key, value in secondary.items():
            merged[key] = _supplement(merged.get(key), value)
        return merged
    if isinstance(primary, list) and isinstance(secondary, list):
        return [_supplement(value, secondary[i] if i < len(secondary) else None)
                for i, value in enumerate(primary)] if primary else secondary
    return secondary if primary is None or primary == "" else primary


def _info_metadata(raw: Any) -> dict:
    if isinstance(raw, dict):
        return _dict(raw.get("info")) or raw
    result: dict[str, Any] = {}
    for entry in _list(raw):
        item = _dict(entry)
        code = _text(item.get("code_id"))
        if not code:
            continue
        value = item.get("code_value")
        for key in ("code_json_obj", "code_json_array"):
            if item.get(key):
                try:
                    value = json.loads(item[key])
                except (TypeError, json.JSONDecodeError):
                    pass
                break
        result[code] = value
    return result


def _ctrl_structure(value: Any) -> str:
    if isinstance(value, dict):
        direct = _text(value.get("structure_type"))
        if direct:
            return direct
        for key in ("info", "metadata", "ctrl"):
            found = _ctrl_structure(value.get(key))
            if found:
                return found
    elif isinstance(value, list):
        for item in value:
            found = _ctrl_structure(item)
            if found:
                return found
    return ""


@dataclass
class _Package:
    path: Path
    content: dict
    info: dict
    metadata: dict
    ctrl: Any
    structure: str
    stid: str


def _load_package(path: Path) -> _Package | None:
    content = _dict(_read_json(path / "content.json"))
    content2 = _dict(_read_json(path / "content2.json"))
    if not content and not content2:
        return None
    content = _supplement(content, content2)
    metadata = _info_metadata(_read_json(path / "info.json"))
    ctrl = _read_json(path / "ctrl.json")
    info = _dict(content.get("info"))
    # Some info.json files contain the raw info object under code_json_obj.
    for key in ("content_choose", "content", "info"):
        if isinstance(metadata.get(key), dict):
            info = _supplement(info, metadata[key])
    info = _supplement(info, {key: metadata[key] for key in ("stid", "value") if key in metadata})
    structure = (_text(content.get("structure_type")) or _ctrl_structure(ctrl)
                 or _text(metadata.get("structure_type")))
    if not structure:
        category = _text(content.get("category") or info.get("category") or metadata.get("category"))
        structure = {"read_chapter": "collector.read", "simple_expression_ufi": "collector.role",
                     "simple_expression_ufk": "collector.role", "simple_expression_ufj": "collector.role",
                     "topic": "collector.picture", "choose": "collector.choose",
                     "fill": "collector.fill"}.get(category, "")
    # sync-v2 entity_id comes from the resource's content.json info.stid, not
    # its folder hash, displayed question number, or template {{stN}} key.
    # The cloud package's real_id / entity_id is the documented fallback.
    stid = (_text(info.get("stid")) or _text(content.get("real_id"))
            or _text(content.get("entity_id")) or _text(metadata.get("real_id"))
            or _text(metadata.get("entity_id")))
    return _Package(path, content, info, metadata, ctrl, structure, stid)


def _package_groups(packages: list[_Package]) -> list[list[_Package]]:
    """Split distinct full-paper runs, not isolated gaps in a single paper's IDs."""
    if not packages:
        return []
    with_id = [p for p in packages if _positive_int(p.stid) is not None]
    if len(with_id) != len(packages):
        return [packages]
    with_id.sort(key=lambda p: (_positive_int(p.stid), p.path.name))
    groups = [[with_id[0]]]
    for package in with_id[1:]:
        if _positive_int(package.stid) - _positive_int(groups[-1][-1].stid) > 13:
            groups.append([])
        groups[-1].append(package)
    if len(groups) > 1 and all(len(group) in (3, 7, 10, 13) for group in groups):
        return groups
    return [with_id]


def _region(packages: list[_Package]) -> str:
    types = Counter(p.structure for p in packages)
    if types["collector.fill"] or types["collector.dialogue"]:
        return "北京高中"
    if types["collector.3q5a"]:
        return "广东高中"
    if types["collector.role"] and types["collector.picture"] and (
        len(packages) == 7 or not types["collector.choose"]
    ):
        return "广东初中"
    if types["collector.choose"]:
        return "北京初中"
    return {3: "广东高中", 7: "广东初中", 10: "北京初中", 13: "北京高中"}.get(len(packages), "通用")


def _inferred_name(region: str, package: _Package) -> str:
    structure = package.structure
    names = {
        "广东高中": {"collector.read": "模仿朗读", "collector.3q5a": "3问5答"},
        "广东初中": {"collector.read": "模仿朗读", "collector.picture": "信息转述"},
        "北京初中": {"collector.choose": "听后选择", "collector.role": "听后回答",
                     "collector.picture": "听后转述", "collector.read": "短文朗读"},
        "北京高中": {"collector.choose": "听后选择", "collector.fill": "听后记录",
                     "collector.picture": "听后转述", "collector.dialogue": "回答问题",
                     "collector.read": "短文朗读"},
    }
    if region == "广东初中" and structure == "collector.role":
        first = _dict(next(iter(_list(package.info.get("question"))), {}))
        ask, audio = _text(first.get("ask")), _text(first.get("askaudio"))
        if re.search(r"<br\s*/?>", ask, re.I) and audio:
            return "听选信息"
        if audio:
            return "回答问题"
        if re.search(r"[\u4e00-\u9fff]", ask):
            return "询问信息"
        return "听选信息"
    return names.get(region, {}).get(structure) or _GENERIC_NAMES.get(structure, structure or "未知题型")


@dataclass
class _TemplateSection:
    structure: str
    title: str
    order: int
    index: int
    question_numbers: list[int]
    points: list[float | None]
    sync_orders: list[int]


def _template_sections(res: dict | None) -> list[_TemplateSection]:
    result: list[_TemplateSection] = []
    for raw_type in _list(_dict(res).get("exam_type_list")):
        exam_type = _dict(raw_type)
        exams = _list(exam_type.get("exam_list"))
        if not exams and exam_type.get("exam_id"):
            exams = [exam_type]
        for raw_exam in exams:
            exam = _dict(raw_exam)
            match = re.search(r"st(\d+)", _text(exam.get("exam_id")), re.I)
            order = int(match.group(1)) if match else len(result) + 1
            numbers = []
            for raw in _list(exam.get("exam_info")):
                number = _positive_int(_text(_dict(raw).get("value")).rstrip(".。"))
                if number:
                    numbers.append(number)
            if not numbers:
                count = _positive_int(exam.get("exam_count"))
                exam_order = _positive_int(exam.get("exam_order"))
                if count and exam_order:
                    numbers = list(range((exam_order - 1) * count + 1, exam_order * count + 1))
            points: list[float | None] = []
            sync_orders: list[int] = []
            for raw_question in _list(exam.get("question_list")):
                item = _dict(raw_question)
                count = _positive_int(item.get("question_count")) or 1
                score = _positive_number(item.get("question_score"))
                start = _positive_int(item.get("question_order")) or len(points) + 1
                shares = [round(score / count, 2)] * count if score is not None else [None] * count
                if score is not None and count > 1:
                    shares[-1] = round(score - sum(shares[:-1]), 2)
                points.extend(shares)
                sync_orders.extend(range(start, start + count))
            result.append(_TemplateSection(
                _text(exam_type.get("exam_type_collect")),
                _text(exam_type.get("exam_type_name")), order, len(result), numbers, points, sync_orders,
            ))
    result.sort(key=lambda section: section.order)
    for index, section in enumerate(result):
        section.index = index
    return result


def template_sections(res: dict | None) -> list[_TemplateSection]:
    """公开入口：把官方 res.json 的 exam_type_list 展开成大题清单。"""
    return _template_sections(res)


def _is_shanghai_sections(sections: list[_TemplateSection]) -> bool:
    titles = [section.title or "" for section in sections]
    if not titles:
        return False
    if not any(_SHANGHAI_SECTION_RE.match(title) for title in titles):
        return False
    return sum(1 for title in titles if _SHANGHAI_TITLE_RE.match(title)) >= 3


def _template_region(templates: list[dict]) -> str:
    """官方模板自己就能定性上海卷，比按资源包结构猜更可靠。"""
    for template in templates:
        if _is_shanghai_sections(_template_sections(template)):
            return "上海高中"
    return ""


def _template_matches(region: str, sections: list[_TemplateSection]) -> bool:
    types = Counter(section.structure for section in sections)
    if not sections:
        return False
    if region == "上海高中":
        return _is_shanghai_sections(sections)
    if region == "北京高中":
        return bool(types["collector.fill"] or types["collector.dialogue"])
    if region == "北京初中":
        return bool(types["collector.choose"])
    if region == "广东高中":
        return bool(types["collector.3q5a"])
    if region == "广东初中":
        return bool(types["collector.role"] and types["collector.picture"] and not
                    (types["collector.fill"] or types["collector.dialogue"]) and
                    (len(sections) == 7 or not types["collector.choose"]))
    return True


def _choose_template(package: _Package, sections: list[_TemplateSection], base_stid: int | None,
                     used: set[int], complete_group: bool, reliable_ids: bool) -> _TemplateSection | None:
    matches = [section for section in sections if section.structure == package.structure and section.index not in used]
    number = _positive_int(package.stid)
    wanted = number - base_stid + 1 if reliable_ids and number is not None and base_stid is not None else None
    match = next((section for section in matches if section.order == wanted), None)
    if match is None and matches and (complete_group or sum(section.structure == package.structure for section in sections) == 1):
        match = matches[0]
    if match:
        used.add(match.index)
    return match


def _answers(raw: Any) -> list[str]:
    if not isinstance(raw, list):
        raw = [raw] if raw is not None else []
    answers = []
    for item in raw:
        if isinstance(item, dict):
            item = item.get("value") or item.get("answer") or item.get("text") or ""
        answer = _clean(item, split_pipes=True)
        if answer:
            answers.append(answer)
    return answers


def _score(*objects: Any) -> float | None:
    for obj in objects:
        if not isinstance(obj, dict):
            continue
        for key in ("point", "score", "question_score", "full_score", "full_mark", "points"):
            number = _positive_number(obj.get(key))
            if number is not None:
                return number
    return None


def _ctrl_score(ctrl: Any, index: int) -> float | None:
    if isinstance(ctrl, dict):
        for key in ("questions", "question", "question_list"):
            questions = _list(ctrl.get(key))
            if index < len(questions) and (score := _score(questions[index])) is not None:
                return score
        return _score(ctrl)
    if isinstance(ctrl, list):
        candidates = [item for item in ctrl if _score(item) is not None]
        if len(candidates) == 1:
            return _score(candidates[0])
        if index < len(candidates):
            return _score(candidates[index])
    return None


def _display_number(item: dict, default: int) -> int:
    for key in ("no", "xth", "xh", "xt_xh", "question_order", "order"):
        number = _positive_int(item.get(key))
        if number:
            return number
    for key in ("ask", "xt_nr", "question"):
        match = re.search(r"\bets_th(\d+)", _text(item.get(key)), re.I)
        if match:
            return int(match.group(1))
    return default


def _parse_options(item: dict) -> tuple[list[str], dict[str, str]]:
    options, ids = [], {}
    for index, raw in enumerate(_list(item.get("xxlist") or item.get("options"))):
        if isinstance(raw, dict):
            label = _text(raw.get("xx_mc") or raw.get("label") or raw.get("key")) or chr(65 + index)
            value = _clean(raw.get("xx_nr") or raw.get("text") or raw.get("value"))
            option_id = _text(raw.get("choose_id") or raw.get("id") or raw.get("option_id"))
            # xx_xh is an ordinal; it is not documented as the official option ID.
            if option_id:
                ids[label.upper()] = option_id
            options.append(f"{label}. {value}" if value else label)
        else:
            text = _clean(raw)
            if text:
                options.append(text)
    return options, ids


def _parse_package(package: _Package, title: str, template: _TemplateSection | None) -> list[tuple[Question, int]]:
    info, structure = package.info, package.structure
    category = _CATEGORIES.get(structure, structure)
    defaults = _score(info, package.content, package.metadata) or 1.0
    raw_questions: list[dict]
    if structure in {"collector.role", "collector.3q5a", "collector.dialogue"}:
        raw_questions = [_dict(item) for item in _list(info.get("question"))]
    elif structure == "collector.choose":
        raw_questions = [_dict(item) for item in _list(info.get("xtlist"))]
    elif structure == "collector.fill":
        raw_questions = [_dict(item) for item in _list(info.get("std"))]
    elif structure in {"collector.picture", "collector.read", "collector.repeat_essay", "collector.repeat_dialogue"}:
        raw_questions = [info]
    else:
        raw_questions = [_dict(item) for item in _list(info.get("question") or info.get("xtlist"))]
        if not raw_questions and (info.get("value") or info.get("std")):
            raw_questions = [info]

    result = []
    for index, item in enumerate(raw_questions):
        options: list[str] = []
        choose = choose_id = ""
        if structure == "collector.choose" or (structure == "word.choice" and item):
            question_text = _clean(item.get("xt_nr") or item.get("question") or item.get("ask"))
            options, option_ids = _parse_options(item)
            choose = _text(item.get("correct_option") or item.get("answer")).upper()
            answers = _answers(item.get("answers") or item.get("answer"))
            choose_id = _text(item.get("choose_id")) or option_ids.get(choose, "")
        elif structure == "collector.fill":
            question_text = _clean(item.get("question") or item.get("ask")) or f"第{_display_number(item, index + 1)}题"
            answers = _answers(item.get("answers") or item.get("value") or item.get("answer"))
        elif structure == "collector.read":
            question_text = _clean(info.get("value") or package.metadata.get("value"))
            answers = _answers(info.get("std") or info.get("answers"))
        elif structure in {"collector.picture", "collector.repeat_essay", "collector.repeat_dialogue"}:
            question_text = _clean(info.get("topic") or info.get("question") or info.get("value"))
            answers = _answers(info.get("std") or info.get("answers"))
        else:
            question_text = _clean(item.get("ask") or item.get("question") or item.get("value"))
            answers = _answers(item.get("std") or item.get("answers") or item.get("answer"))
        if not question_text and options:
            # 音频类选择题的题干在官方资源里常常只有一个 `ets_thN` 占位符，
            # 真正的问题文本放在 xt_value 里（"14. Why did …?"）。
            candidate = re.sub(r"^\s*\d+\s*[.、]\s*", "", _clean(item.get("xt_value") or ""))
            if _looks_like_stem(candidate):
                question_text = candidate
        if not question_text:
            # 还是没有题干时，展示选项让用户能核对，绝不能拿答案字母去冒充题干。
            if options:
                question_text = " ".join(options)
            elif answers:
                question_text = " ".join(answers)
        if not question_text and not answers and not options:
            continue
        display = _display_number(item, index + 1)
        point = _score(item) or _ctrl_score(package.ctrl, index) or defaults
        sync_order = index + 1
        if template:
            if index < len(template.question_numbers):
                display = template.question_numbers[index]
            if index < len(template.points) and template.points[index] is not None:
                point = template.points[index] or point
            if index < len(template.sync_orders):
                sync_order = template.sync_orders[index]
        result.append((Question(
            order=0, section_order=0, section_caption=title, type_name=title,
            question_text=question_text, category=category, point=point,
            options=options, entity_id=package.stid, answers=answers, choose=choose,
            choose_id=choose_id, sync_order=sync_order,
        ), display))
    return result


def parse_paper_dir(res_dir: str, res_json: dict | None = None) -> Paper:
    """Parse resource directories and an optional official ``res.json`` template."""
    root = Path(res_dir)
    if not root.is_dir():
        raise NotADirectoryError(f"资源目录不存在: {res_dir}")
    folders = [root] if (root / "content.json").is_file() or (root / "content2.json").is_file() else []
    folders.extend(sorted((path for path in root.iterdir() if path.is_dir()), key=lambda path: path.name))
    packages = [package for path in folders if (package := _load_package(path)) is not None]
    templates: list[dict] = []
    if isinstance(res_json, dict):
        templates.append(res_json)
    else:
        for path in [root, *folders]:
            template = _read_json(path / "res.json")
            if isinstance(template, dict) and template not in templates:
                templates.append(template)
    all_questions: list[Question] = []
    regions: list[str] = []
    scores: list[float] = []
    chosen_res: dict | None = None
    section_counter = 0
    template_region = _template_region(templates)
    for group in _package_groups(packages):
        region = template_region or _region(group)
        regions.append(region)
        template = next((candidate for candidate in templates
                         if _template_matches(region, _template_sections(candidate))), None)
        if template is None and isinstance(res_json, dict):
            template = res_json
        if template is not None and chosen_res is None:
            chosen_res = template
        sections = _template_sections(template)
        numeric_ids = [_positive_int(package.stid) for package in group]
        base_stid = min((value for value in numeric_ids if value is not None), default=None)
        complete_group = bool(sections) and len(group) == len(sections)
        by_order = {section.order: section.structure for section in sections}
        reliable_ids = complete_group and base_stid is not None and all(
            (number := _positive_int(package.stid)) is not None and
            by_order.get(number - base_stid + 1) == package.structure for package in group
        )
        used: set[int] = set()
        parsed = []
        for source_order, package in enumerate(group):
            matched = _choose_template(package, sections, base_stid, used, complete_group, reliable_ids)
            title = (matched.title if matched and matched.title else
                     _ST_NAMES.get(matched.order, "") if matched and region == "广东初中" else "")
            title = title or _inferred_name(region, package)
            questions = _parse_package(package, title, matched)
            if questions:
                parsed.append((title, matched.index if matched else source_order, source_order, questions))
        # The Kotlin local path merges packages with the same title and category.
        names = list(dict.fromkeys(item[0] for item in parsed))
        if sections:
            names.sort(key=lambda name: min(item[1] for item in parsed if item[0] == name))
        else:
            preferred = _REGION_ORDER.get(region, [])
            names.sort(key=lambda name: preferred.index(name) if name in preferred else len(preferred))
        for name in names:
            chunks = [item for item in parsed if item[0] == name]
            chunks.sort(key=lambda item: (item[1], item[2]))
            entries = [entry for chunk in chunks for entry in chunk[3]]
            displays = [display for _, display in entries]
            if len(set(displays)) == len(displays):
                entries.sort(key=lambda entry: entry[1])
            for sub_order, (question, _) in enumerate(entries):
                question.order = len(all_questions)
                question.section_order = section_counter
                question.sub_order = sub_order
                all_questions.append(question)
            section_counter += 1
        total = _positive_number(_dict(template).get("set_score"))
        if total is None and template is not None:
            all_points = [point for section in sections for point in section.points if point is not None]
            total = sum(all_points) if all_points else None
        scores.append(total if total is not None else sum(q.point for q in all_questions if q.section_order >= section_counter - len(names)))
    paper = Paper(questions=all_questions, total_score=round(sum(scores), 2),
                  res_json=chosen_res if chosen_res is not None else (templates[0] if templates else None),
                  region=regions[0] if regions and len(set(regions)) == 1 else ("混合" if regions else ""))
    paper.questions = generate_questions(paper)
    return paper


def generate_questions(paper: Paper) -> list[Question]:
    """Normalize submission fields without changing stable IDs or official orders."""
    result = []
    counters: dict[int, int] = defaultdict(int)
    for index, original in enumerate(paper.questions):
        question = replace(original, options=list(original.options), answers=list(original.answers))
        question.order = index
        question.question_text = _clean(question.question_text)
        question.answers = [answer for value in question.answers if (answer := _clean(value, split_pipes=True))]
        question.options = [option for value in question.options if (option := _clean(value))]
        if not question.question_text and question.answers:
            question.question_text = " ".join(question.answers)
        if "choose" in question.category.lower():
            question.category = "choose"
        cat, name = question.category.lower(), question.type_name.lower()
        question.is_oral = cat in _ORAL_CATEGORIES or any(key in name for key in _ORAL_KEYWORDS)
        question.is_choose = cat in _CHOICE_CATEGORIES or any(key in name for key in _CHOICE_KEYWORDS) or bool(question.options)
        if cat == "choose":
            question.tts_text = ""
        else:
            question.tts_text = (question.answers[0] if question.answers else question.question_text).strip()
        choose = question.choose.strip()
        if not choose and question.options and question.answers:
            for option in question.options:
                if option in question.answers or any(answer in option for answer in question.answers):
                    choose = option[:1]
                    break
        if not choose and question.answers:
            first = question.answers[0].strip()
            if len(first) == 1 and first.upper() in "ABCDEFG":
                choose = first.upper()
            elif re.match(r"^[A-F][.、]", first, re.I):
                choose = first[0].upper()
        question.choose = choose
        counters[question.section_order] += 1
        if question.sync_order <= 0:
            question.sync_order = counters[question.section_order]
        if _positive_number(question.point) is None:
            question.point = 1.0
        result.append(question)
    return result
