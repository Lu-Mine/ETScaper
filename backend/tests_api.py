"""接口层自测：多任务并行、终止、导出（不触网）。

python -m ets100.tests_api
"""

from __future__ import annotations

import io
import os
import shutil
import tempfile
import threading
import time
import zipfile

# 解析结果现在是进程级的全局缓存：测试必须用自己的目录，
# 否则会污染生产索引，用例之间也会互相影响。
os.environ.setdefault(
    "ETSCAPER_PARSED_DIR", tempfile.mkdtemp(prefix="etscaper-test-parsed-")
)

from fastapi.testclient import TestClient

import app as app_module
from ets100 import engine


def _client() -> TestClient:
    return TestClient(app_module.app)


def _reset_parsed_store() -> None:
    """清空全局解析缓存（内存索引 + 磁盘 blob），让每个用例从干净状态开始。"""
    store = app_module._parsed_store
    with store._lock:
        store._index.clear()
        store._mem.clear()
        store._known = None
    shutil.rmtree(store._root, ignore_errors=True)


def test_index_and_state():
    client = _client()
    page = client.get("/")
    assert page.status_code == 200
    assert "ETScaper" in page.text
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


def test_session_isolation_and_single_task_mutex():
    import os
    import threading
    from unittest import mock
    from fastapi.testclient import TestClient
    from ets100 import auth

    sids = ["test-sess-a", "test-sess-b", "test-sess-c"]
    release = threading.Event()
    started = threading.Event()
    c_a = TestClient(app_module.app)
    c_b = TestClient(app_module.app)
    c_c = TestClient(app_module.app)

    def fake_run_parse(task_id, sess, homework, cancel):
        started.set()
        release.wait(timeout=5)
        app_module._finish(task_id, "stopped" if cancel.is_set() else "done", label="结束")

    def fake_run_auto(task_id, sess, homework, ratio, use_tts, cancel):
        release.wait(timeout=5)
        app_module._finish(task_id, "stopped" if cancel.is_set() else "done", label="结束")

    with mock.patch.object(app_module, "_run_parse", fake_run_parse), mock.patch.object(
        app_module, "_run_auto", fake_run_auto
    ):
        try:
            sess_a = app_module._get_or_create_session("test-sess-a")
            sess_a.state = auth.AuthState(
                phone="1880000002",
                token="tok-a",
                parent_account_id="parent-a",
                selected_ecard_id="ecard-a",
                accounts=[{"id": "ecard-a", "parent_id": "parent-a", "real_name": "同学A"}],
            )
            sess_a.homework_cache["hw-a1"] = {"id": "hw-a1", "name": "作业A"}

            sess_b = app_module._get_or_create_session("test-sess-b")
            sess_b.state = auth.AuthState(
                phone="1880000003",
                token="tok-b",
                parent_account_id="parent-b",
                selected_ecard_id="ecard-b",
                accounts=[{"id": "ecard-b", "parent_id": "parent-b", "real_name": "同学B"}],
            )
            sess_b.homework_cache["hw-b1"] = {"id": "hw-b1", "name": "作业B"}

            sess_c = app_module._get_or_create_session("test-sess-c")
            sess_c.state = auth.AuthState(
                phone="1880000002",
                token="tok-a2",
                parent_account_id="parent-a",
                selected_ecard_id="ecard-a",
                accounts=[{"id": "ecard-a", "parent_id": "parent-a", "real_name": "同学A"}],
            )
            sess_c.homework_cache["hw-a2"] = {"id": "hw-a2", "name": "作业A2"}

            state_a = c_a.get("/api/state", headers={"X-Session-Id": "test-sess-a"})
            state_b = c_b.get("/api/state", headers={"X-Session-Id": "test-sess-b"})
            assert state_a.status_code == 200 and state_b.status_code == 200
            assert state_a.json()["phone"] == "1880000002"
            assert state_b.json()["phone"] == "1880000003"
            assert "ets_sid=test-sess-a" in state_a.headers.get("set-cookie", "")

            r_parse_a = c_a.post(
                "/api/parse",
                json={"homework_id": "hw-a1"},
                headers={"X-Session-Id": "test-sess-a"},
            )
            assert r_parse_a.status_code == 200, r_parse_a.text
            assert started.wait(timeout=2)

            # 同浏览器会话不能并行第二个任务
            r_auto_a = c_a.post(
                "/api/auto",
                json={"homework_id": "hw-a1", "ratio": 0.95, "tts": False},
                headers={"X-Session-Id": "test-sess-a"},
            )
            assert r_auto_a.status_code == 409
            assert r_auto_a.json()["code"] == "TASK_BUSY"

            # 有在跑任务时不能切学生账号，且首次携带 X-Session-Id 的 409 响应也保留 Set-Cookie
            r_sel = TestClient(app_module.app).post(
                "/api/select-account",
                json={"ecard_id": "ecard-a"},
                headers={"X-Session-Id": "test-sess-a"},
            )
            assert r_sel.status_code == 409
            assert r_sel.json()["code"] == "TASK_BUSY"
            assert "ets_sid=test-sess-a" in r_sel.headers.get("set-cookie", "")

            # 不同用户的另一浏览器会话可并发运行
            r_parse_b = c_b.post(
                "/api/parse",
                json={"homework_id": "hw-b1"},
                headers={"X-Session-Id": "test-sess-b"},
            )
            assert r_parse_b.status_code == 200, r_parse_b.text

            # 另一个会话登录同一 ETS 账号也要被互斥锁拦截
            r_parse_c = c_c.post(
                "/api/parse",
                json={"homework_id": "hw-a2"},
                headers={"X-Session-Id": "test-sess-c"},
            )
            assert r_parse_c.status_code == 409
            assert r_parse_c.json()["code"] == "TASK_BUSY"

            # 任务视图按会话隔离
            tasks_a = c_a.get("/api/tasks", headers={"X-Session-Id": "test-sess-a"}).json()
            tasks_b = c_b.get("/api/tasks", headers={"X-Session-Id": "test-sess-b"}).json()
            assert [t["homework_id"] for t in tasks_a["tasks"]] == ["hw-a1"]
            assert [t["homework_id"] for t in tasks_b["tasks"]] == ["hw-b1"]
            print("test_session_isolation_and_single_task_mutex OK")
        finally:
            release.set()
            for sid, cl in (("test-sess-a", c_a), ("test-sess-b", c_b), ("test-sess-c", c_c)):
                cl.post("/api/stop", headers={"X-Session-Id": sid})
                sess = app_module._sessions.pop(sid, None)
                if sess and os.path.exists(sess.state_path):
                    os.remove(sess.state_path)
            with app_module._lock:
                for tid in [
                    tid
                    for tid, task in list(app_module.task_store.items())
                    if task.get("session_id") in sids
                ]:
                    app_module.task_store.pop(tid, None)


