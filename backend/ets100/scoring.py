"""Pure-Python port of ETS100 automatic scoring helpers."""

from __future__ import annotations

import json
import math
import re
from decimal import Decimal, ROUND_HALF_UP
from typing import Any


GRADUATION = 0.125
_LOSS_PROPENSITY_EXPONENT = 0.85
_LOSS_MISTAKE_EXPONENT = 1.8
_BIG_QUESTION_SHARE = 0.15
_ORAL_CATEGORIES = frozenset({
    "role", "read_sentence", "dialogue", "picture", "3q5a",
    "repeat_essay", "repeat_dialogue", "word_read", "word.read", "word.dictation",
})
_ORAL_KEYWORDS = (
    "听选信息", "模仿朗读", "信息转述", "三问五答", "回答问题",
    "短文复述", "跟读", "口语", "朗读", "角色扮演", "提问", "询问", "看图说",
)
_CHOICE_CATEGORIES = frozenset({"choose", "select", "choice", "fill"})
_CHOICE_KEYWORDS = (
    "听后选择", "听选信息", "选择", "单选", "多选", "词汇选择", "填空", "记录",
)


class _JavaRandom:
    """java.util.Random-compatible 48-bit LCG, including cached nextGaussian."""

    _MULTIPLIER = 0x5DEECE66D
    _ADDEND = 0xB
    _MASK = (1 << 48) - 1

    def __init__(self, seed: int):
        self._seed = (int(seed) ^ self._MULTIPLIER) & self._MASK
        self._have_gaussian = False
        self._next_gaussian = 0.0

    def _next(self, bits: int) -> int:
        self._seed = (self._seed * self._MULTIPLIER + self._ADDEND) & self._MASK
        return self._seed >> (48 - bits)

    def next_double(self) -> float:
        return ((self._next(26) << 27) + self._next(27)) / float(1 << 53)

    def next_int(self, bound: int) -> int:
        if bound <= 0:
            raise ValueError("bound must be positive")
        if bound & (bound - 1) == 0:
            return (bound * self._next(31)) >> 31
        while True:
            bits = self._next(31)
            value = bits % bound
            # Java rejects when the signed 32-bit expression overflows negative.
            if bits - value + (bound - 1) < (1 << 31):
                return value

    def next_gaussian(self) -> float:
        if self._have_gaussian:
            self._have_gaussian = False
            return self._next_gaussian
        while True:
            first = 2.0 * self.next_double() - 1.0
            second = 2.0 * self.next_double() - 1.0
            radius = first * first + second * second
            if radius < 1.0 and radius != 0.0:
                break
        multiplier = math.sqrt(-2.0 * math.log(radius) / radius)
        self._next_gaussian = second * multiplier
        self._have_gaussian = True
        return first * multiplier


def _kotlin_round(value: float) -> float:
    """Kotlin math.round semantics: nearest integer, ties toward +infinity."""
    if math.isnan(value) or math.isinf(value) or value == 0.0:
        return value
    rounded = math.floor(value + 0.5)
    if rounded == 0 and value < 0.0:
        return -0.0
    return float(rounded)


def round2(v: float) -> float:
    """Round to two decimals using kotlin.math.round (ties toward +infinity)."""
    return _kotlin_round(float(v) * 100.0) / 100.0


def format2(v: float) -> str:
    """Match Java String.format(Locale.US, "%.2f", value)."""
    value = float(v)
    if math.isnan(value):
        return "NaN"
    if math.isinf(value):
        return "-Infinity" if value < 0 else "Infinity"
    try:
        rounded = Decimal(str(value)).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)
    except Exception:
        return format(value, ".2f")
    return f"{rounded:.2f}"


def _round_points(value: float) -> float:
    return math.floor(value * 100.0 + 0.5) / 100.0


def _score_formatter_125(value: float) -> float:
    return _round_points(GRADUATION * math.ceil(value / GRADUATION))


def _official_contribution(ise: float, point: float, cap: bool = True) -> float:
    if point <= 0.0:
        return 0.0
    ise_value = min(5.0, max(0.0, ise))
    value = _score_formatter_125(ise_value * point / 5.0)
    return min(point, value) if cap else max(0.0, value)


def _ise_for_score_slot(slot: int, point: float, graduation: float = GRADUATION) -> float:
    if point <= 0.0 or graduation <= 0.0:
        return 5.0
    raw = max(0, slot) * graduation * 5.0 / point - 0.0001
    if raw >= 5.0:
        return 5.0
    return max(0.0, math.floor(raw * 100.0) / 100.0)


def _awarded_for_score_slot(slot: int, point: float, graduation: float = GRADUATION) -> float:
    if point <= 0.0 or graduation <= 0.0:
        return 0.0
    return min(point, _round_points(max(0, slot) * graduation))


def _contribution_for_score_slot(slot: int, point: float, graduation: float = GRADUATION) -> float:
    return _official_contribution(_ise_for_score_slot(slot, point, graduation), point)


def classify_question_type(category: str, type_name: str, options: list[str]) -> tuple[str, bool]:
    """Return (normalized category, whether the question is all-or-nothing)."""
    original = category or ""
    normalized = "choose" if "choose" in original.lower() else original
    cat = normalized.lower()
    question_type = (type_name or "").lower()
    is_oral = cat in _ORAL_CATEGORIES or any(keyword in question_type for keyword in _ORAL_KEYWORDS)
    objective = not is_oral and (
        cat in _CHOICE_CATEGORIES
        or any(keyword in question_type for keyword in _CHOICE_KEYWORDS)
        or bool(options)
    )
    return normalized, objective


def _loss_cap_ratio(target_rate: float) -> float:
    if target_rate >= 93:
        return 0.25
    if target_rate >= 88:
        return 0.35
    if target_rate >= 78:
        return 0.5
    return 0.7


def _loss_jitter_sigma(deduction_ratio: float) -> float:
    return 0.26 + 0.45 * deduction_ratio


def _mistake_count(loss_slots: int, avg_max_slots: float, question_count: int) -> int:
    if loss_slots <= 0 or avg_max_slots <= 0:
        return 0
    raw = 1.0 + (loss_slots / avg_max_slots) * 1.55
    capped = max(1, int(_kotlin_round(question_count * 0.6)))
    return max(1, min(question_count, min(int(_kotlin_round(raw)), capped)))


def _sample_weighted(rng: _JavaRandom, weights: list[float], count: int) -> list[int]:
    pool = list(range(len(weights)))
    picked: list[int] = []
    target = max(0, min(count, len(pool)))
    for _ in range(target):
        total = sum(weights[index] for index in pool)
        if total <= 0.0:
            picked.append(pool.pop(0))
            continue
        threshold = rng.next_double() * total
        running = 0.0
        chosen = pool[-1]
        for index in pool:
            running += weights[index]
            if running >= threshold:
                chosen = index
                break
        picked.append(chosen)
        pool.remove(chosen)
    return picked


