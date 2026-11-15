"""语音合成：把口语题的作答文本合成为真实英文 MP3。

官方客户端上传的是录音 MP3；原来的实现用 36 字节静音帧占位，能过格式检查但
没有声音。这里用 edge-tts 合成真人音色的 MP3 顶上去，失败时退回静音占位，
保证提交链路不因为合成失败而中断。

不落盘、不持久化：音频只在内存里存在一次，上传完即丢（本项目只缓存试卷）。
"""

from __future__ import annotations

import asyncio
import re
import threading

VOICE = "en-US-AriaNeural"
RATE = "-4%"
MAX_CHARS = 600
SYNTH_TIMEOUT = 25.0
FAILURE_LIMIT = 3

_cache: dict[str, bytes] = {}
_lock = threading.Lock()
_failures = 0
_disabled_reason = ""


def normalize(text: str) -> str:
    """清洗成适合朗读的纯文本：去标签、压空白、截断到整句。"""
    value = re.sub(r"<[^>]+>", " ", str(text or ""))
    value = value.replace("\u200b", " ").replace("&nbsp;", " ")
    value = re.sub(r"\s+", " ", value).strip()
    if len(value) > MAX_CHARS:
        cut = value[:MAX_CHARS]
        boundary = max(cut.rfind(". "), cut.rfind("? "), cut.rfind("! "), cut.rfind("; "))
        value = cut[: boundary + 1] if boundary > MAX_CHARS // 2 else cut
    return value


async def _stream(text: str) -> bytes:
    import edge_tts

    buffer = bytearray()
    communicate = edge_tts.Communicate(text, VOICE, rate=RATE)
    async for chunk in communicate.stream():
        if chunk.get("type") == "audio":
            buffer += chunk["data"]
    return bytes(buffer)


def _synth(text: str) -> bytes:
    return asyncio.run(asyncio.wait_for(_stream(text), SYNTH_TIMEOUT))


def available() -> bool:
    """edge-tts 是否可用（只探测导入，不做网络请求）。"""
    try:
        import edge_tts  # noqa: F401
    except Exception:
        return False
    return True


def synthesize(text: str) -> bytes | None:
    """合成一段文本，返回 MP3 字节；不可用时返回 None（调用方回退静音占位）。"""
    global _failures, _disabled_reason

    plain = normalize(text)
    if not plain:
        return None
    with _lock:
        cached = _cache.get(plain)
        if cached:
            return cached
        if _disabled_reason:
            return None

    try:
        audio = _synth(plain)
    except Exception as exc:  # noqa: BLE001 - 任何失败都退回静音
        with _lock:
            _failures += 1
            if _failures >= FAILURE_LIMIT:
                _disabled_reason = f"合成连续失败 {_failures} 次：{exc}"
        return None

    if len(audio) < 256:
        with _lock:
            _failures += 1
            if _failures >= FAILURE_LIMIT:
                _disabled_reason = "合成结果为空或过短"
        return None

    with _lock:
        _failures = 0
        _cache[plain] = audio
    return audio


def reset() -> None:
    """清空本进程内的合成状态（新一轮任务重新尝试）。"""
    global _failures, _disabled_reason
    with _lock:
        _cache.clear()
        _failures = 0
        _disabled_reason = ""


def disabled_reason() -> str:
    with _lock:
        return _disabled_reason
