"""接口层自测：多任务并行、终止、导出（不触网）。

python -m ets100.tests_api
"""

from __future__ import annotations

import io
import threading
import time
import zipfile

from fastapi.testclient import TestClient

import app as app_module
from ets100 import engine


def _client() -> TestClient:
    return TestClient(app_module.app)


def test_index_and_state():
    client = _client()
    page = client.get("/")
    assert page.status_code == 200
    assert "e听说自动完成" in page.text
    state = client.get("/api/state").json()
    assert "logged_in" in state and "accounts" in state
    print("test_index_and_state OK")


def test_multi_tasks_and_stop():
    client = _client()
    app_module.task_store.clear()
    # 直接建两个「在跑」的任务，不启后台线程：只验证任务表与终止语义，不触网
    first = app_module._new_task("parse", {"id": "9001", "name": "并行A"})
    second = app_module._new_task("auto", {"id": "9002", "name": "并行B"})
    assert first != second
    try:
        listing = client.get("/api/tasks").json()
        ids = {task["id"] for task in listing["tasks"]}
        assert {first, second} <= ids, "两份作业的任务必须同时存在"
        assert len(ids) == 2, "新任务不得覆盖旧任务"
        assert listing["running"] == 2
        assert first not in {task["id"] for task in listing["tasks"] if "cancel" in task}

        # 终止其中一个，另一个不受影响
        stop = client.post(f"/api/stop?task_id={first}").json()
        assert stop["stopped"] == [first]
        assert app_module.task_store[first]["cancel"].is_set()
        assert not app_module.task_store[second]["cancel"].is_set()
        assert app_module.task_store[first]["state"] == "stopping"

        # 后台线程收尾后落到 stopped，且不会被后到的 done 覆盖
        app_module._finish(first, "stopped", label="已终止")
        app_module._finish(first, "done", progress=100, label="解析完成")
        assert app_module.task_store[first]["state"] == "stopped"
        assert app_module.task_store[second]["state"] == "running"

        # 不带 task_id 时终止全部
        stop_all = client.post("/api/stop").json()
        assert stop_all["stopped"] == [second]
        assert app_module.task_store[second]["cancel"].is_set()
    finally:
        for task in list(app_module.task_store.values()):
            task["cancel"].set()
        app_module.task_store.clear()
    print("test_multi_tasks_and_stop OK")


def test_export_endpoint():
    client = _client()
    app_module.task_store.clear()
    task_id = "parse-9001-test"
    app_module.task_store[task_id] = {
        "id": task_id,
        "kind": "parse",
        "state": "done",
        "step": 7,
        "progress": 100,
        "label": "解析完成",
        "current": 2,
        "total": 2,
        "homework_id": "9001",
        "homework_name": "高二(上)期中测试A",
        "started_at": time.time(),
        "finished_at": time.time(),
        "cancel": threading.Event(),
        "error": None,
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
    res = client.get(f"/api/export?task_id={task_id}")
    assert res.status_code == 200
    assert "attachment" in res.headers["content-disposition"]
    body = res.content.decode("utf-8-sig")
    assert "答案：B" in body and "== 朗读句子 ==" in body
    print("test_export_endpoint OK")
    app_module.task_store.clear()


def test_export_rejects_running():
    client = _client()
    task_id = "auto-running"
    app_module.task_store[task_id] = {
        "id": task_id, "kind": "auto", "state": "running", "step": 1, "progress": 10,
        "label": "跑着", "current": 0, "total": 0, "homework_id": "1", "homework_name": "x",
        "started_at": time.time(), "finished_at": None, "cancel": threading.Event(),
        "error": None, "result": None,
    }
    assert client.get(f"/api/export?task_id={task_id}").status_code == 409
    assert client.get("/api/export?task_id=nope").status_code == 404
    app_module.task_store.clear()
    print("test_export_rejects_running OK")


def test_prefetch_tts():
    from ets100 import paper, tts

    class Q:
        def __init__(self, text, category, options=()):
            self.tts_text = text
            self.question_text = text
            self.category = category
            self.options = list(options)
            self.type_name = category

    questions = [Q("In the school library.", "read_sentence"), Q("B", "choose", ["A. x", "B. y"])]
    eng = engine.AutoCompleteEngine(tts_state(), "", use_tts=True)
    audio = eng.prefetch_tts(questions)
    if not tts.available():
        print("test_prefetch_tts SKIP")
        return
    assert 0 in audio and audio[0][:1] == b"\xff"
    assert 1 not in audio, "选择题不该合成音频"
    assert eng.tts_stats["skipped"] == 1
    print(f"test_prefetch_tts OK（生成 {eng.tts_stats['generated']}，回退 {eng.tts_stats['fallback']}）")


def tts_state():
    from ets100 import auth

    return auth.AuthState()


def main():
    test_index_and_state()
    test_multi_tasks_and_stop()
    test_export_endpoint()
    test_export_rejects_running()
    test_prefetch_tts()
    print("接口层自测通过")


if __name__ == "__main__":
    main()