def test_homework_cache_and_anti_kick_relogin():
    import os
    from unittest import mock
    from fastapi.testclient import TestClient
    from ets100 import auth, client as ets_client

    c = TestClient(app_module.app)
    sid = "test-sess-cache"
    sess = app_module._get_or_create_session(sid)
    sess.state = auth.AuthState(
        phone="1880000004",
        password="secret",
        token="expired-token",
        parent_account_id="parent-cache",
        selected_ecard_id="ecard-cache",
        accounts=[{"id": "ecard-cache", "parent_id": "parent-cache", "real_name": "缓存同学"}],
    )
    sess.homework_lists["1"] = [{"id": "hw-c1", "name": "缓存作业"}]
    sess.homework_synced_at["1"] = 123456.0
    # 解析结果存在全局内容缓存里，session 只记录「我见过这张卷」的指纹
    cached_hw = {"id": "hw-c1", "name": "缓存作业", "contents": [{"url": "hw-c1.zip"}]}
    app_module._parsed_store.put(
        cached_hw, {"total_score": 30, "question_count": 2, "questions": []}
    )
    app_module._remember_parsed(sess, cached_hw)
    sess.last_auto_cache["hw-c1"] = {"score": 28.5, "max_score": 30, "score_rate": 0.95}

    try:
        r_state = c.get("/api/state", headers={"X-Session-Id": sid})
        assert r_state.status_code == 200
        body = r_state.json()
        assert body["cached_homeworks"]["1"][0]["id"] == "hw-c1"
        assert body["synced_at"]["1"] == 123456.0
        assert body["parsed_ids"] == ["hw-c1"]
        assert body["auto_ids"] == ["hw-c1"]

        r_cache = c.get(
            "/api/homework-cache?homework_id=hw-c1",
            headers={"X-Session-Id": sid},
        )
        assert r_cache.status_code == 200
        cache_body = r_cache.json()
        assert cache_body["parsed"]["total_score"] == 30
        assert cache_body["auto_result"]["score"] == 28.5

        with mock.patch.object(
            auth, "get_homework_list", side_effect=ets_client.TokenExpired("token expired")
        ), mock.patch.object(
            auth,
            "login_with_fallback",
            side_effect=AssertionError("未确认前不应静默顶号重连"),
        ):
            r_hw = TestClient(app_module.app).get(
                "/api/homeworks?status=1", headers={"X-Session-Id": sid}
            )
            assert r_hw.status_code == 401, r_hw.text
            err = r_hw.json()
            assert err["code"] == "TOKEN_EXPIRED"
            assert err["need_relogin_confirm"] is True
            assert f"ets_sid={sid}" in r_hw.headers.get("set-cookie", "")
        print("test_homework_cache_and_anti_kick_relogin OK")
    finally:
        app_module._sessions.pop(sid, None)
        if os.path.exists(sess.state_path):
            os.remove(sess.state_path)


def test_sync_prefetch_latest_unparsed():
    import os
    from types import SimpleNamespace
    from unittest import mock
    from fastapi.testclient import TestClient
    from ets100 import auth, client as ets_client, engine

    c = TestClient(app_module.app)
    sid = "test-sess-sync"
    sess = app_module._get_or_create_session(sid)
    sess.state = auth.AuthState(
        phone="1880000005",
        password="secret",
        token="tok-sync",
        parent_account_id="parent-sync",
        selected_ecard_id="ecard-sync",
        accounts=[{"id": "ecard-sync", "parent_id": "parent-sync", "real_name": "同步同学"}],
    )

    # 3 份当前作业 + 4 份历史作业，按 end_time 最新排序，跨当前与历史取前 5 张
    cur_list = [
        {"id": "101", "name": "当前1", "end_time": "2026-11-18 23:59", "engine_area": "shanghai", "total_point": 35.0, "contents": []},
        {"id": "102", "name": "当前2", "end_time": "2026-11-16 23:59", "engine_area": "shanghai", "total_point": 35.0, "contents": []},
        {"id": "103", "name": "当前3-老", "end_time": "2026-11-01 23:59", "engine_area": "shanghai", "total_point": 35.0, "contents": []},
    ]
    his_list = [
        {"id": "201", "name": "历史1-最新", "end_time": "2026-11-19 12:00", "engine_area": "shanghai", "total_point": 35.0, "contents": []},
        {"id": "202", "name": "历史2", "end_time": "2026-11-17 12:00", "engine_area": "shanghai", "total_point": 35.0, "contents": []},
        {"id": "203", "name": "历史3", "end_time": "2026-11-15 12:00", "engine_area": "shanghai", "total_point": 35.0, "contents": []},
        {"id": "204", "name": "历史4-更早", "end_time": "2026-11-10 12:00", "engine_area": "shanghai", "total_point": 35.0, "contents": []},
    ]
    # 时间倒序第一张是 201(11-19)；把 201 标记为已提交成绩，目标应落到 101
    sess.last_auto_cache["201"] = {"score": 35.0, "total": 1}

    parsed_calls: list[str] = []
    call_lock = threading.Lock()

    def fake_get_homework_list(token, parent_id, status=auth.STATUS_CURRENT):
        return {
            "base_url": "https://cdn.example.com",
            "homeworks": [dict(item) for item in (cur_list if status == auth.STATUS_CURRENT else his_list)],
        }

    def fake_download_paper(self, homework):
        with call_lock:
            parsed_calls.append(homework["id"])
        self.diagnostics = {"summary": "题量与官方模板一致", "engine_area": "shanghai", "sections": [], "unparsed_packages": []}
        return SimpleNamespace(region="shanghai", total_score=35.0, questions=[])

    try:
        # 1) Token 过期且未确认时返回 401
        with mock.patch.object(
            auth, "get_homework_list", side_effect=ets_client.TokenExpired("expired")
        ), mock.patch.object(
            auth, "login_with_fallback", side_effect=AssertionError("未确认前不应静默顶号")
        ):
            r_exp = c.post("/api/sync", json={"allow_relogin": False}, headers={"X-Session-Id": sid})
            assert r_exp.status_code == 401 and r_exp.json()["code"] == "TOKEN_EXPIRED"

        # 2) 正常同步并并发检索近 5 张试卷
        with mock.patch.object(auth, "get_homework_list", side_effect=fake_get_homework_list), mock.patch.object(
            engine.AutoCompleteEngine, "download_paper", fake_download_paper
        ):
            r_sync = c.post("/api/sync", json={"allow_relogin": False, "prefetch_recent": 5}, headers={"X-Session-Id": sid})
            assert r_sync.status_code == 200, r_sync.text
            body = r_sync.json()
            assert body["recent_ids"] == ["101"], body
            assert body["already_parsed_ids"] == []
            assert body["prefetch_task_id"]

            # 等待后台并发任务结束
            deadline = time.time() + 5
            while time.time() < deadline:
                tasks_res = c.get("/api/tasks", headers={"X-Session-Id": sid}).json()
                t = next((item for item in tasks_res["tasks"] if item["id"] == body["prefetch_task_id"]), None)
                if t and t["state"] == "done":
                    assert set(t["completed_ids"]) == {"101"}
                    assert "101" in tasks_res["parsed_ids"]
                    break
                time.sleep(0.05)
            else:
                raise AssertionError("并发检索任务未在超时时间内完成")

            assert set(parsed_calls) == {"101"}
            assert "103" not in sess.parsed_cache and "204" not in sess.parsed_cache
        print("test_sync_prefetch_latest_unparsed OK")
    finally:
        app_module._sessions.pop(sid, None)
        if os.path.exists(sess.state_path):
            os.remove(sess.state_path)
        with app_module._lock:
            for tid in [
                tid
                for tid, task in list(app_module.task_store.items())
                if task.get("session_id") == sid
            ]:
                app_module.task_store.pop(tid, None)


