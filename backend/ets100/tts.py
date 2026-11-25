"""语音合成：把口语题的作答文本合成为真实英文 MP3。

官方客户端上传的是录音 MP3；原来的实现用 36 字节静音帧占位，能过格式检查但
没有声音。这里用 edge-tts 合成真人音色的 MP3 顶上去，失败时退回静音占位，
保证提交链路不因为合成失败而中断。

音频只跟文本有关（同一份卷子的 tts_text 完全一致，不含随机答案），所以可以
跨会话、跨设备复用。进程内保留 32 MB 的 LRU，再多落到磁盘上放 3 天，机房
整班同做一张卷时只需要第一个学生真正调用一次合成。

"""

from __future__ import annotations

import asyncio
import hashlib
import os
import re
import sys
import threading
import time
from collections import OrderedDict

VOICE = "en-US-AriaNeural"
RATE = "-4%"
MAX_CHARS = 600
SYNTH_TIMEOUT = 25.0
FAILURE_LIMIT = 3

# 进程级音频缓存上限。历史实现是无界字典，服务跑久了会把合成过的每条音频都
# 留在内存里，最后被内核换页到 swap，反过来拖慢每一次访问。
# 磁盘层能兜住之后，内存只留热数据，给 cgroup 的 180 MB 上限留出余量。
CACHE_MAX_BYTES = 32 * 1024 * 1024
CACHE_MAX_ITEMS = 256

# 磁盘层：按文本 sha1 存 mp3，3 天不用就过期，总量封顶 512 MB。
TTS_DISK_DIR = os.environ.get("ETSCAPER_TTS_DIR") or "/var/cache/etscaper/tts"
TTS_DISK_TTL = 3 * 24 * 3600
TTS_DISK_MAX_BYTES = int(os.environ.get("ETSCAPER_TTS_MAX_MB") or 512) * 1024 * 1024
DISK_GC_EVERY = 200
DISK_TOUCH_INTERVAL = 3600

# 熔断后自动恢复的等待时间：断网修好后不该要求重启服务才能恢复合成。
DISABLED_RECOVER_SECONDS = 300

_cache: "OrderedDict[str, bytes]" = OrderedDict()
_cache_bytes = 0
_lock = threading.Lock()
_failures = 0
_disabled_reason = ""
_disabled_at = 0.0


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


def _recover_if_due_locked() -> None:
    """熔断到点自动恢复。调用方需持 _lock。"""
    global _disabled_reason, _failures, _disabled_at
    if not _disabled_reason or not _disabled_at:
        return
    if time.time() - _disabled_at < DISABLED_RECOVER_SECONDS:
        return
    _disabled_reason = ""
    _failures = 0
    _disabled_at = 0.0
    _warn("熔断到期，重新尝试语音合成")


def synthesize(text: str) -> bytes | None:
    """合成一段文本，返回 MP3 字节；不可用时返回 None（调用方回退静音占位）。"""
    global _failures, _disabled_reason, _disabled_at

    plain = normalize(text)
    if not plain:
        return None
    with _lock:
        _recover_if_due_locked()
        cached = _cache.get(plain)
        if cached is not None:
            _cache.move_to_end(plain)
            return cached
        if _disabled_reason:
            return None

    # 磁盘命中：锁外读，避免慢 IO 挡住其它线程。
    stored = _disk_get(plain)
    if stored is not None:
        with _lock:
            _store_locked(plain, stored)
        return stored

    try:
        audio = _synth(plain)
    except Exception as exc:  # noqa: BLE001 - 任何失败都退回静音
        with _lock:
            _failures += 1
            if _failures >= FAILURE_LIMIT:
                _disabled_reason = f"合成连续失败 {_failures} 次：{exc}"
                _disabled_at = time.time()
                _warn("语音合成已熔断，%d 秒后自动重试（%s）"
                      % (DISABLED_RECOVER_SECONDS, exc))
        return None

    if len(audio) < 256:
        with _lock:
            _failures += 1
            if _failures >= FAILURE_LIMIT:
                _disabled_reason = "合成结果为空或过短"
                _disabled_at = time.time()
                _warn("语音合成已熔断，%d 秒后自动重试（结果为空或过短）"
                      % DISABLED_RECOVER_SECONDS)
        return None

    with _lock:
        _failures = 0
        _store_locked(plain, audio)
    _disk_put(plain, audio)
    _maybe_gc()
    return audio


# ---------------------------------------------------------------------------
# 磁盘层：同一段文本只合成一次，3 天内任何会话都能直接取
# ---------------------------------------------------------------------------

_gc_lock = threading.Lock()
_gc_writes = 0
_warn_lock = threading.Lock()
_warn_count = 0


