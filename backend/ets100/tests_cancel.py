"""终止语义的集成验证：下载中途取消、逐题循环取消、取消后不写总分。

python -m ets100.tests_cancel
"""

from __future__ import annotations

import os
import tempfile
import threading
import time

from . import auth, client, engine


def _fake_engine(cancel=None):
    state = auth.AuthState(token="t", parent_account_id="1", phone="p", password="w")
    return engine.AutoCompleteEngine(state, "", work_dir=tempfile.mkdtemp(prefix="ets100_c_"), cancel=cancel)


def test_download_cancel_midway():
    """cancel 在分块之间生效：不等人把整包下完。"""
    cancel = threading.Event()
    seen = {"chunks": 0}

    class FakeResponse:
        status_code = 200

        def iter_content(self, chunk_size=65536):
            for _ in range(20):
                seen["chunks"] += 1
                if seen["chunks"] == 3:
                    cancel.set()
                time.sleep(0.05)
                yield b"x" * chunk_size

        def close(self):
            pass

    original_session = client._session

    class FakeSession:
        def get(self, *args, **kwargs):
            assert kwargs.get("stream") is True, "可取消下载必须流式读取"
            return FakeResponse()

    client._session = FakeSession()
    try:
        started = time.time()
        try:
            client.download("https://cdn.subject.ets100.com/x.zip", cancel=cancel)
        except client.Ets100Error as exc:
            assert "终止" in str(exc), exc
        else:
            raise AssertionError("取消后必须中断下载")
        elapsed = time.time() - started
        assert seen["chunks"] == 3, seen
        assert elapsed < 1.5, f"应当在第 3 块就停，实际 {elapsed:.2f}s"
    finally:
        client._session = original_session
    print(f"test_download_cancel_midway OK（第 {seen['chunks']} 块中断）")


def test_run_cancelled_before_network():
    """任务启动前就取消：不发起任何请求。"""
    cancel = threading.Event()
    cancel.set()
    eng = _fake_engine(cancel)
    try:
        eng.run({"id": "1", "name": "x"})
    except engine.TaskCancelled as exc:
        assert "启动前" in str(exc), exc
    else:
        raise AssertionError("已取消的引擎不得进入下载")
    print("test_run_cancelled_before_network OK")


def test_cancel_payload_reports_progress():
    """逐题阶段取消要带上已同步题数，供前端说明官方残留。"""
    cancel = threading.Event()
    eng = _fake_engine(cancel)
    cancel.set()
    try:
        eng.check_cancel("第 3 题提交前", {"synced": 2, "total": 10})
    except engine.TaskCancelled as exc:
        assert exc.payload == {"synced": 2, "total": 10}
        assert "第 3 题" in str(exc)
    print("test_cancel_payload_reports_progress OK")


def test_tts_stage_cancel():
    """合成阶段取消：立刻抛 TaskCancelled，不等全部合成完。"""
    from . import tts

    if not tts.available():
        print("test_tts_stage_cancel SKIP")
        return

    class Q:
        def __init__(self, text):
            self.tts_text = text
            self.question_text = text
            self.category = "read_sentence"
            self.type_name = "朗读"
            self.options = []

    cancel = threading.Event()
    eng = _fake_engine(cancel)
    questions = [Q(f"Sentence number {index} is ready.") for index in range(8)]
    threading.Timer(0.6, cancel.set).start()
    started = time.time()
    try:
        eng.prefetch_tts(questions)
    except engine.TaskCancelled as exc:
        assert "语音合成" in str(exc), exc
    else:
        raise AssertionError("取消后必须中断合成")
    print(f"test_tts_stage_cancel OK（{time.time() - started:.2f}s 内中断）")


def main():
    test_download_cancel_midway()
    test_run_cancelled_before_network()
    test_cancel_payload_reports_progress()
    test_tts_stage_cancel()
    print("终止语义自测通过")


if __name__ == "__main__":
    main()