def test_honest_progress_parse_and_lanes():
    """验证单卷解析 detail 与并发 5 条线路 lanes 真实进度上报。"""
    import os
    from types import SimpleNamespace
    from unittest import mock
    from ets100 import auth, client as ets_client

    # 1) 验证 client.download 分块进度回调
    chunks_data = [b"a" * 32768, b"b" * 16384]

    class FakeResp:
        status_code = 200
        headers = {"Content-Length": str(32768 + 16384)}

        def iter_content(self, chunk_size=32768):
            for ch in chunks_data:
                yield ch

        def close(self):
            pass

    dl_events: list[tuple[int, int]] = []
    with mock.patch.object(ets_client._http_session(), "get", return_value=FakeResp()):
        raw = ets_client.download(
            "https://cdn.example.com/pkg.zip",
            on_progress=lambda d, t: dl_events.append((d, t)),
        )
    assert len(raw) == 49152
    assert dl_events[0] == (0, 49152)
    assert dl_events[-1] == (49152, 49152)

    # 2) 验证单卷解析 detail 与 lanes（预解析现在只跑最新一张）
    c = _client()
    sid = "sess_progress_test_01"
    sess = app_module._get_or_create_session(sid)
    sess.state = auth.AuthState(
        phone="1880000007",
        password="secret",
        token="tok-prog",
        parent_account_id="parent-prog",
        selected_ecard_id="ecard-prog",
        accounts=[{"id": "ecard-prog", "parent_id": "parent-prog", "real_name": "进度同学"}],
    )

    hw_list = [
        {"id": str(500 + i), "name": f"测试试卷{i + 1}", "end_time": f"2026-11-{19 - i:02d} 23:59", "engine_area": "shanghai", "total_point": 35.0, "contents": [{"url": f"/p{i}.zip"}]}
        for i in range(5)
    ]

    def fake_get_homework_list(token, parent_id, status=auth.STATUS_CURRENT):
        return {
            "base_url": "https://cdn.example.com",
            "homeworks": [dict(item) for item in (hw_list if status == auth.STATUS_CURRENT else [])],
        }

    gate = threading.Event()
    paper_calls: list[str] = []

    def fake_download_paper(self, homework, on_progress=None):
        paper_calls.append(str(homework.get("id")))
        if on_progress:
            on_progress(
                {
                    "phase": "downloading",
                    "progress": 42,
                    "pkg_index": 1,
                    "pkg_total": 2,
                    "bytes_done": 512000,
                    "bytes_total": 1024000,
                    "total_bytes_done": 512000,
                    "speed_bps": 256000,
                    "label": "正在下载资源包 1/2 (500.0 KB / 1000.0 KB)",
                }
            )
        gate.wait(timeout=2)
        self.diagnostics = {"summary": "ok", "engine_area": "shanghai", "sections": [], "unparsed_packages": []}
        return SimpleNamespace(region="shanghai", total_score=35.0, questions=[])

    try:
        with mock.patch.object(auth, "get_homework_list", side_effect=fake_get_homework_list), mock.patch.object(
            engine.AutoCompleteEngine, "download_paper", fake_download_paper
        ):
            r_sync = c.post("/api/sync", json={"allow_relogin": False, "prefetch_recent": 5}, headers={"X-Session-Id": sid})
            assert r_sync.status_code == 200
            prefetch_id = r_sync.json()["prefetch_task_id"]
            assert prefetch_id

            # 预解析只跑最新一张未提交的卷，因此只有 1 条线路
            deadline = time.time() + 2
            seen_lanes = None
            while time.time() < deadline:
                t = c.get(f"/api/task?task_id={prefetch_id}", headers={"X-Session-Id": sid}).json()
                lanes = t.get("lanes") or []
                if len(lanes) == 1 and all(l.get("progress") == 42 for l in lanes):
                    seen_lanes = lanes
                    assert t["progress"] == 42, t
                    break
                time.sleep(0.02)
            assert seen_lanes is not None, "未观测到单张试卷的中间进度"
            gate.set()

            deadline = time.time() + 3
            while time.time() < deadline:
                t = c.get(f"/api/task?task_id={prefetch_id}", headers={"X-Session-Id": sid}).json()
                if t["state"] == "done":
                    assert t["progress"] == 100
                    assert all(l["state"] == "done" and l["progress"] == 100 for l in t["lanes"])
                    break
                time.sleep(0.02)
            else:
                raise AssertionError("prefetch 未完成")

            assert paper_calls == ["500"], paper_calls

            # 「500」在预解析阶段已写进全局解析缓存：再点解析应直接命中，不再下载
            r_hit = c.post("/api/parse", json={"homework_id": "500"}, headers={"X-Session-Id": sid})
            assert r_hit.status_code == 200
            hit_id = r_hit.json()["task_id"]
            deadline = time.time() + 3
            while time.time() < deadline:
                t = c.get(f"/api/task?task_id={hit_id}", headers={"X-Session-Id": sid}).json()
                if t["state"] == "done":
                    break
                time.sleep(0.02)
            else:
                raise AssertionError("命中缓存的解析任务未完成")
            assert paper_calls == ["500"], "命中缓存时不应再次下载：%s" % paper_calls

            # 单卷解析 detail 验证（换一张没解析过的卷）
            gate.clear()
            r_parse = c.post("/api/parse", json={"homework_id": "501"}, headers={"X-Session-Id": sid})
            assert r_parse.status_code == 200
            parse_id = r_parse.json()["task_id"]

            deadline = time.time() + 2
            seen_detail = None
            while time.time() < deadline:
                t = c.get(f"/api/task?task_id={parse_id}", headers={"X-Session-Id": sid}).json()
                if (t.get("detail") or {}).get("phase") == "downloading":
                    seen_detail = t["detail"]
                    assert t["progress"] == 42
                    assert seen_detail["pkg_index"] == 1 and seen_detail["pkg_total"] == 2
                    assert seen_detail["bytes_done"] == 512000
                    break
                time.sleep(0.02)
            assert seen_detail is not None, "未观测到单卷解析 detail"
            gate.set()

            deadline = time.time() + 3
            while time.time() < deadline:
                t = c.get(f"/api/task?task_id={parse_id}", headers={"X-Session-Id": sid}).json()
                if t["state"] == "done":
                    break
                time.sleep(0.02)
        print("test_honest_progress_parse_and_lanes OK")
    finally:
        gate.set()
        app_module._sessions.pop(sid, None)
        if os.path.exists(sess.state_path):
            os.remove(sess.state_path)
        with app_module._lock:
            for tid in [
                tid
                for tid, task in list(app_module.task_store.items())
                if task.get("session_id") == sid
            ]:
                app_module.task_store.pop(tid, None)


