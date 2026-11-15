"""新功能自测：缺题诊断、TXT 导出、多任务并行、终止语义、TTS。

python -m ets100.tests_features
"""

from __future__ import annotations

import json
import os
import shutil
import tempfile
import threading
import time
from pathlib import Path

from . import auth, engine, paper, tts

ROOT = Path(__file__).resolve().parents[3] / "上游客户端" / "ets读取"
BEIJING = ROOT / "北京初中resoure"


def _paper_from_fixture() -> paper.Paper:
    """用真实北京初中样例（10 包 + 模板）拼一份卷子，不联网。"""
    tmp = tempfile.mkdtemp(prefix="ets100_diag_")
    dest = Path(tmp) / "paper"
    dest.mkdir(parents=True)
    res_json = None
    index = 0
    for source in sorted(BEIJING.iterdir()):
        if not source.is_dir():
            continue
        if (source / "content.json").exists():
            target = dest / f"paper_{index:02d}"
            shutil.copytree(source, target)
            index += 1
        candidate = source / "res.json"
        if candidate.exists() and res_json is None:
            res_json = json.loads(candidate.read_text(encoding="utf-8"))
    parsed = paper.parse_paper_dir(str(dest), res_json)
    shutil.rmtree(tmp, ignore_errors=True)
    return parsed


def test_diagnostics():
    parsed = _paper_from_fixture()
    assert parsed.questions, "样例应当解析出题目"

    class Fake(auth.AuthState):
        pass

    eng = engine.AutoCompleteEngine(auth.AuthState(), "", work_dir=tempfile.mkdtemp(prefix="ets100_en_"))
    eng._packages = [
        {"dir": f"paper_{i:02d}", "structure": "", "entity_id": q.entity_id}
        for i, q in enumerate(parsed.questions)
    ]
    eng._contents_total = len(parsed.questions)
    diagnostics = eng.build_diagnostics({"engine_area": "beijing"}, parsed, parsed.questions)

    assert diagnostics["sections"], "必须给出逐大题对账"
    total_expected = sum(row["expected_count"] for row in diagnostics["sections"])
    total_actual = sum(row["actual_count"] for row in diagnostics["sections"])
    print(f"大题 {len(diagnostics['sections'])} 个，期望 {total_expected} 题，实际 {total_actual} 题")
    print("summary:", diagnostics["summary"])
    for row in diagnostics["sections"]:
        print(f"  [{row['status']}] {row['name']}: {row['actual_count']}/{row['expected_count']} 题")
    assert total_actual == len(parsed.questions)
    assert diagnostics["missing_questions"] == max(0, total_expected - total_actual)
    assert "summary" in diagnostics and "unparsed_packages" in diagnostics

    # 人为丢掉一个大题的一半，确认能精确指出来
    victim = diagnostics["sections"][0]["name"]
    pruned = [q for q in parsed.questions if q.section_caption != victim]
    partial = [q for q in parsed.questions if q.section_caption == victim][:1]
    reduced = paper.Paper(
        questions=pruned + partial,
        total_score=parsed.total_score,
        res_json=parsed.res_json,
        region=parsed.region,
    )
    eng2 = engine.AutoCompleteEngine(auth.AuthState(), "", work_dir=tempfile.mkdtemp(prefix="ets100_en_"))
    eng2._packages = eng._packages
    diag2 = eng2.build_diagnostics({}, reduced, reduced.questions)
    missing = [row for row in diag2["sections"] if row["status"] != "ok"]
    assert any(row["name"] == victim for row in missing), "必须点名缺题的大题"
    assert diag2["missing_questions"] > 0
    print("缺题定位:", diag2["summary"])
    print("test_diagnostics OK")


def test_export():
    import app as app_module

    task = {
        "id": "parse-x",
        "kind": "parse",
        "homework_name": "高二(上)期中测试A",
        "result": {
            "region": "shanghai",
            "total_score": 35.0,
            "question_count": 2,
            "diagnostics": {"summary": "题量与官方模板一致", "sections": [], "unparsed_packages": []},
            "questions": [
                {"order": 0, "type_name": "听短对话选答案", "question_text": "What did he do?",
                 "options": ["A. x", "B. y"], "choose": "B", "answers": [], "point": 1.0},
                {"order": 1, "type_name": "朗读句子", "question_text": "", "options": [],
                 "choose": "", "answers": ["Read this."], "point": 0.5},
            ],
        },
    }
    text = app_module._export_parse(task)
    assert "高二(上)期中测试A" in text and "答案：B" in text and "参考：Read this." in text
    assert "== 听短对话选答案 ==" in text
    print(text.splitlines()[:6])
    print("test_export OK")


def test_cancel():
    state = auth.AuthState()
    cancel = threading.Event()
    eng = engine.AutoCompleteEngine(state, "", cancel=cancel)
    assert not eng.stopped()
    cancel.set()
    assert eng.stopped()
    try:
        eng.check_cancel("测试")
    except engine.TaskCancelled as exc:
        assert "测试" in str(exc)
    else:
        raise AssertionError("set 之后必须抛 TaskCancelled")
    print("test_cancel OK")


def test_tts():
    if not tts.available():
        print("test_tts SKIP（edge-tts 不可用）")
        return
    payload = tts.synthesize("In the school library.")
    assert payload and len(payload) > 1024, "合成结果应当是真实 MP3"
    assert payload[:1] == b"\xff", "MPEG 帧同步"
    cached = tts.synthesize("In the school library.")
    assert cached == payload, "同一文本应当命中内存缓存"
    assert tts.synthesize("") is None
    print(f"test_tts OK（{len(payload)} 字节）")


def test_parallel_tasks():
    """两个线程各自持任务表项，互不覆盖。"""
    import app as app_module

    homework = {"id": "h1", "name": "作业一"}
    app_module.task_store.clear()
    first = app_module._new_task("parse", homework)
    second = app_module._new_task("auto", homework)
    assert first != second
    assert set(app_module.task_store) == {first, second}, "新任务不能清掉在跑的任务"
    assert app_module.task_store[first]["cancel"] is not app_module.task_store[second]["cancel"]

    app_module._update_task(first, state="done", progress=100)
    app_module.task_store[second]["cancel"].set()
    app_module._finish(second, "stopped", label="已终止")
    assert app_module.task_store[first]["state"] == "done"
    assert app_module.task_store[second]["state"] == "stopped"

    summary = app_module.api_tasks()
    assert len(summary["tasks"]) == 2
    print("test_parallel_tasks OK")
    app_module.task_store.clear()


def main():
    test_diagnostics()
    test_export()
    test_cancel()
    test_tts()
    test_parallel_tasks()
    print("全部特性自测通过")


if __name__ == "__main__":
    main()