def _allocate_loss_slots(
    full_points: list[float],
    loss_slots: int,
    max_slots: list[int],
    target_rate: float,
    rng: _JavaRandom,
) -> list[int]:
    count = len(full_points)
    if count <= 0 or loss_slots <= 0:
        return [0] * count
    total_full = sum(max(0.0, point) for point in full_points)
    if total_full <= 0.0:
        return [0] * count

    shares = [max(0.0, point) / total_full for point in full_points]
    propensity = [max(share, 1e-6) ** _LOSS_PROPENSITY_EXPONENT for share in shares]
    mistake_bias = [max(share, 1e-6) ** _LOSS_MISTAKE_EXPONENT for share in shares]
    total_max_slots = max(1, sum(max_slots))
    deduction_ratio = loss_slots / total_max_slots
    sigma = _loss_jitter_sigma(deduction_ratio)
    rounds = _mistake_count(loss_slots, total_max_slots / count, count)
    big_indices = [index for index, share in enumerate(shares) if share >= _BIG_QUESTION_SHARE]

    mistakes: list[int] = []
    if big_indices and deduction_ratio <= 0.4 and loss_slots >= len(big_indices):
        mistakes.extend(big_indices)
        extra = max(0, rounds - len(mistakes))
        others = [index for index in range(count) if index not in mistakes]
        if extra > 0 and others:
            picked = _sample_weighted(rng, [mistake_bias[index] for index in others], extra)
            mistakes.extend(others[position] for position in picked)
    else:
        mistakes.extend(_sample_weighted(rng, mistake_bias, rounds))

    mistake_share = 0.9 if deduction_ratio <= 0.15 else (0.82 if deduction_ratio <= 0.3 else 0.7)
    mistake_weight = sum(propensity[index] for index in mistakes) or 1.0
    ordinary = [index for index in range(count) if index not in mistakes]
    ideal: list[float] = []
    for index in range(count):
        if index in mistakes:
            base = loss_slots * mistake_share * propensity[index] / mistake_weight
        elif ordinary:
            base = loss_slots * (1.0 - mistake_share) / len(ordinary)
        else:
            base = 0.0
        ideal.append(base * math.exp(sigma * rng.next_gaussian()) if sigma > 0.0 else base)

    ideal_sum = sum(ideal)
    scaled_ideal = [value * (loss_slots / ideal_sum) for value in ideal] if ideal_sum > 0.0 else ideal
    cap_ratio = _loss_cap_ratio(target_rate)
    headroom = [max(0, slots - 1) for slots in max_slots]
    caps = [max(0, min(headroom[index], math.floor(max_slots[index] * cap_ratio))) for index in range(count)]
    losses = [max(0, min(caps[index], math.floor(scaled_ideal[index]))) for index in range(count)]
    remaining = loss_slots - sum(losses)

    def pick_victim() -> int:
        best_index = -1
        best_residual: float | None = None
        for index in range(count):
            if losses[index] >= caps[index]:
                continue
            residual = scaled_ideal[index] - losses[index]
            if best_residual is None or residual > best_residual:
                best_index = index
                best_residual = residual
        return best_index

    while remaining > 0:
        victim = pick_victim()
        if victim < 0:
            relaxed = False
            for index in range(count):
                if caps[index] < headroom[index]:
                    caps[index] = headroom[index]
                    relaxed = True
            if not relaxed:
                for index in range(count):
                    if caps[index] < max_slots[index]:
                        caps[index] = max(0, max_slots[index])
                        relaxed = True
            if not relaxed:
                break
            continue
        losses[victim] += 1
        remaining -= 1

    # Give each sufficiently large question at least one lost slot when possible.
    if big_indices and loss_slots >= len(big_indices):
        for index in big_indices:
            if losses[index] > 0 or caps[index] < 1:
                continue
            donor_index = -1
            donor_loss = -1
            for other in range(count):
                if other == index:
                    continue
                candidate = losses[other]
                if candidate >= 2 or (candidate >= 1 and shares[other] < _BIG_QUESTION_SHARE):
                    if candidate > donor_loss:
                        donor_loss = candidate
                        donor_index = other
            if donor_index < 0:
                continue
            losses[donor_index] -= 1
            losses[index] += 1
    return losses


def calc_target_ise_scores_by_full(
    target_rate_percent: float,
    full_points: list[float],
    all_or_nothing: list[bool],
    seed: int,
) -> tuple[list[float], list[float]]:
    """Allocate a target rate across question maxima and infer ISE scores."""
    count = len(full_points)
    if count <= 0:
        return [], []
    rate = float(target_rate_percent) / 100.0
    total_full = sum(max(0.0, point) for point in full_points)
    max_slots = [math.ceil(max(0.0, point) / GRADUATION) for point in full_points]
    if total_full <= 0.0:
        return [5.0] * count, [0.0] * count

    target_total = total_full * rate
    flags = list(all_or_nothing[:count]) + [False] * max(0, count - len(all_or_nothing))
    binary_indices = [index for index in range(count) if flags[index] and full_points[index] > 0.0]
    cont_indices = [index for index in range(count) if index not in binary_indices]
    if not binary_indices:
        return _continuous_scores(full_points, max_slots, target_total, target_rate_percent, _JavaRandom(seed))

    rng = _JavaRandom(seed)
    ise_scores = [0.0] * count
    awarded_scores = [0.0] * count
    cont_full = sum(max(0.0, full_points[index]) for index in cont_indices)
    binary_floor = max(0.0, target_total - cont_full)
    order = sorted(
        ((index, max(0.0, full_points[index]) ** 0.9 * (0.5 + rng.next_double())) for index in binary_indices),
        key=lambda pair: pair[1],
        reverse=True,
    )
    binary_full: list[int] = []
    binary_awarded = 0.0
    for index, _ in order:
        point = max(0.0, full_points[index])
        if binary_awarded + point <= target_total + 1e-9:
            binary_full.append(index)
            binary_awarded += point
    if binary_awarded < binary_floor - 1e-9:
        rest = sorted(
            (index for index in binary_indices if index not in binary_full),
            key=lambda index: max(0.0, full_points[index]),
        )
        for index in rest:
            if binary_awarded >= binary_floor - 1e-9:
                break
            point = max(0.0, full_points[index])
            if binary_awarded + point <= target_total + 1e-9:
                binary_full.append(index)
                binary_awarded += point
            else:
                if abs(binary_awarded + point - target_total) <= abs(binary_awarded - target_total):
                    binary_full.append(index)
                    binary_awarded += point
                break
    binary_awarded = sum(max(0.0, full_points[index]) for index in binary_full)

    for index in binary_indices:
        point = max(0.0, full_points[index])
        if index in binary_full:
            ise_scores[index] = 5.0
            awarded_scores[index] = min(point, _round_points(point))
        else:
            ise_scores[index] = 0.0
            awarded_scores[index] = 0.0

    if cont_indices:
        cont_points = [full_points[index] for index in cont_indices]
        cont_slots = [max_slots[index] for index in cont_indices]
        cont_target = max(0.0, min(cont_full, target_total - binary_awarded))
        continuous_ise, continuous_awarded = _continuous_scores(
            cont_points, cont_slots, cont_target, target_rate_percent, rng
        )
        for position, index in enumerate(cont_indices):
            ise_scores[index] = continuous_ise[position] if position < len(continuous_ise) else 5.0
            awarded_scores[index] = continuous_awarded[position] if position < len(continuous_awarded) else 0.0
    return ise_scores, awarded_scores