def test_site_password_and_no_persistence():
    import os
    from unittest import mock
    from fastapi.testclient import TestClient
    from ets100 import auth

    c = TestClient(app_module.app)
    sid = "test-sess-site-pw"
    session_file = os.path.join(app_module.SESSIONS_DIR, f"{sid}.json")
    try:
        # 1. 前端页面不得暴露网站密码，且禁用缓存并清除 ets_sid cookie
        page = c.get("/")
        assert page.status_code == 200
        assert "CHANGE_ME" not in page.text
        assert "no-store" in page.headers.get("cache-control", "")
        assert "localStorage" not in page.text
        assert "sessionStorage" not in page.text

        # 2. 缺少或错误的网站密码必须被拦截，且不得触碰上游登录
        with mock.patch.object(
            auth,
            "login_with_fallback",
            side_effect=AssertionError("网站密码校验失败前不应调用上游登录"),
        ):
            r_missing = c.post(
                "/api/login",
                json={"phone": "1880000002", "password": "pw", "site_password": ""},
                headers={"X-Session-Id": sid},
            )
            assert r_missing.status_code == 403

            r_wrong = c.post(
                "/api/login",
                json={"phone": "1880000002", "password": "pw", "site_password": "wrong"},
                headers={"X-Session-Id": sid},
            )
            assert r_wrong.status_code == 403

        # 3. 网站密码正确时才允许登录，且不得将凭据写入磁盘
        with mock.patch.object(
            auth, "login_with_fallback", return_value="tok-ok"
        ), mock.patch.object(
            auth,
            "get_ecard_selection",
            return_value={
                "parent_account_id": "parent-ok",
                "selected": {"id": "ecard-ok", "parent_id": "parent-ok", "real_name": "测试"},
                "accounts": [{"id": "ecard-ok", "parent_id": "parent-ok", "real_name": "测试"}],
            },
        ):
            r_ok = c.post(
                "/api/login",
                json={
                    "phone": "1880000002",
                    "password": "pw",
                    "site_password": app_module.SITE_PASSWORD,
                },
                headers={"X-Session-Id": sid},
            )
            assert r_ok.status_code == 200, r_ok.text
            assert not os.path.exists(session_file), "不得在磁盘持久化会话文件"

        # 4. 刷新页面（GET / 后重新 GET /api/state 不带旧 X-Session-Id）必须回到未登录态
        c.get("/")
        st_after_refresh = c.get("/api/state").json()
        assert st_after_refresh["logged_in"] is False

        # 5. 验证新自动完成配置页面与按钮提示已就位
        assert "btnOpenAutoPage" in page.text
        assert "autoPageView" in page.text
        assert "autoPageTtsCheck" in page.text
        assert "autoDurMin" in page.text
        assert "data-auto-score-mode" in page.text
        assert "自动完成配置" in page.text
        print("test_site_password_and_no_persistence OK")
    finally:
        app_module._sessions.pop(sid, None)
        if os.path.exists(session_file):
            os.remove(session_file)


def test_custom_auto_duration_and_section_scores():
    """验证自定义完成时长、按大题自定义得分（含粒度）以及解析响应里的 sections 元数据。"""
    from types import SimpleNamespace
    from unittest import mock
    from ets100 import auth, client as ets_client, paper

    c = _client()
    sid = "test-sess-custom-auto"
    sess = app_module._get_or_create_session(sid)
    sess.state = auth.AuthState(
        phone="1880000006",
        password="secret",
        token="tok-custom",
        parent_account_id="parent-custom",
        selected_ecard_id="ecard-custom",
        accounts=[{"id": "ecard-custom", "parent_id": "parent-custom", "real_name": "自定义同学"}],
    )
    hw = {"id": "hw-custom-1", "name": "自定义测试卷", "total_point": 12.0, "engine_area": "shanghai"}
    sess.homework_cache[hw["id"]] = hw

    questions = [
        paper.Question(
            order=0, section_order=0, section_caption="Section A", type_name="听短对话选答案",
            question_text="Q1", category="choose", point=1.5, options=["A. 1", "B. 2"],
            entity_id="e1", sub_order=0, choose="A", is_choose=True,
        ),
        paper.Question(
            order=1, section_order=0, section_caption="Section A", type_name="听短对话选答案",
            question_text="Q2", category="choose", point=1.5, options=["A. 1", "B. 2"],
            entity_id="e1", sub_order=1, choose="B", is_choose=True,
        ),
        paper.Question(
            order=2, section_order=0, section_caption="Section A", type_name="听短对话选答案",
            question_text="Q3", category="choose", point=1.5, options=["A. 1", "B. 2"],
            entity_id="e1", sub_order=2, choose="A", is_choose=True,
        ),
        paper.Question(
            order=3, section_order=0, section_caption="Section A", type_name="听短对话选答案",
            question_text="Q4", category="choose", point=1.5, options=["A. 1", "B. 2"],
            entity_id="e1", sub_order=3, choose="B", is_choose=True,
        ),
        paper.Question(
            order=4, section_order=1, section_caption="朗读短文", type_name="朗读短文",
            question_text="Hello world.", category="read_sentence", point=6.0, options=[],
            entity_id="e2", sub_order=0, tts_text="Hello world.", is_oral=True,
        ),
    ]
    fake_paper = paper.Paper(questions=questions, total_score=12.0, region="shanghai")

    eng_tmp = engine.AutoCompleteEngine(sess.state, "")
    eng_tmp.diagnostics = {"summary": "题量与官方模板一致", "sections": [], "unparsed_packages": []}
    parsed_payload = app_module._build_parsed_payload(eng_tmp, fake_paper)
    assert len(parsed_payload["sections"]) == 2
    assert parsed_payload["sections"][0]["granularity"] == 1.5
    assert parsed_payload["sections"][0]["valid_scores"] == [0.0, 1.5, 3.0, 4.5, 6.0]
    assert parsed_payload["sections"][1]["granularity"] == 0.125

    posted_calls: list[tuple[str, dict]] = []

    def fake_post(route, params, **kwargs):
        posted_calls.append((route, dict(params)))
        if route == "g/homework/checkstart":
            return {"resource_id": "58"}
        if route == "m/homework/info":
            return {"total_point": 12.0, "score": [], "use_time": params.get("use_time", 420), "point": 9.75}
        if route == "m/file/pre-upload":
            return {"id": "f1"}
        if route == "system/oss-config":
            return {"host": "https://oss.example.com", "dir": "d/", "accessid": "a", "policy": "p", "signature": "s", "callback": ""}
        return {}

    try:
        with mock.patch.object(
            engine.AutoCompleteEngine, "download_paper", return_value=fake_paper
        ), mock.patch.object(
            ets_client, "post", side_effect=fake_post
        ), mock.patch.object(
            ets_client, "oss_upload_form", return_value="https://oss.example.com/d/f1"
        ), mock.patch.object(
            engine.AutoCompleteEngine, "probe_official_res", return_value=None
        ):
            r_auto = c.post(
                "/api/auto",
                json={
                    "homework_id": hw["id"],
                    "ratio": 0.95,
                    "tts": False,
                    "use_time": 420,
                    "score_mode": "sections",
                    "section_scores": [
                        {"index": 0, "name": "Section A", "target_score": 4.5, "max_score": 6.0, "question_indices": [0, 1, 2, 3]},
                        {"index": 1, "name": "朗读短文", "target_score": 5.25, "max_score": 6.0, "question_indices": [4]},
                    ],
                },
                headers={"X-Session-Id": sid},
            )
            assert r_auto.status_code == 200, r_auto.text
            task_id = r_auto.json()["task_id"]

            deadline = time.time() + 5
            done_task = None
            while time.time() < deadline:
                t = c.get(f"/api/task?task_id={task_id}", headers={"X-Session-Id": sid}).json()
                if t["state"] in ("done", "error", "stopped"):
                    done_task = t
                    break
                time.sleep(0.02)
            assert done_task and done_task["state"] == "done", done_task
            res = done_task["result"]
            assert res["reported_use_time"] == 420
            assert res["use_time"] == 420
            assert res["score_mode"] == "sections"
            assert abs(res["score"] - 9.75) <= 0.02, res
            assert len(res["section_results"]) == 2
            assert res["section_results"][0]["awarded_score"] == 4.5
            assert abs(res["section_results"][1]["awarded_score"] - 5.25) <= 0.02

            sync_times = [p["use_time"] for r, p in posted_calls if r == "m/audio/sync-v2"]
            assert len(sync_times) == 5
            assert sync_times == sorted(sync_times) and sync_times[-1] == 420
            set_times = [p["use_time"] for r, p in posted_calls if r == "m/homework/set-use-time"]
            assert set_times == [420]
            rep_times = [p["homework_use_time"] for r, p in posted_calls if r == "g/homework/report-score"]
            assert rep_times == [420]
            print("test_custom_auto_duration_and_section_scores OK")
    finally:
        app_module._sessions.pop(sid, None)
        with app_module._lock:
            for tid in [
                tid
                for tid, task in list(app_module.task_store.items())
                if task.get("session_id") == sid
            ]:
                app_module.task_store.pop(tid, None)