def _warn(message: str) -> None:
    """缓存层异常写进 stderr（uvicorn 会收进 etscaper-app-error.log），带节流。"""
    global _warn_count
    with _warn_lock:
        _warn_count += 1
        count = _warn_count
    if count in (1, 2, 5) or count % 100 == 0:
        print("[tts-cache] %s（累计 %d 次）" % (message, count),
              file=sys.stderr, flush=True)


def _disk_key(plain: str) -> str:
    return hashlib.sha1(plain.encode("utf-8")).hexdigest()


def _disk_path(plain: str) -> str:
    return os.path.join(TTS_DISK_DIR, _disk_key(plain) + ".mp3")


def _disk_get(plain: str) -> bytes | None:
    """读磁盘缓存。超过 TTL 直接当没有，但不在这里删文件（清理交给 GC）。"""
    path = _disk_path(plain)
    try:
        stat = os.stat(path)
    except OSError:
        return None
    age = time.time() - stat.st_mtime
    if age > TTS_DISK_TTL:
        return None
    # 用过的续命：按「最后一次使用」算 3 天，热数据不会被周期性删掉重做。
    if age > DISK_TOUCH_INTERVAL:
        try:
            os.utime(path, None)
        except OSError:
            pass
    try:
        with open(path, "rb") as fh:
            data = fh.read()
    except OSError as exc:
        _warn("音频缓存读取失败：%s" % exc)
        return None
    return data if len(data) >= 256 else None


def _disk_put(plain: str, audio: bytes) -> None:
    try:
        os.makedirs(TTS_DISK_DIR, exist_ok=True)
    except OSError as exc:
        _warn("音频缓存目录不可用：%s" % exc)
        return
    path = _disk_path(plain)
    tmp = path + ".tmp"
    try:
        with open(tmp, "wb") as fh:
            fh.write(audio)
        os.replace(tmp, path)
    except OSError as exc:
        _warn("音频落盘失败：%s" % exc)
        try:
            os.remove(tmp)
        except OSError:
            pass


def _disk_gc() -> int:
    """先删过期文件，再按总量上限从最旧的删起。返回删除数量。"""
    try:
        names = [n for n in os.listdir(TTS_DISK_DIR) if n.endswith(".mp3")]
    except OSError:
        return 0
    now = time.time()
    removed = 0
    survivors: list = []
    for name in names:
        path = os.path.join(TTS_DISK_DIR, name)
        try:
            mtime = os.path.getmtime(path)
            size = os.path.getsize(path)
        except OSError:
            continue
        if now - mtime > TTS_DISK_TTL:
            try:
                os.remove(path)
                removed += 1
                continue
            except OSError:
                continue
        survivors.append((mtime, path, size))

    total = sum(item[2] for item in survivors)
    if total <= TTS_DISK_MAX_BYTES:
        return removed
    survivors.sort()
    for _mtime, path, size in survivors:
        if total <= TTS_DISK_MAX_BYTES:
            break
        try:
            os.remove(path)
            total -= size
            removed += 1
        except OSError:
            continue
    return removed


def _maybe_gc() -> None:
    """第一次写入时清一次，之后每 DISK_GC_EVERY 次写一次。"""
    global _gc_writes
    with _gc_lock:
        _gc_writes += 1
        due = _gc_writes == 1 or _gc_writes % DISK_GC_EVERY == 0
    if due:
        _disk_gc()


def disk_stats() -> dict:
    """磁盘层现状（诊断用）。"""
    try:
        names = [n for n in os.listdir(TTS_DISK_DIR) if n.endswith(".mp3")]
    except OSError:
        return {"files": 0, "bytes": 0, "dir": TTS_DISK_DIR}
    total = 0
    for name in names:
        try:
            total += os.path.getsize(os.path.join(TTS_DISK_DIR, name))
        except OSError:
            pass
    return {"files": len(names), "bytes": total, "dir": TTS_DISK_DIR}


def _store_locked(key: str, audio: bytes) -> None:
    """写入缓存并淘汰最旧条目，保证常驻内存不超过上限。调用方需持 _lock。"""
    global _cache_bytes
    previous = _cache.pop(key, None)
    if previous is not None:
        _cache_bytes -= len(previous)
    _cache[key] = audio
    _cache_bytes += len(audio)
    while _cache and (_cache_bytes > CACHE_MAX_BYTES or len(_cache) > CACHE_MAX_ITEMS):
        _, evicted = _cache.popitem(last=False)
        _cache_bytes -= len(evicted)


def cache_stats() -> dict[str, int]:
    """当前缓存条目数与字节数（诊断用）。"""
    with _lock:
        return {"items": len(_cache), "bytes": _cache_bytes}


def reset() -> None:
    """清空本进程内的合成状态（新一轮任务重新尝试）。"""
    global _cache_bytes, _failures, _disabled_reason
    with _lock:
        _cache.clear()
        _cache_bytes = 0
        _failures = 0
        _disabled_reason = ""


def disabled_reason() -> str:
    with _lock:
        return _disabled_reason