def _continuous_scores(
    full_points: list[float],
    max_slots: list[int],
    target_total: float,
    target_rate_percent: float,
    rng: _JavaRandom,
) -> tuple[list[float], list[float]]:
    total_max_slots = sum(max_slots)
    target_slots = int(_kotlin_round(target_total / GRADUATION))
    target_slots = max(0, min(total_max_slots, target_slots))
    loss = _allocate_loss_slots(
        full_points, total_max_slots - target_slots, max_slots, target_rate_percent, rng
    )
    slots = [max_slots[index] - loss[index] for index in range(len(full_points))]

    def award_for(index: int, slot_count: int) -> float:
        full = max(0.0, full_points[index])
        if full <= 0.0:
            return 0.0
        return min(full, _round_points(slot_count * GRADUATION))

    awarded_scores = [award_for(index, slots[index]) for index in range(len(full_points))]
    count = len(full_points)
    for _ in range(4 * count + 8):
        gap = target_total - sum(awarded_scores)
        if abs(gap) <= 1e-9:
            break
        if gap > 0.0:
            best_index = -1
            best_gain = 0.0
            for index in range(count):
                if slots[index] >= max_slots[index]:
                    continue
                gain = award_for(index, slots[index] + 1) - awarded_scores[index]
                if gain <= 1e-9 or gain > gap + 1e-9:
                    continue
                if gain > best_gain:
                    best_index = index
                    best_gain = gain
            if best_index < 0:
                break
            slots[best_index] += 1
            awarded_scores[best_index] = award_for(best_index, slots[best_index])
        else:
            candidates: list[int] = []
            for index in range(count):
                if slots[index] <= 0:
                    continue
                drop = awarded_scores[index] - award_for(index, slots[index] - 1)
                if drop <= 1e-9 or drop > -gap + 1e-9:
                    continue
                candidates.append(index)
            if not candidates:
                break
            chosen = candidates[rng.next_int(len(candidates))]
            slots[chosen] -= 1
            awarded_scores[chosen] = award_for(chosen, slots[chosen])

    return ([_ise_for_score_slot(slots[index], full_points[index]) for index in range(count)], awarded_scores)


def reconcile_ise_scores_to_target(
    ise_scores: list[float],
    awarded_scores: list[float],
    full_points: list[float],
    target_total: float,
    objective_flags: list[bool],
) -> tuple[list[float], list[float]]:
    """Reconcile per-question score slots against the official ledger target."""
    count = len(full_points)
    if count == 0:
        return [], []
    max_slots = [max(0, math.ceil(max(0.0, point) / GRADUATION)) for point in full_points]
    slots = [
        max(0, min(max_slots[index], int(_kotlin_round((awarded_scores[index] if index < len(awarded_scores) else 0.0) / GRADUATION))))
        for index in range(count)
    ]

    def objective(index: int) -> bool:
        return index < len(objective_flags) and bool(objective_flags[index])

    def contribution_at(index: int, slot: int) -> float:
        if objective(index) and slot > 0:
            return _official_contribution(5.0, full_points[index])
        return _contribution_for_score_slot(slot, full_points[index])

    total = sum(contribution_at(index, slots[index]) for index in range(count))
    if target_total is None or target_total <= 0.0:
        return (
            [_ise_for_score_slot(slots[index], full_points[index]) for index in range(count)],
            [_awarded_for_score_slot(slots[index], full_points[index]) for index in range(count)],
        )

    tolerance = 0.005 * max(1, count) + 0.5 * GRADUATION + 1e-9
    steps = 0
    max_steps = 4 * count + 8
    while abs(total - target_total) > tolerance and steps < max_steps:
        steps += 1
        need_more = target_total - total > 0.0
        best_index = -1
        best_gain = -math.inf
        for index in range(count):
            slot = slots[index]
            if need_more:
                if slot >= max_slots[index]:
                    continue
                next_slot = max_slots[index] if objective(index) else slot + 1
                if next_slot <= slot:
                    continue
                gain = contribution_at(index, next_slot) - contribution_at(index, slot)
                if gain > best_gain + 1e-12:
                    best_gain = gain
                    best_index = index
            else:
                if slot <= 0:
                    continue
                next_slot = 0 if objective(index) else slot - 1
                if next_slot >= slot:
                    continue
                loss = contribution_at(index, slot) - contribution_at(index, next_slot)
                if best_index < 0 or loss < best_gain - 1e-12:
                    best_gain = loss
                    best_index = index
        if best_index < 0:
            break
        slot = slots[best_index]
        next_slot = (
            (max_slots[best_index] if need_more else 0)
            if objective(best_index)
            else slot + (1 if need_more else -1)
        )
        total += contribution_at(best_index, next_slot) - contribution_at(best_index, slot)
        slots[best_index] = next_slot

    return (
        [_ise_for_score_slot(slots[index], full_points[index]) for index in range(count)],
        [_awarded_for_score_slot(slots[index], full_points[index]) for index in range(count)],
    )


def build_score_detail(ise: float, category: str, choose: str, choose_id: str) -> str:
    total = min(5.0, max(0.0, float(ise)))
    payload: dict[str, Any] = {
        "total_score": format2(total),
        "fluency_score": format2(min(5.0, total * 0.98)),
        "accuracy_score": format2(min(5.0, total * 0.99)),
        "integrity_score": format2(min(5.0, total * 0.99)),
        "standard_score": format2(min(5.0, total * 0.97)),
        "category": category,
        "rate_scale": 1,
    }
    if choose:
        payload["choose"] = choose
    if choose_id:
        payload["choose_id"] = choose_id
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":"))


def profile_for_ise(ise: float) -> dict:
    total = min(5.0, max(0.0, float(ise)))
    return {
        "total": total,
        "accuracy": min(5.0, total * 0.99),
        "fluency": min(5.0, total * 0.98),
        "integrity": min(5.0, total * 0.99),
        "standard": min(5.0, total * 0.97),
    }


def _xml_escape(value: str) -> str:
    return (
        value.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace('"', "&quot;")
        .replace("\n", "&#10;")
        .replace("\r", "&#13;")
        .replace("\t", "&#9;")
    )