def test_sync_dialog_options_and_sync_only():
    from unittest import mock
    from fastapi.testclient import TestClient
    from ets100 import auth

    c = TestClient(app_module.app)
    sid = "test-sync-only-sess"
    sess = app_module._get_or_create_session(sid)
    sess.state = auth.AuthState(
        phone="1880000007",
        token="tok-sync-only",
        parent_account_id="parent-99",
        selected_ecard_id="ecard-99",
        accounts=[{"id": "ecard-99", "parent_id": "parent-99", "real_name": "测试仅同步"}],
    )

    # 1. 验证 index.html 中按钮元素与顺序：取消、仅同步、立即检索
    page = c.get("/")
    assert page.status_code == 200
    foot_html = page.text
    idx_cancel = foot_html.find('id="dlgCancel"')
    idx_secondary = foot_html.find('id="dlgSecondary"')
    idx_confirm = foot_html.find('id="dlgConfirm"')
    assert idx_cancel != -1 and idx_secondary != -1 and idx_confirm != -1
    assert idx_cancel < idx_secondary < idx_confirm, "弹窗底部按钮顺序必须为：取消、仅同步、立即检索"
    assert "仅同步" in page.text
    assert "立即检索" in page.text

    # 2. 验证向 /api/sync 发送 prefetch_recent=0 时只同步列表不拉起检索任务
    fake_list = [
        {"id": "1", "name": "作业1", "time": "2026-03-01 10:00:00", "status": "1"},
        {"id": "2", "name": "作业2", "time": "2026-03-01 11:00:00", "status": "2"},
    ]
    with mock.patch.object(auth, "get_homework_list", return_value={"base_url": "https://hw.example.com", "homeworks": fake_list}):
        r = c.post(
            "/api/sync",
            json={"allow_relogin": False, "prefetch_recent": 0},
            headers={"X-Session-Id": sid},
        )
        assert r.status_code == 200, r.text
        data = r.json()
        assert data["prefetch_task_id"] is None
        assert data["recent_ids"] == []
        assert len(data["homeworks_by_status"]["1"]) == 2
        assert len(data["homeworks_by_status"]["2"]) == 2
    print("test_sync_dialog_options_and_sync_only OK")