def _phonemes(word: str) -> list[str]:
    cleaned = re.sub(r"[^a-zA-Z]", "", word).lower()
    if not cleaned:
        return ["*"]
    pairs = {
        "th": "θ", "sh": "ʃ", "ch": "tʃ", "wh": "w", "ph": "f", "ck": "k",
        "ng": "ŋ", "oo": "uː", "ee": "iː", "ea": "iː", "ou": "aʊ",
        "ow": "aʊ", "ai": "eɪ", "ay": "eɪ", "oi": "ɔɪ", "oy": "ɔɪ",
    }
    result: list[str] = []
    index = 0
    while index < len(cleaned):
        pair = cleaned[index:index + 2]
        if len(pair) == 2 and pair in pairs:
            result.append(pairs[pair])
            index += 2
        else:
            result.append(cleaned[index])
            index += 1
    return result


def generate_score_xml(text: str, profile: dict, category: str, seed: int) -> str:
    effective = {
        key: min(5.0, max(0.0, float(profile[key])))
        for key in ("total", "accuracy", "fluency", "integrity", "standard")
    }
    rng = _JavaRandom(seed)

    def uniform(minimum: float, maximum: float) -> float:
        return minimum + (maximum - minimum) * rng.next_double()

    def bounded(value: float) -> float:
        return max(0.0, min(5.0, value))

    category_name = category if category in {"read_sentence", "read_chapter", "talk_recite", "talk_free"} else "read_chapter"
    parts = ['<?xml version="1.0" encoding="utf-8"?>\n', "<xml_result>", f"<{category_name}>"]
    standard = bounded(effective["total"] + uniform(-0.1, 0.1))
    parts.append(
        "<rec_paper"
        f' total_score="{format2(effective["total"])}"'
        f' accuracy_score="{format2(effective["accuracy"])}"'
        f' fluency_score="{format2(effective["fluency"])}"'
        f' integrity_score="{format2(effective["integrity"])}"'
        f' standard_score="{format2(standard)}"'
        f' stress_score="{format2(effective["standard"])}"'
        ' is_rejected="false"'
        ' except_info=""'
        f' content="{_xml_escape(text)}">'
    )
    sentences = [sentence.strip() for sentence in re.split(r"[.!?]+", text) if sentence.strip()]
    if not sentences:
        sentences = [text]
    for sentence_text in sentences:
        sentence_score = bounded(effective["total"] + uniform(-0.15, 0.15))
        parts.append(
            f'<sentence content="{_xml_escape(sentence_text)}" total_score="{format2(sentence_score)}">'
        )
        words = [word for word in re.split(r"\s+", sentence_text, flags=re.ASCII) if word.strip()]
        for word_text in words:
            word_score = bounded(sentence_score + uniform(-0.3, 0.3))
            parts.append(
                f'<word content="{_xml_escape(word_text)}" total_score="{format2(word_score)}" dp_message="0">'
            )
            for symbol in _phonemes(word_text):
                syll_score = bounded(word_score + uniform(-0.2, 0.2))
                parts.append(f'<syll content="{_xml_escape(symbol)}" score="{format2(syll_score)}"/>')
            parts.append("</word>")
        parts.append("</sentence>")
    parts.append(f"</rec_paper></{category_name}></xml_result>")
    return "".join(parts)


def _json_number(value: Any, default: float = 0.0) -> float:
    if isinstance(value, bool) or value is None:
        return default
    try:
        parsed = float(value)
    except (TypeError, ValueError, OverflowError):
        return default
    return parsed if math.isfinite(parsed) else default


def _official_question_count(value: Any) -> int:
    parsed: int | None = None
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        try:
            parsed = int(value)
        except (ValueError, OverflowError):
            parsed = None
    elif isinstance(value, str):
        try:
            parsed = int(float(value))
        except (ValueError, OverflowError):
            parsed = None
    return parsed if parsed is not None and parsed > 0 else 1


def _parse_order(value: Any, fallback: int) -> int:
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        try:
            return int(value)
        except (ValueError, OverflowError):
            return fallback
    try:
        return int(float(str(value)))
    except (TypeError, ValueError, OverflowError):
        return fallback


def _split_entry_score(score: float, count: int) -> list[float]:
    if count <= 1:
        return [round2(score)]
    each = round2(score / count)
    shares = [each] * count
    difference = round2(score - sum(shares))
    if difference != 0.0:
        shares[-1] = round2(shares[-1] + difference)
    return shares


def parse_official_res(res_json: dict | None) -> dict | None:
    if res_json is None:
        return None
    raw_total = _json_number(res_json.get("set_score"), 0.0)
    exam_types: list[dict] = []
    type_array = res_json.get("exam_type_list")
    if not isinstance(type_array, list):
        type_array = []
    for exam_type in type_array:
        if not isinstance(exam_type, dict):
            continue
        points: list[float] = []
        orders: list[int] = []
        entry_counts: list[int] = []
        exam_list = exam_type.get("exam_list")
        if not isinstance(exam_list, list):
            exam_list = []
        for exam in exam_list:
            if not isinstance(exam, dict):
                continue
            question_list = exam.get("question_list")
            if not isinstance(question_list, list):
                question_list = []
            size = 0
            for question in question_list:
                if not isinstance(question, dict):
                    continue
                size += 1
                score = _json_number(question.get("question_score"), 0.0)
                count = _official_question_count(question.get("question_count"))
                order = _parse_order(question.get("question_order"), len(orders) + 1)
                points.extend(_split_entry_score(score, count))
                orders.extend(order + offset for offset in range(count))
            entry_counts.append(size)
        exam_type_score = _json_number(exam_type.get("exam_type_score"), 0.0)
        exam_types.append({
            "name": str(exam_type.get("exam_type_name", "") if exam_type.get("exam_type_name") is not None else ""),
            "collector": str(exam_type.get("exam_type_collect", "") if exam_type.get("exam_type_collect") is not None else ""),
            "exam_type_score": exam_type_score,
            "points": points,
            "orders": orders,
            "entry_counts": entry_counts,
        })
    flat_points = [point for exam_type in exam_types for point in exam_type["points"]]
    flat_orders = [order for exam_type in exam_types for order in exam_type["orders"]]
    flat_counts = [size for exam_type in exam_types for size in exam_type["entry_counts"]]
    if not flat_points and raw_total <= 0.0:
        return None
    if raw_total <= 0.0:
        raw_total = _kotlin_round(sum(flat_points))
    return {
        "total": round2(raw_total),
        "per_question": flat_points,
        "orders": flat_orders,
        "exam_types": exam_types,
        "entry_count": len(flat_counts),
        "entry_counts": flat_counts,
    }


def _question_attr(question: Any, name: str, default: Any = "") -> Any:
    if isinstance(question, dict):
        return question.get(name, default)
    return getattr(question, name, default)


def _collector_key(value: Any) -> str:
    return str(value or "").strip().lower().removeprefix("collector.")


def _section_matches(group: dict, section: dict) -> bool:
    our_name = str(group["caption"] or "").strip()
    official_name = str(section["name"] or "").strip()
    if our_name and official_name and our_name == official_name:
        return True
    our_key = _collector_key(group["category"])
    official_key = _collector_key(section["collector"])
    return bool(our_key and official_key and our_key == official_key)


def _align_sections(groups: list[dict], sections: list[dict]) -> list[tuple[int, int]] | None:
    if len(groups) == len(sections) and all(_section_matches(groups[index], sections[index]) for index in range(len(groups))):
        return [(index, index) for index in range(len(groups))]
    pairs: list[tuple[int, int]] = []
    cursor = 0
    for group_index, group in enumerate(groups):
        found = -1
        for official_index in range(cursor, len(sections)):
            if _section_matches(group, sections[official_index]):
                found = official_index
                break
        if found < 0:
            return None
        pairs.append((group_index, found))
        cursor = found + 1
    return pairs


def _distribute_section_score(score: float, questions: list[Any]) -> list[float]:
    if not questions:
        return []
    weights = [float(_question_attr(question, "point", 0.0) or 0.0) for question in questions]
    weights = [weight if weight > 0.0 else 1.0 for weight in weights]
    total_weight = sum(weights) or float(len(weights))
    points = [round2(weight / total_weight * score) for weight in weights]
    difference = round2(score - sum(points))
    if difference != 0.0:
        points[-1] = round2(points[-1] + difference)
    return points


def _exam_type_score(section: dict) -> float:
    rounded_sum = _kotlin_round(sum(section["points"]))
    return rounded_sum if rounded_sum > 0.0 else section["exam_type_score"]


def map_official_res_to_questions(official_res: dict | None, questions: list) -> dict:
    """Map parsed official question maxima to duck-typed app questions."""
    unavailable = {"available": False, "points": [], "orders": [], "mode": "", "legacy_match": False}
    if official_res is None or not questions or not official_res.get("per_question"):
        return unavailable
    per_question = list(official_res["per_question"])
    official_orders = list(official_res.get("orders", []))
    legacy_match = official_res.get("entry_count", 0) == len(questions)
    if len(per_question) == len(questions):
        return {
            "available": True,
            "points": per_question,
            "orders": official_orders if len(official_orders) == len(per_question) else [],
            "mode": "positional",
            "legacy_match": legacy_match,
        }

    grouped: dict[Any, list[Any]] = {}
    for question in questions:
        grouped.setdefault(_question_attr(question, "section_order", 0), []).append(question)
    groups = []
    for section_order in sorted(grouped):
        group_questions = grouped[section_order]
        groups.append({
            "caption": _question_attr(group_questions[0], "section_caption", ""),
            "category": _question_attr(group_questions[0], "category", ""),
            "questions": group_questions,
        })
    sections = [
        section for section in official_res.get("exam_types", [])
        if section.get("points") or section.get("exam_type_score", 0.0) > 0.0
    ]
    if not groups or not sections:
        return {"available": False, "points": [], "orders": [], "mode": "", "legacy_match": legacy_match}
    pairs = _align_sections(groups, sections)
    if pairs is None:
        return {"available": False, "points": [], "orders": [], "mode": "", "legacy_match": legacy_match}

    points: list[float] = []
    orders: list[int] = []
    mode = "section_expanded"
    for group_index, official_index in pairs:
        group = groups[group_index]
        section = sections[official_index]
        our_count = len(group["questions"])
        if len(section["points"]) == our_count:
            section_points = section["points"]
            section_orders = section["orders"]
        elif _exam_type_score(section) > 0.0:
            section_points = _distribute_section_score(_exam_type_score(section), group["questions"])
            section_orders = []
            mode = "section_scaled"
        else:
            return {"available": False, "points": [], "orders": [], "mode": "", "legacy_match": legacy_match}
        if len(section_points) != our_count:
            return {"available": False, "points": [], "orders": [], "mode": "", "legacy_match": legacy_match}
        points.extend(section_points)
        orders.extend(section_orders)
    if len(points) != len(questions):
        return {"available": False, "points": [], "orders": [], "mode": "", "legacy_match": legacy_match}
    return {
        "available": True,
        "points": points,
        "orders": orders if len(orders) == len(points) else [],
        "mode": mode,
        "legacy_match": legacy_match,
    }


def normalize_section_name(name: Any) -> str:
    """Normalize section titles consistently with the UI (e.g. merge 朗读句子 1/2)."""
    text = str(name or "").strip()
    if re.match(r"^朗读句子(?:\s*\d+|\s*[（(]\d+[)）])$", text):
        return "朗读句子"
    return text


def get_question_section_name(question: Any) -> str:
    raw = (
        _question_attr(question, "section_caption", "")
        or _question_attr(question, "type_name", "")
        or _question_attr(question, "category", "")
    )
    return normalize_section_name(raw) or "未分类题目"


def _fmt_num(value: float) -> str:
    rounded = round(float(value), 3)
    if rounded == int(rounded):
        return str(int(rounded))
    return f"{rounded:.3f}".rstrip("0").rstrip(".")


def _objective_subset_sums(points: list[float]) -> list[float]:
    """Return sorted achievable sums (in points) for all-or-nothing questions."""
    cents_list = [max(0, int(round(max(0.0, float(p)) * 100.0))) for p in points if float(p) > 0.0]
    if not cents_list:
        return [0.0]
    if len(set(cents_list)) == 1:
        unit = cents_list[0]
        return [round(k * unit / 100.0, 2) for k in range(len(cents_list) + 1)]
    if sum(cents_list) > 100000:
        step = math.gcd(*cents_list)
        total = sum(cents_list)
        return [round(c / 100.0, 2) for c in range(0, total + 1, step)]
    sums = {0}
    for c in cents_list:
        sums |= {s + c for s in sums}
    return [round(s / 100.0, 2) for s in sorted(sums)]


def _oral_valid_scores(max_score: float) -> list[float]:
    """Return sorted achievable scores stepped by GRADUATION (0.125) up to max_score."""
    ceiling = max(0.0, float(max_score))
    if ceiling <= 0.0:
        return [0.0]
    steps = int(math.floor((ceiling + 1e-9) / GRADUATION))
    values = [round(s * GRADUATION, 3) for s in range(steps + 1)]
    rounded_max = round2(ceiling)
    if not values or abs(values[-1] - rounded_max) > 1e-4:
        if values and values[-1] > rounded_max:
            values = [v for v in values if v < rounded_max - 1e-4]
        values.append(rounded_max)
    return values