def test_oidc_one_time_gate_and_backchannel_logout():
    import json
    from unittest import mock
    from urllib.parse import parse_qs, urlparse
    from cryptography.hazmat.primitives.asymmetric import rsa
    from fastapi.testclient import TestClient
    import jwt as pyjwt
    from ets100 import auth

    private_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    public_jwk = json.loads(pyjwt.algorithms.RSAAlgorithm.to_jwk(private_key.public_key()))
    public_jwk["kid"] = "test-kid-1"
    public_jwk["use"] = "sig"
    public_jwk["alg"] = "RS256"

    issuer = "https://idp.example.com"
    client_id = "example-client"
    sid_tab1 = "oidc-tab-one-1234"
    sid_tab2 = "oidc-tab-two-5678"

    import tempfile
    env_patch = {
        "ETSCAPER_OIDC_ENABLED": "1",
        "ETSCAPER_OIDC_ISSUER": issuer,
        "ETSCAPER_OIDC_CLIENT_ID": client_id,
        "ETSCAPER_OIDC_CLIENT_SECRET": "{{SECRET_h6j7q41c}}",
        "ETSCAPER_OIDC_PROVIDER_NAME": "Example SSO",
        "ETSCAPER_PUBLIC_URL": "https://app.example.com",
        "ETSCAPER_BINDINGS_DIR": tempfile.mkdtemp(prefix="etscaper-test-bindings-"),
    }

    # Verify default OIDC disabled even when issuer/client_id are present
    with mock.patch.dict(
        os.environ,
        {
            "ETSCAPER_OIDC_ENABLED": "",
            "ETSCAPER_OIDC_ISSUER": issuer,
            "ETSCAPER_OIDC_CLIENT_ID": client_id,
        },
    ):
        assert app_module._oidc_enabled() is False

    with mock.patch.dict(os.environ, env_patch):
        app_module._oidc_pending_states.clear()
        app_module._oidc_inflight.clear()
        app_module._oidc_callback_cache.clear()
        app_module._oidc_tickets.clear()
        app_module._jwks_cache.update({"keys": [], "fetched_at": 0.0, "uri": ""})
        app_module._discovery_cache.update({"meta": None, "fetched_at": 0.0, "issuer": ""})

        c = TestClient(app_module.app)

        # 1. Fresh session is blocked by OIDC gate and renders button without auto-redirect
        st0 = c.get("/api/state", headers={"X-Session-Id": sid_tab1})
        assert st0.status_code == 200
        assert st0.json()["oidc_required"] is True
        assert st0.json()["oidc_authenticated"] is False
        assert st0.json()["oidc_provider_name"] == "Example SSO"
        assert "ets_sid" not in st0.cookies

        blocked_sync = c.post("/api/sync", json={}, headers={"X-Session-Id": sid_tab1})
        assert blocked_sync.status_code == 401

        # 2. Initiate OIDC PKCE login via discovery
        def fake_httpx_get_discovery(url, headers=None, timeout=None):
            if url == f"{issuer}/.well-known/openid-configuration":
                return FakeResp(
                    200,
                    {
                        "issuer": issuer,
                        "authorization_endpoint": f"{issuer}/oauth/authorize",
                        "token_endpoint": f"{issuer}/oauth/token",
                        "userinfo_endpoint": f"{issuer}/oauth/userinfo",
                        "jwks_uri": f"{issuer}/.well-known/jwks.json",
                    },
                )
            if url == f"{issuer}/.well-known/jwks.json":
                return FakeResp(200, {"keys": [public_jwk]})
            if url == f"{issuer}/oauth/userinfo":
                assert headers["Authorization"] == "Bearer at_mock_123"
                return FakeResp(
                    200,
                    {
                        "sub": "user_001",
                        "name": "Tester",
                        "username": "tester",
                        "email": "tester@example.com",
                        # 头像地址只在 UserInfo 端点下发（OIDC 标准声称按 scope 走 UserInfo，
                        # 不进 ID token），所以这里必须从 userinfo 取。
                        "picture": "https://id.xlumi.cn/api/avatars/u_0123456789abcdef",
                    },
                )
            raise AssertionError(f"Unexpected GET {url}")

        class FakeResp:
            def __init__(self, status_code: int, payload: dict):
                self.status_code = status_code
                self._payload = payload

            def json(self):
                return self._payload

            def raise_for_status(self):
                if self.status_code >= 400:
                    raise RuntimeError(f"HTTP {self.status_code}")

        with mock.patch.object(app_module.httpx, "get", side_effect=fake_httpx_get_discovery):
            login_redir = c.get("/api/oidc/login", follow_redirects=False)
            assert login_redir.status_code == 302
            auth_url = urlparse(login_redir.headers["location"])
            qs = parse_qs(auth_url.query)
            assert qs["client_id"] == [client_id]
            assert qs["code_challenge_method"] == ["S256"]
            state_val = qs["state"][0]

        now_sec = int(time.time())
        id_token = pyjwt.encode(
            {
                "iss": issuer,
                "aud": client_id,
                "sub": "user_001",
                "name": "Tester",
                "username": "tester",
                "email": "tester@example.com",
                "iat": now_sec,
                "exp": now_sec + 300,
            },
            private_key,
            algorithm="RS256",
            headers={"kid": "test-kid-1"},
        )

        def fake_httpx_post(url, data=None, headers=None, timeout=None):
            assert url == f"{issuer}/oauth/token"
            assert data["grant_type"] == "authorization_code"
            assert data["client_id"] == client_id
            assert data["client_secret"] == "{{SECRET_h6j7q41c}}"
            return FakeResp(200, {"id_token": id_token, "access_token": "at_mock_123"})

        with mock.patch.object(app_module.httpx, "post", side_effect=fake_httpx_post), mock.patch.object(
            app_module.httpx, "get", side_effect=fake_httpx_get_discovery
        ):
            cb = c.get(
                f"{app_module._OIDC_CALLBACK_PATH}?code=code_ok&state={state_val}",
                follow_redirects=False,
            )
            assert cb.status_code == 302
            assert "ets_sid" not in cb.cookies
            loc = cb.headers["location"]
            assert loc.startswith("/#oidc_ticket=")
            ticket = loc.split("oidc_ticket=", 1)[1]

            # Duplicate mobile prefetch/retry callback BEFORE ticket is claimed returns same ticket without re-exchanging code
            cb_dup = c.get(
                f"{app_module._OIDC_CALLBACK_PATH}?code=code_ok&state={state_val}",
                follow_redirects=False,
            )
            assert cb_dup.status_code == 302
            assert cb_dup.headers["location"] == f"/#oidc_ticket={ticket}"

            # Wrong code for same state must fail
            cb_bad = c.get(
                f"{app_module._OIDC_CALLBACK_PATH}?code=wrong_code&state={state_val}",
                follow_redirects=False,
            )
            assert cb_bad.status_code == 302
            assert cb_bad.headers["location"] == "/#oidc_error=invalid_or_expired_state"

            # 3. Claim ticket into Tab 1 in-memory session; replay or Tab 2 must fail
            claim = c.post(
                "/api/oidc/claim",
                json={"ticket": ticket},
                headers={"X-Session-Id": sid_tab1},
            )
            assert claim.status_code == 200
            assert claim.json()["oidc_user"]["username"] == "tester"
            # 头像地址随身份一起落进会话，前端据此渲染个人信息块；没传头像时是空串
            assert (
                claim.json()["oidc_user"]["picture"]
                == "https://id.xlumi.cn/api/avatars/u_0123456789abcdef"
            )

            # Callback replay AFTER ticket was claimed must fail
            cb_after_claim = c.get(
                f"{app_module._OIDC_CALLBACK_PATH}?code=code_ok&state={state_val}",
                follow_redirects=False,
            )
            assert cb_after_claim.status_code == 302
            assert cb_after_claim.headers["location"] == "/#oidc_error=invalid_or_expired_state"

            replay = c.post(
                "/api/oidc/claim",
                json={"ticket": ticket},
                headers={"X-Session-Id": sid_tab2},
            )
            assert replay.status_code == 401

            # Tab 2 (simulated refresh) remains unauthenticated (zero persistence!)
            st_tab2 = c.get("/api/state", headers={"X-Session-Id": sid_tab2}).json()
            assert st_tab2["oidc_authenticated"] is False

            # 4. ETS login succeeds WITHOUT site_password once OIDC is verified, and remembers encrypted binding
            with mock.patch.object(auth, "login_with_fallback", return_value="ets_tok"), mock.patch.object(
                auth,
                "get_ecard_selection",
                return_value={
                    "parent_account_id": "p1",
                    "selected": {"id": "e1", "parent_id": "p1"},
                    "accounts": [{"id": "e1", "parent_id": "p1"}],
                },
            ):
                ets_login = c.post(
                    "/api/login",
                    json={"phone": "18800000001", "password": "{{SECRET_04r100l6}}"},
                    headers={"X-Session-Id": sid_tab1},
                )
                assert ets_login.status_code == 200
                assert ets_login.json()["ets_bound"] is True

            # 4b. A subsequent OIDC login in a brand-new tab automatically restores the bound ETS account
            with mock.patch.object(app_module.httpx, "get", side_effect=fake_httpx_get_discovery):
                lr2 = c.get("/api/oidc/login", follow_redirects=False)
                st2 = parse_qs(urlparse(lr2.headers["location"]).query)["state"][0]
            cb2 = c.get(
                f"{app_module._OIDC_CALLBACK_PATH}?code=code_ok_2&state={st2}",
                follow_redirects=False,
            )
            ticket2 = cb2.headers["location"].split("oidc_ticket=", 1)[1]
            claim2 = c.post(
                "/api/oidc/claim",
                json={"ticket": ticket2},
                headers={"X-Session-Id": sid_tab2},
            )
            assert claim2.status_code == 200
            assert claim2.json()["ets_bound"] is True
            st2_state = c.get("/api/state", headers={"X-Session-Id": sid_tab2}).json()
            assert st2_state["logged_in"] is True
            assert st2_state["phone"] == "18800000001"

            # 4c. Unbinding removes persisted ETS binding
            unbind_res = c.post("/api/ets/unbind", headers={"X-Session-Id": sid_tab2})
            assert unbind_res.status_code == 200
            st2_after_unbind = c.get("/api/state", headers={"X-Session-Id": sid_tab2}).json()
            assert st2_after_unbind["oidc_authenticated"] is True
            assert st2_after_unbind["logged_in"] is False

            # 5. Back-Channel Logout revokes Tab 1 OIDC + ETS session immediately
            logout_jwt = pyjwt.encode(
                {
                    "iss": issuer,
                    "aud": client_id,
                    "sub": "user_001",
                    "events": {app_module.BACKCHANNEL_LOGOUT_EVENT_URI: {}},
                    "iat": now_sec,
                    "exp": now_sec + 120,
                    "jti": "jti-1",
                },
                private_key,
                algorithm="RS256",
                headers={"kid": "test-kid-1", "typ": "logout+jwt"},
            )
            bcl = c.post(
                "/api/auth/backchannel-logout",
                data={"logout_token": logout_jwt},
                headers={"Content-Type": "application/x-www-form-urlencoded"},
            )
            assert bcl.status_code == 200

            st_after = c.get("/api/state", headers={"X-Session-Id": sid_tab1}).json()
            assert st_after["oidc_authenticated"] is False
            assert st_after["logged_in"] is False

        app_module._sessions.pop(sid_tab1, None)
        app_module._sessions.pop(sid_tab2, None)
        shutil.rmtree(env_patch["ETSCAPER_BINDINGS_DIR"], ignore_errors=True)
    print("test_oidc_one_time_gate_and_backchannel_logout OK")


def test_default_ecard_highest_grade_and_manual_switch():
    """登录默认选最高年级学生卡；只有今天手动切过的卡才会被沿用。"""
    from unittest import mock
    from ets100 import auth, client as ets_client

    c = _client()
    sid = "test-sess-ecard"
    accounts_body = {
        "0": {"id": "ec-1", "parent_id": "p-1", "name": "上海高一", "grade": "高一",
              "status": "0", "mobile_status": "1", "out_of_date": "0", "class_id": "c1"},
        "1": {"id": "ec-2", "parent_id": "p-2", "name": "上海高三", "grade": "高三",
              "status": "0", "mobile_status": "1", "out_of_date": "0", "class_id": "c2"},
        "2": {"id": "ec-3", "parent_id": "p-3", "name": "上海高二", "grade": "高二",
              "status": "0", "mobile_status": "1", "out_of_date": "0", "class_id": "c3"},
    }

    def fake_post(route, params, **kwargs):
        assert route == "m/ecard/list", route
        return accounts_body

    def login():
        return c.post(
            "/api/login",
            json={
                "phone": "1880000007",
                "password": "pw",
                "site_password": app_module.SITE_PASSWORD,
            },
            headers={"X-Session-Id": sid},
        )

    try:
        with mock.patch.object(
            auth, "login_with_fallback", return_value="tok-ecard"
        ), mock.patch.object(ets_client, "post", side_effect=fake_post):
            assert login().json()["selected"]["id"] == "ec-2", "默认应选最高年级"
            sess = app_module._get_or_create_session(sid)
            assert sess.state.selected_ecard_id == "ec-2"
            assert sess.state.parent_account_id == "p-2"

            switched = c.post(
                "/api/select-account",
                json={"ecard_id": "ec-1"},
                headers={"X-Session-Id": sid},
            )
            assert switched.status_code == 200, switched.text
            assert sess.state.ecard_switch_id == "ec-1"
            assert auth.manual_switch_is_today(sess.state.ecard_switch_at)
            assert login().json()["selected"]["id"] == "ec-1", "今天手动切过的卡应沿用"

            sess.state.ecard_switch_at = time.time() - 86400
            assert login().json()["selected"]["id"] == "ec-2", "隔天应回到最高年级"

        assert auth.grade_rank("高三") == 12 and auth.grade_rank("初一") == 7
        assert auth.grade_rank("六年级") == 6 and auth.grade_rank("十一年级") == 11
        assert auth.grade_rank("Grade 9") == 9 and auth.grade_rank("") == -1
        print("test_default_ecard_highest_grade_and_manual_switch OK")
    finally:
        app_module._sessions.pop(sid, None)


def test_listening_strong_auto():
    """「听力做得好」：上海卷 80% 档只错一道 1.5 分听力题，总分仍落在目标比例上。"""
    from unittest import mock
    from ets100 import auth, client as ets_client, paper

    c = _client()
    sid = "test-sess-listening-strong"
    sess = app_module._get_or_create_session(sid)
    sess.state = auth.AuthState(
        phone="1880000008",
        password="secret",
        token="tok-listening",
        parent_account_id="parent-listening",
        selected_ecard_id="ecard-listening",
        accounts=[{"id": "ecard-listening", "parent_id": "parent-listening", "name": "听力同学"}],
    )
    hw = {"id": "hw-listening-1", "name": "上海听力测试卷", "total_point": 15.0, "engine_area": "shanghai"}
    sess.homework_cache[hw["id"]] = hw

    def choose_q(order, caption, point, entity):
        return paper.Question(
            order=order, section_order=0, section_caption=caption, type_name=caption,
            question_text=f"Q{order + 1}", category="choose", point=point,
            options=["A. 1", "B. 2"], entity_id=entity, sub_order=order,
            choose="A", is_choose=True,
        )

    questions = [choose_q(index, "Section A", 1.0, "e1") for index in range(4)]
    questions += [choose_q(index + 4, "Section B", 1.5, "e2") for index in range(4)]
    questions += [
        paper.Question(
            order=8 + index, section_order=2, section_caption="简述和回答", type_name="简述和回答",
            question_text="Describe it.", category="read_sentence", point=2.5, options=[],
            entity_id="e3", sub_order=index, tts_text="Describe it.", is_oral=True,
        )
        for index in range(2)
    ]
    fake_paper = paper.Paper(questions=questions, total_score=15.0, region="")

    posted_calls: list[tuple[str, dict]] = []

    def fake_post(route, params, **kwargs):
        posted_calls.append((route, dict(params)))
        if route == "g/homework/checkstart":
            return {"resource_id": "58"}
        if route == "m/homework/info":
            return {"total_point": 15.0, "score": [], "use_time": params.get("use_time", 0), "point": 12.0}
        if route == "m/file/pre-upload":
            return {"id": "f1"}
        if route == "system/oss-config":
            return {
                "host": "https://oss.example.com", "dir": "d/", "accessid": "a",
                "policy": "p", "signature": "s", "callback": "",
            }
        return {}

    try:
        with mock.patch.object(
            engine.AutoCompleteEngine, "download_paper", return_value=fake_paper
        ), mock.patch.object(
            ets_client, "post", side_effect=fake_post
        ), mock.patch.object(
            ets_client, "oss_upload_form", return_value="https://oss.example.com/d/f1"
        ), mock.patch.object(
            engine.AutoCompleteEngine, "probe_official_res", return_value=None
        ):
            resp = c.post(
                "/api/auto",
                json={
                    "homework_id": hw["id"],
                    "ratio": 0.8,
                    "tts": False,
                    "score_mode": "ratio",
                    "listening_strong": True,
                },
                headers={"X-Session-Id": sid},
            )
            assert resp.status_code == 200, resp.text
            task_id = resp.json()["task_id"]

            deadline = time.time() + 5
            done_task = None
            while time.time() < deadline:
                t = c.get(f"/api/task?task_id={task_id}", headers={"X-Session-Id": sid}).json()
                if t["state"] in ("done", "error", "stopped"):
                    done_task = t
                    break
                time.sleep(0.02)
            assert done_task and done_task["state"] == "done", done_task
            res = done_task["result"]
            assert res["listening"]["applied"] is True
            assert res["listening"]["loss_points"] == 1.5, res["listening"]
            sections = {item["name"]: item for item in res["section_results"]}
            assert sections["Section A"]["awarded_score"] == 4.0
            assert sections["Section B"]["awarded_score"] == 4.5
            assert abs(sections["简述和回答"]["awarded_score"] - 3.5) <= 0.02
            assert res["score"] == 12.0, res
            lost = [row for row in res["question_results"] if row["awarded_score"] == 0.0]
            assert len(lost) == 1 and lost[0]["max_score"] == 1.5, lost
            print("test_listening_strong_auto OK")
    finally:
        app_module._sessions.pop(sid, None)
        with app_module._lock:
            for tid in [
                tid
                for tid, task in list(app_module.task_store.items())
                if task.get("session_id") == sid
            ]:
                app_module.task_store.pop(tid, None)