def describe_section_granularity(points: list[float], objective_flags: list[bool]) -> dict:
    """Compute section scoring kind, step granularity, and valid achievable scores."""
    obj_points = [round2(float(p)) for p, flag in zip(points, objective_flags) if flag and float(p) > 0.0]
    oral_points = [round2(float(p)) for p, flag in zip(points, objective_flags) if not flag and float(p) > 0.0]
    max_score = round2(sum(max(0.0, float(p)) for p in points))

    if obj_points and not oral_points:
        kind = "objective"
        valid_scores = _objective_subset_sums(obj_points)
        unique_pts = sorted(set(obj_points))
        if len(unique_pts) == 1:
            granularity = unique_pts[0]
            label = f"客观题 · 每题 {_fmt_num(granularity)} 分（仅全对或零分）"
        else:
            cents = [max(1, int(round(p * 100.0))) for p in unique_pts]
            granularity = round(math.gcd(*cents) / 100.0, 2)
            pts_desc = " / ".join(f"{_fmt_num(p)}分" for p in unique_pts)
            label = f"客观题 · 含 {pts_desc}（仅按小题组合得分）"
    elif oral_points and not obj_points:
        kind = "oral"
        granularity = GRADUATION
        valid_scores = _oral_valid_scores(max_score)
        label = f"口语题 · 最小粒度 {_fmt_num(GRADUATION)} 分（1/8 分连续评分）"
    elif obj_points and oral_points:
        kind = "mixed"
        granularity = GRADUATION
        obj_sums = _objective_subset_sums(obj_points)
        oral_max = round2(sum(oral_points))
        oral_vals = _oral_valid_scores(oral_max)
        combined = {round(o + r, 3) for o in obj_sums for r in oral_vals}
        valid_scores = sorted(combined)
        label = f"混合题型 · 客观题按题计分 + 口语题 {_fmt_num(GRADUATION)} 分档"
    else:
        kind = "oral"
        granularity = GRADUATION
        valid_scores = [0.0]
        label = f"最小粒度 {_fmt_num(GRADUATION)} 分"

    return {
        "kind": kind,
        "granularity": granularity,
        "granularity_label": label,
        "valid_scores": valid_scores,
        "max_score": max_score,
    }


def group_questions_into_sections(
    questions: list[Any],
    full_points: list[float] | None = None,
    objective_flags: list[bool] | None = None,
) -> list[dict]:
    """Group ordered questions into display sections with scoring granularity metadata."""
    sections: list[dict] = []
    for idx, q in enumerate(questions):
        name = get_question_section_name(q)
        pt = (
            float(full_points[idx])
            if full_points is not None and idx < len(full_points)
            else float(_question_attr(q, "point", 0.0) or 0.0)
        )
        if objective_flags is not None and idx < len(objective_flags):
            is_obj = bool(objective_flags[idx])
        else:
            is_obj = classify_question_type(
                str(_question_attr(q, "category", "") or ""),
                str(_question_attr(q, "type_name", "") or ""),
                list(_question_attr(q, "options", []) or []),
            )[1]
        if not sections or sections[-1]["name"] != name:
            sections.append({
                "index": len(sections),
                "name": name,
                "question_indices": [idx],
                "question_points": [round2(pt)],
                "objective_flags": [is_obj],
            })
        else:
            last = sections[-1]
            last["question_indices"].append(idx)
            last["question_points"].append(round2(pt))
            last["objective_flags"].append(is_obj)

    for sec in sections:
        info = describe_section_granularity(sec["question_points"], sec["objective_flags"])
        sec["question_count"] = len(sec["question_indices"])
        sec["max_score"] = info["max_score"]
        sec["kind"] = info["kind"]
        sec["granularity"] = info["granularity"]
        sec["granularity_label"] = info["granularity_label"]
        sec["valid_scores"] = info["valid_scores"]
        sec.pop("objective_flags", None)
    return sections


def _pick_objective_subset(points: list[float], target_score: float, rng: _JavaRandom) -> list[bool]:
    """Choose an all-or-nothing subset of objective questions closest to target_score."""
    count = len(points)
    if count == 0:
        return []
    cents = [max(0, int(round(max(0.0, float(p)) * 100.0))) for p in points]
    positive_indices = [i for i, c in enumerate(cents) if c > 0]
    if not positive_indices:
        return [False] * count

    total_cents = sum(cents[i] for i in positive_indices)
    target_cents = max(0, min(total_cents, int(round(max(0.0, float(target_score)) * 100.0))))
    if target_cents == 0:
        return [False] * count
    if target_cents >= total_cents:
        return [c > 0 for c in cents]

    # Fast exact randomized selection when all positive questions share the same point value.
    unique_pos = {cents[i] for i in positive_indices}
    if len(unique_pos) == 1:
        unit = next(iter(unique_pos))
        k = max(0, min(len(positive_indices), int(_kotlin_round(target_cents / unit))))
        pool = list(positive_indices)
        chosen_set: set[int] = set()
        for _ in range(k):
            pick_pos = rng.next_int(len(pool))
            chosen_set.add(pool.pop(pick_pos))
        return [i in chosen_set for i in range(count)]

    # Randomized DP for heterogeneous question points within a section.
    if total_cents <= 100000 and len(positive_indices) <= 80:
        order = list(positive_indices)
        for i in range(len(order) - 1, 0, -1):
            j = rng.next_int(i + 1)
            order[i], order[j] = order[j], order[i]
        reachable: dict[int, tuple[int, int] | None] = {0: None}
        for idx in order:
            c = cents[idx]
            for s in list(reachable.keys()):
                nxt = s + c
                if nxt not in reachable:
                    reachable[nxt] = (s, idx)
        best_sum = min(reachable.keys(), key=lambda s: (abs(s - target_cents), -s))
        chosen_set = set()
        cur = best_sum
        while cur > 0 and reachable[cur] is not None:
            prev_sum, idx = reachable[cur]  # type: ignore[misc]
            chosen_set.add(idx)
            cur = prev_sum
        return [i in chosen_set for i in range(count)]

    # Large fallback: reuse calc_target_ise_scores_by_full binary selection.
    _, awarded = calc_target_ise_scores_by_full(
        (target_cents / total_cents * 100.0), points, [True] * count, rng.next_int(1 << 30)
    )
    return [awarded[i] > 0.0 for i in range(count)]


def _tighten_oral_slots(
    slots: list[int],
    max_slots: list[int],
    full_points: list[float],
    target_total: float,
) -> list[int]:
    """Perform single-slot refinements so sum of official contributions is as close to target_total as possible."""
    count = len(full_points)
    if count == 0:
        return slots
    slots = list(slots)
    cur_contribs = [_contribution_for_score_slot(slots[i], full_points[i]) for i in range(count)]
    cur_sum = sum(cur_contribs)
    cur_err = abs(cur_sum - target_total)
    for _ in range(4 * count + 8):
        if cur_err <= 0.011:
            break
        best_idx = -1
        best_next_slot = -1
        best_new_err = cur_err
        best_new_contrib = 0.0
        for i in range(count):
            for delta in (-1, 1):
                nxt = slots[i] + delta
                if nxt < 0 or nxt > max_slots[i]:
                    continue
                new_contrib = _contribution_for_score_slot(nxt, full_points[i])
                new_sum = cur_sum - cur_contribs[i] + new_contrib
                new_err = abs(new_sum - target_total)
                if new_err + 1e-6 < best_new_err:
                    best_new_err = new_err
                    best_idx = i
                    best_next_slot = nxt
                    best_new_contrib = new_contrib
        if best_idx < 0:
            break
        slots[best_idx] = best_next_slot
        cur_sum = cur_sum - cur_contribs[best_idx] + best_new_contrib
        cur_contribs[best_idx] = best_new_contrib
        cur_err = best_new_err
    return slots


def allocate_section_scores(
    target_score: float,
    full_points: list[float],
    objective_flags: list[bool],
    seed: int,
) -> tuple[list[float], list[float]]:
    """Allocate target_score within a single section respecting question-type granularity."""
    count = len(full_points)
    if count <= 0:
        return [], []
    sec_full = round2(sum(max(0.0, float(p)) for p in full_points))
    if sec_full <= 0.0:
        return [5.0] * count, [0.0] * count

    clamped_target = max(0.0, min(sec_full, float(target_score)))
    if clamped_target <= 0.0:
        return [0.0] * count, [0.0] * count
    if clamped_target >= sec_full - 1e-6:
        ise_out = []
        aw_out = []
        for i, pt in enumerate(full_points):
            p = max(0.0, float(pt))
            if p <= 0.0:
                ise_out.append(5.0)
                aw_out.append(0.0)
            elif objective_flags[i]:
                ise_out.append(5.0)
                aw_out.append(round2(p))
            else:
                ms = max(0, math.ceil(p / GRADUATION))
                ise_out.append(_ise_for_score_slot(ms, p))
                aw_out.append(round2(p))
        return ise_out, aw_out

    rng = _JavaRandom(seed)
    obj_indices = [i for i in range(count) if objective_flags[i] and full_points[i] > 0.0]
    oral_indices = [i for i in range(count) if not objective_flags[i] and full_points[i] > 0.0]

    ise_scores = [0.0] * count
    awarded_scores = [0.0] * count

    if obj_indices and not oral_indices:
        obj_pts = [full_points[i] for i in obj_indices]
        chosen = _pick_objective_subset(obj_pts, clamped_target, rng)
        for pos, idx in enumerate(obj_indices):
            if chosen[pos]:
                ise_scores[idx] = 5.0
                awarded_scores[idx] = round2(full_points[idx])
            else:
                ise_scores[idx] = 0.0
                awarded_scores[idx] = 0.0
        return ise_scores, awarded_scores

    if oral_indices and not obj_indices:
        oral_pts = [full_points[i] for i in oral_indices]
        oral_full = sum(oral_pts)
        max_slots = [max(0, math.ceil(max(0.0, p) / GRADUATION)) for p in oral_pts]
        rate_pct = (clamped_target / oral_full * 100.0) if oral_full > 0 else 0.0
        oral_ise, oral_aw = calc_target_ise_scores_by_full(
            rate_pct, oral_pts, [False] * len(oral_pts), seed
        )
        oral_ise, oral_aw = reconcile_ise_scores_to_target(
            oral_ise, oral_aw, oral_pts, clamped_target, [False] * len(oral_pts)
        )
        slots = [
            max(0, min(max_slots[i], int(_kotlin_round(oral_aw[i] / GRADUATION))))
            for i in range(len(oral_pts))
        ]
        slots = _tighten_oral_slots(slots, max_slots, oral_pts, clamped_target)
        for pos, idx in enumerate(oral_indices):
            ise_scores[idx] = _ise_for_score_slot(slots[pos], oral_pts[pos])
            awarded_scores[idx] = _awarded_for_score_slot(slots[pos], oral_pts[pos])
        return ise_scores, awarded_scores

    # Mixed section: pick best achievable (obj_sum, oral_target) split.
    obj_pts = [full_points[i] for i in obj_indices]
    oral_pts = [full_points[i] for i in oral_indices]
    oral_full = round2(sum(oral_pts))
    obj_sums = _objective_subset_sums(obj_pts)
    desired_obj_ratio = clamped_target / sec_full
    best_obj_sum = min(
        obj_sums,
        key=lambda o: (
            abs((o + max(0.0, min(oral_full, clamped_target - o))) - clamped_target),
            abs((o / max(1e-9, sum(obj_pts))) - desired_obj_ratio),
        ),
    )
    oral_target = max(0.0, min(oral_full, clamped_target - best_obj_sum))

    sub_ise, sub_aw = allocate_section_scores(best_obj_sum, obj_pts, [True] * len(obj_pts), seed)
    for pos, idx in enumerate(obj_indices):
        ise_scores[idx] = sub_ise[pos]
        awarded_scores[idx] = sub_aw[pos]

    oral_ise, oral_aw = allocate_section_scores(oral_target, oral_pts, [False] * len(oral_pts), seed ^ 0x9E3779B9)
    for pos, idx in enumerate(oral_indices):
        ise_scores[idx] = oral_ise[pos]
        awarded_scores[idx] = oral_aw[pos]

    return ise_scores, awarded_scores


_LISTENING_SECTION_PATTERN = re.compile(r"听|section\s*[a-c]\b", re.I)
# 上海卷听力两种分值：Section A 每题 1 分、Section B 每题 1.5 分
_SHANGHAI_LISTENING_LOSS_LADDER = ((85.0, 1.0), (80.0, 1.5))
_SHANGHAI_LISTENING_FLOOR_LOSSES = (1.0, 1.5)


def is_listening_section_name(name: str) -> bool:
    """听力大题：中文卷按「听」字样，上海卷按 Section A/B/C。"""
    return bool(_LISTENING_SECTION_PATTERN.search(str(name or "")))


def listening_loss_values(target_rate_percent: float, is_shanghai: bool) -> list[float]:
    """「听力做得好」在给定总得分率下应扣掉的听力分值。"""
    rate = float(target_rate_percent)
    if rate >= 90.0 - 1e-9:
        return []
    if not is_shanghai:
        return []
    for threshold, loss in _SHANGHAI_LISTENING_LOSS_LADDER:
        if rate >= threshold - 1e-9:
            return [loss]
    return list(_SHANGHAI_LISTENING_FLOOR_LOSSES)


def _pick_point_candidate(
    pool: list[int], points: list[float], wanted: float, rng: _JavaRandom
) -> int:
    """在 pool 里随机挑一道分值最接近 wanted 的题。"""
    candidates = [index for index in pool if abs(points[index] - wanted) <= 0.01]
    if not candidates:
        gap = min(abs(points[index] - wanted) for index in pool)
        candidates = [index for index in pool if abs(abs(points[index] - wanted) - gap) <= 1e-9]
    return candidates[rng.next_int(len(candidates))]