def test_task_terminal_notify():
    """长任务终态上报：缺 token 静默跳过；done/error 各推一次，stopped 与后台预解析不推。"""
    import xlumi_notify

    captured: list[dict] = []
    keys = (
        "XLUMI_NOTIFY_TOKEN",
        "SOURCE_TOKEN_XLUMI_APPS",
        "ETSCAPER_NOTIFY_TASK_KINDS",
        "ETSCAPER_NOTIFY_ACCOUNTS",
    )
    saved = {key: os.environ.get(key) for key in keys}
    app_module.task_store.clear()
    xlumi_notify.dispatch_override = captured.append
    try:
        os.environ.pop("XLUMI_NOTIFY_TOKEN", None)
        os.environ.pop("SOURCE_TOKEN_XLUMI_APPS", None)
        os.environ["ETSCAPER_NOTIFY_TASK_KINDS"] = "auto,parse"
        os.environ.pop("ETSCAPER_NOTIFY_ACCOUNTS", None)

        # 默认 kind 白名单不含后台预解析
        os.environ.pop("ETSCAPER_NOTIFY_TASK_KINDS", None)
        assert xlumi_notify._task_kinds() == {"auto", "parse"}, xlumi_notify._task_kinds()
        os.environ["ETSCAPER_NOTIFY_TASK_KINDS"] = "auto,parse"

        # 1) 没配 token：完全静默，不出事件也不抛错
        silent = app_module._new_task(
            "auto", {"id": "9101", "name": "静默任务"}, account_key="acct-1"
        )
        app_module._finish(silent, "done", progress=100)
        assert captured == [], captured

        # 2) 配了 token：done → task.finished，meta 带 project_id / task_id / duration_seconds
        os.environ["XLUMI_NOTIFY_TOKEN"] = "test-token"
        done_id = app_module._new_task(
            "auto", {"id": "9102", "name": "自动完成 A"}, account_key="acct-1"
        )
        app_module.task_store[done_id]["started_at"] = time.time() - 95
        app_module._finish(done_id, "done", progress=100, label="提交完成")
        assert len(captured) == 1, captured
        event = captured[0]
        assert event["event_type"] == "task.finished", event
        assert set(event) <= xlumi_notify._ALLOWED_KEYS, event
        assert not (set(event) & xlumi_notify._FORBIDDEN_KEYS), event
        assert not (set(event.get("meta") or {}) & xlumi_notify._FORBIDDEN_KEYS), event
        assert event["meta"]["project_id"] == "etscaper"
        assert event["meta"]["task_id"] == done_id
        assert event["meta"]["duration_seconds"] >= 90, event["meta"]
        assert "自动完成 A" in event["summary"] and "\n" not in event["summary"]
        assert event["event_id"] == f"etscaper:task:{done_id}:done"

        # 3) 重复收尾不再投递
        app_module._finish(done_id, "done", progress=100)
        assert len(captured) == 1, captured

        # 4) error → task.failed，异常信息压成单行
        fail_id = app_module._new_task(
            "parse", {"id": "9103", "name": "解析 B"}, account_key="acct-1"
        )
        app_module._finish(fail_id, "error", error="boom\nline2")
        assert len(captured) == 2, captured
        assert captured[1]["event_type"] == "task.failed"
        assert captured[1]["severity"] == "error"
        assert "\n" not in captured[1]["summary"]

        # 5) 用户主动终止：不推
        stop_id = app_module._new_task(
            "auto", {"id": "9104", "name": "取消任务"}, account_key="acct-1"
        )
        app_module._finish(stop_id, "stopped", label="已终止")
        assert len(captured) == 2, captured

        # 6) 不在 kind 白名单的后台预解析：不推
        os.environ["ETSCAPER_NOTIFY_TASK_KINDS"] = "auto"
        pre_id = app_module._new_task(
            "prefetch", {"id": "9105", "name": "预解析"}, account_key="acct-1"
        )
        app_module._finish(pre_id, "done", progress=100)
        assert len(captured) == 2, captured

        # 7) 归属不明确（没有绑定 ETS 账号）：不推
        os.environ["ETSCAPER_NOTIFY_TASK_KINDS"] = "auto,parse,prefetch"
        anon_id = app_module._new_task("auto", {"id": "9106", "name": "匿名任务"})
        app_module._finish(anon_id, "done", progress=100)
        assert len(captured) == 2, captured

        # 8) 账号白名单生效：只推本人的
        os.environ["ETSCAPER_NOTIFY_ACCOUNTS"] = "acct-owner"
        other_id = app_module._new_task(
            "auto", {"id": "9107", "name": "别人的任务"}, account_key="acct-1"
        )
        app_module._finish(other_id, "done", progress=100)
        assert len(captured) == 2, captured
        owner_id = app_module._new_task(
            "auto", {"id": "9108", "name": "本人任务"}, account_key="acct-owner"
        )
        app_module._finish(owner_id, "done", progress=100)
        assert len(captured) == 3, captured
        assert captured[2]["meta"]["project_id"] == "etscaper"
        print("test_task_terminal_notify OK")
    finally:
        xlumi_notify.dispatch_override = None
        app_module.task_store.clear()
        for key, value in saved.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value


def main():
    cases = [
        test_index_and_state,
        test_multi_tasks_and_stop,
        test_export_endpoint,
        test_export_rejects_running,
        test_prefetch_tts,
        test_session_isolation_and_single_task_mutex,
        test_homework_cache_and_anti_kick_relogin,
        test_sync_prefetch_latest_unparsed,
        test_honest_progress_parse_and_lanes,
        test_site_password_and_no_persistence,
        test_custom_auto_duration_and_section_scores,
        test_sync_dialog_options_and_sync_only,
        test_oidc_one_time_gate_and_backchannel_logout,
        test_default_ecard_highest_grade_and_manual_switch,
        test_listening_strong_auto,
        test_task_terminal_notify,
    ]
    for case in cases:
        # 全局解析缓存跨用例存活，必须先清干净，否则「已解析/待解析」的判断会串
        _reset_parsed_store()
        case()
    print("接口层自测通过")


if __name__ == "__main__":
    main()