def allocate_with_listening_bias(
    questions: list[Any],
    full_points: list[float],
    objective_flags: list[bool],
    target_total: float,
    target_rate_percent: float,
    is_shanghai: bool,
    seed: int,
) -> tuple[list[float], list[float], dict]:
    """按总分比例配分，但先把听力大题的失分固定在指定几道题上。

    听力以外的题目按剩余目标分配；当目标分低到听力保不住时，缺口改由听力自己承担，
    总分始终向 target_total 收敛。
    """
    count = len(full_points)
    info: dict = {
        "applied": False,
        "sections": [],
        "lost_orders": [],
        "loss_points": 0.0,
        "score": 0.0,
        "max_score": 0.0,
    }
    if count <= 0:
        return [], [], info

    sections = group_questions_into_sections(questions, full_points, objective_flags)
    named = [sec for sec in sections if is_listening_section_name(sec["name"])]
    # 听力理解题优先取客观题大题；只有听完口头作答的卷子才退回带「听」字的口语大题
    listening_sections = [sec for sec in named if sec["kind"] == "objective"] or named
    listening_idx = [index for sec in listening_sections for index in sec["question_indices"]]
    if not listening_idx:
        ise_scores, awarded_scores = calc_target_ise_scores_by_full(
            target_rate_percent, full_points, objective_flags, seed
        )
        ise_scores, awarded_scores = reconcile_ise_scores_to_target(
            ise_scores, awarded_scores, full_points, target_total, objective_flags
        )
        return ise_scores, awarded_scores, info

    rng = _JavaRandom(seed)
    points = [max(0.0, float(point)) for point in full_points]
    listening_set = set(listening_idx)
    rest_idx = [index for index in range(count) if index not in listening_set]

    losses: list[int] = []
    if target_rate_percent >= 90.0 - 1e-9:
        pass
    elif is_shanghai:
        for wanted in listening_loss_values(target_rate_percent, True):
            pool = [index for index in listening_idx if index not in losses]
            if not pool:
                break
            losses.append(_pick_point_candidate(pool, points, wanted, rng))
    else:
        losses.append(listening_idx[rng.next_int(len(listening_idx))])

    ise_scores = [0.0] * count
    awarded_scores = [0.0] * count
    for index in listening_idx:
        if index in losses:
            continue
        ise_scores[index] = 5.0
        awarded_scores[index] = round2(points[index])

    listening_awarded = round2(sum(awarded_scores[index] for index in listening_idx))
    listening_full = round2(sum(points[index] for index in listening_idx))
    rest_target = round2(float(target_total) - listening_awarded)
    rest_full = round2(sum(points[index] for index in rest_idx))
    rest_flags = [bool(objective_flags[index]) for index in rest_idx]
    rest_points = [points[index] for index in rest_idx]

    if rest_idx and rest_full > 0.0 and rest_target >= -1e-9:
        if rest_target <= 1e-9:
            rest_ise = [0.0] * len(rest_idx)
            rest_aw = [0.0] * len(rest_idx)
        else:
            rest_ise, rest_aw = allocate_section_scores(
                rest_target, rest_points, rest_flags, seed
            )
        for position, index in enumerate(rest_idx):
            ise_scores[index] = rest_ise[position]
            awarded_scores[index] = rest_aw[position]
    else:
        # 目标分低于「听力保底」下限：其余题目清零，缺口只能落在听力上
        listening_points = [points[index] for index in listening_idx]
        listening_flags = [bool(objective_flags[index]) for index in listening_idx]
        listening_ise, listening_aw = allocate_section_scores(
            float(target_total), listening_points, listening_flags, seed
        )
        for position, index in enumerate(listening_idx):
            ise_scores[index] = listening_ise[position]
            awarded_scores[index] = listening_aw[position]
        losses = [
            index for index in listening_idx if awarded_scores[index] < points[index] - 1e-9
        ]

    info.update(
        {
            "applied": True,
            "sections": [sec["name"] for sec in listening_sections],
            "lost_orders": [index + 1 for index in sorted(losses)],
            "loss_points": round2(sum(points[index] for index in losses)),
            "score": round2(sum(awarded_scores[index] for index in listening_idx)),
            "max_score": listening_full,
        }
    )
    return ise_scores, awarded_scores, info


def allocate_by_section_targets(
    questions: list[Any],
    section_targets: list[dict],
    full_points: list[float],
    objective_flags: list[bool],
    default_ratio: float,
    seed: int,
) -> tuple[list[float], list[float], list[dict]]:
    """Allocate scores across all sections using custom per-section targets."""
    count = len(questions)
    ise_scores = [0.0] * count
    awarded_scores = [0.0] * count
    sections = group_questions_into_sections(questions, full_points, objective_flags)

    # Match incoming section_targets to parsed sections deterministically.
    matched_targets: dict[int, dict] = {}
    used_payload_indices: set[int] = set()

    # Pass 1: exact question_indices or section index match with compatible name.
    for sec in sections:
        sec_idx = sec["index"]
        sec_set = set(sec["question_indices"])
        for p_idx, item in enumerate(section_targets):
            if p_idx in used_payload_indices:
                continue
            q_idxs = item.get("question_indices")
            if isinstance(q_idxs, list) and q_idxs and set(int(x) for x in q_idxs) == sec_set:
                matched_targets[sec_idx] = item
                used_payload_indices.add(p_idx)
                break

    # Pass 2: match by explicit index (with name check if provided).
    for sec in sections:
        sec_idx = sec["index"]
        if sec_idx in matched_targets:
            continue
        for p_idx, item in enumerate(section_targets):
            if p_idx in used_payload_indices:
                continue
            item_index = item.get("index")
            item_name = normalize_section_name(item.get("name") or "")
            if item_index is not None and int(item_index) == sec_idx and (not item_name or item_name == sec["name"]):
                matched_targets[sec_idx] = item
                used_payload_indices.add(p_idx)
                break

    # Pass 3: match remaining by normalized section name in order.
    for sec in sections:
        sec_idx = sec["index"]
        if sec_idx in matched_targets:
            continue
        for p_idx, item in enumerate(section_targets):
            if p_idx in used_payload_indices:
                continue
            item_name = normalize_section_name(item.get("name") or "")
            if item_name and item_name == sec["name"]:
                matched_targets[sec_idx] = item
                used_payload_indices.add(p_idx)
                break

    section_summary: list[dict] = []
    for sec in sections:
        sec_idx = sec["index"]
        idxs = sec["question_indices"]
        sec_pts = [full_points[i] for i in idxs]
        sec_flags = [objective_flags[i] for i in idxs]
        sec_full = round2(sum(sec_pts))
        item = matched_targets.get(sec_idx)
        if item is not None:
            raw_target = float(item.get("target_score", 0.0) or 0.0)
            submitted_max = item.get("max_score")
            if submitted_max is not None and float(submitted_max) > 0.0 and abs(float(submitted_max) - sec_full) > 0.02:
                raw_target = raw_target * (sec_full / float(submitted_max))
            sec_target = max(0.0, min(sec_full, raw_target))
        else:
            sec_target = round2(sec_full * max(0.0, min(float(default_ratio), 1.0)))

        sec_ise, sec_aw = allocate_section_scores(
            sec_target, sec_pts, sec_flags, seed + sec_idx * 1009
        )
        for pos, q_idx in enumerate(idxs):
            ise_scores[q_idx] = sec_ise[pos]
            awarded_scores[q_idx] = sec_aw[pos]

        section_summary.append({
            "index": sec_idx,
            "name": sec["name"],
            "kind": sec["kind"],
            "question_count": sec["question_count"],
            "target_score": round2(sec_target),
            "awarded_score": round2(sum(sec_aw)),
            "max_score": sec_full,
        })

    return ise_scores, awarded_scores, section_summary
