"""e 听说（ETS100）云端协议客户端。

本模块只负责与云端交互的协议细节（请求签名、资源包下载与解压），不负责业务编排。
协议参数可通过环境变量覆盖，见 README「配置」一节。
"""

from __future__ import annotations

import base64
import hashlib
import io
import json
import os
import threading
import time
import urllib3
import uuid
import zipfile
from typing import Any, Callable

import requests

# ---------------------------------------------------------------------------
# 固定常量（与官方客户端一致，见 API_DOC.md 第二章）
# ---------------------------------------------------------------------------

API_BASE_URL = "https://api.ets100.com"
CDN_BASE_URL = "https://cdn.subject.ets100.com"
PID = "grlx"
SECRET_KEY = os.environ.get("ETS100_SECRET_KEY", "")
TIMEOUT = 30

SN = "test"
SYSTEM = "4"
GLOBAL_CLIENT_VERSION = "5.4.5"
LOCAL_IP = "127.0.0.1"
DEVICE_NAME = "DESKTOP"
REBIND_DEVICE_NAME = "1337"
VERSION_LOGIN = "3"
VERSION_REBIND = "2"

ZIP_FOOTER_SIZE = 336

# 资源包里 99.8% 的体积是 mp3/mp4 素材，解析只读 json。解压时只落 json，
# 省掉整段 deflate 解压时间；媒体文件目前无人使用，需要时再从 CDN 取。
KEEP_EXTS = (".json",)
ZIP_SEED_START = 16
ZIP_SEED_END = 144  # 排他上界：footer[16:144] == 128 字节

# CDN 证书是签给 default.chinanetcenter.com 的，校验必然失败（App 里也是 TrustAll）
urllib3.disable_warnings(urllib3.exceptions.InsecureRequestWarning)

_DEFAULT_SESSION = requests.Session()
_session = _DEFAULT_SESSION
_thread_local = threading.local()


def _http_session():
    if _session is not _DEFAULT_SESSION:
        return _session
    sess = getattr(_thread_local, "session", None)
    if sess is None:
        sess = requests.Session()
        _thread_local.session = sess
    return sess


# ---------------------------------------------------------------------------
# 异常
# ---------------------------------------------------------------------------


class Ets100Error(Exception):
    """通用业务错误。"""


class LoginError(Ets100Error):
    pass


class DeviceBindRequired(Ets100Error):
    """code=30014：设备需要绑定。"""

    def __init__(self, message: str, phone: str = "", password: str = "", device_code: str = ""):
        super().__init__(message)
        self.phone = phone
        self.password = password
        self.device_code = device_code


class SmsVerificationRequired(Ets100Error):
    """code=30008：需要短信验证码。"""

    def __init__(self, message: str, phone: str = "", password: str = "", device_code: str = ""):
        super().__init__(message)
        self.phone = phone
        self.password = password
        self.device_code = device_code


class TokenExpired(Ets100Error):
    """code=20004：登录态失效。"""


# ---------------------------------------------------------------------------
# 签名
# ---------------------------------------------------------------------------


def compact_json(data: Any) -> str:
    return json.dumps(data, ensure_ascii=False, separators=(",", ":"))


def md5hex(text: str) -> str:
    return hashlib.md5(text.encode("utf-8")).hexdigest()


def md5hex_bytes(data: bytes) -> str:
    return hashlib.md5(data).hexdigest()


def build_payload(route: str, params: dict) -> str:
    """sign = md5(pid + timestamp + base64(body_array_json) + secret)"""
    if not SECRET_KEY:
        raise Ets100Error(
            "未设置 ETS100_SECRET_KEY 环境变量。该签名密钥取自官方客户端，"
            "本项目不随源码分发，请自行提供。"
        )
    timestamp = int(time.time())
    body_json = compact_json([{"r": route, "params": params}])
    body_b64 = base64.b64encode(body_json.encode("utf-8")).decode("ascii")
    sign = md5hex(PID + str(timestamp) + body_b64 + SECRET_KEY)
    head = compact_json({"version": "1.0", "sign": sign, "pid": PID, "time": timestamp})
    return '{"body":"' + body_b64 + '","head":' + head + "}"


# ---------------------------------------------------------------------------
# 响应解析
# ---------------------------------------------------------------------------


def parse_json(text: str) -> dict:
    """响应可能是数组包一层，取第一个元素（对齐 String.parseJson）。"""
    trimmed = (text or "").strip()
    if not trimmed:
        raise Ets100Error("服务端返回空响应")
    if trimmed.startswith("["):
        arr = json.loads(trimmed)
        return arr[0] if arr else {}
    return json.loads(trimmed)


def _b64_decode_loose(text: str) -> str | None:
    try:
        padded = text + "=" * (-len(text) % 4)
        raw = base64.b64decode(padded, validate=False)
        return raw.decode("utf-8", errors="replace").strip()
    except Exception:
        return None


def extract_body(obj: dict) -> dict:
    """对齐 extractBody：body 可能是对象，也可能是 base64 字符串。"""
    body = obj.get("body")
    if isinstance(body, dict):
        return body
    if isinstance(body, str) and body.strip():
        decoded = _b64_decode_loose(body)
        for candidate in (decoded, body.strip()):
            if not candidate:
                continue
            text = candidate.strip()
            if text.startswith("{"):
                try:
                    return json.loads(text)
                except Exception:
                    continue
            if text.startswith("["):
                try:
                    return {"data": json.loads(text)}
                except Exception:
                    continue
    return {}


def _check_code(obj: dict, route: str) -> None:
    code = obj.get("code")
    if code is None or code == -999:
        return
    if code == 0:
        return
    msg = str(obj.get("msg") or "")
    if code == 20004:
        raise TokenExpired(msg or "登录态已失效（20004）")
    raise Ets100Error(f"{route} 失败：{msg or '未知错误'} ({code})")


# ---------------------------------------------------------------------------
# 请求
# ---------------------------------------------------------------------------


def post(route: str, params: dict, timeout: int = TIMEOUT) -> dict:
    """POST https://api.ets100.com/{route}，返回已解包的 body（含 code 校验）。"""
    url = f"{API_BASE_URL}/{route.lstrip('/')}"
    payload = build_payload(route, params)
    headers = {
        "Host": "api.ets100.com",
        "User-Agent": "libcurl-agent/1.0",
        "Content-Type": "application/x-www-form-urlencoded",
        "Accept": "*/*",
    }
    try:
        resp = _http_session().post(
            url,
            data=payload.encode("utf-8"),
            headers=headers,
            timeout=timeout,
            verify=False,
        )
    except requests.RequestException as exc:
        raise Ets100Error(f"请求 {route} 失败：{exc}") from exc

    if resp.status_code != 200:
        raise Ets100Error(f"请求 {route} 失败：HTTP {resp.status_code} {resp.text[:200]}")

    obj = parse_json(resp.text)
    _check_code(obj, route)
    return extract_body(obj)


def post_raw(route: str, params: dict, timeout: int = TIMEOUT) -> dict:
    """不校验 code、直接返回整包响应（排查用）。"""
    url = f"{API_BASE_URL}/{route.lstrip('/')}"
    payload = build_payload(route, params)
    resp = _http_session().post(
        url,
        data=payload.encode("utf-8"),
        headers={
            "Host": "api.ets100.com",
            "User-Agent": "libcurl-agent/1.0",
            "Content-Type": "application/x-www-form-urlencoded",
            "Accept": "*/*",
        },
        timeout=timeout,
        verify=False,
    )
    if resp.status_code != 200:
        raise Ets100Error(f"请求 {route} 失败：HTTP {resp.status_code}")
    return parse_json(resp.text)


def common_params(token: str) -> dict:
    return {
        "sn": SN,
        "token": token,
        "version": VERSION_LOGIN,
        "system": SYSTEM,
        "global_client_version": GLOBAL_CLIENT_VERSION,
        "sign_response": 1,
    }


# ---------------------------------------------------------------------------
# CDN 下载
# ---------------------------------------------------------------------------


def resolve_cdn_url(base_url: str, content_url: str) -> str:
    base = (base_url or CDN_BASE_URL).strip()
    if base.startswith("http://"):
        base = "https://" + base[len("http://"):]
    suffix = content_url if content_url.startswith("/") else "/" + content_url
    return base.rstrip("/") + suffix


def download(
    url: str,
    timeout: int = 120,
    cancel=None,
    on_progress: Callable[[int, int], None] | None = None,
) -> bytes:
    """下载资源包；支持 cancel 中断与 on_progress(downloaded_bytes, total_bytes) 实时回调。

    大包动辄十几 MB，流式读取每 32 KB 检查一次取消标记并汇报真实字节进度。
    """
    host = "cdn.subject.ets100.com" if "cdn.subject.ets100.com" in url else "api.ets100.com"
    streaming = cancel is not None or on_progress is not None
    try:
        resp = _http_session().get(
            url,
            headers={"Host": host, "User-Agent": "libcurl-agent/1.0", "Accept": "*/*"},
            timeout=timeout,
            verify=False,
            stream=streaming,
        )
    except requests.RequestException as exc:
        raise Ets100Error(f"下载失败：{exc}") from exc
    if resp.status_code != 200:
        raise Ets100Error(f"下载失败：HTTP {resp.status_code}")
    if not streaming:
        return resp.content

    headers = getattr(resp, "headers", None) or {}
    raw_len = (headers.get("content-length") or headers.get("Content-Length") or "").strip()
    total_bytes = int(raw_len) if raw_len.isdigit() else 0
    downloaded = 0
    if on_progress is not None:
        on_progress(0, total_bytes)

    chunks = bytearray()
    try:
        for chunk in resp.iter_content(chunk_size=32768):
            if cancel is not None and cancel.is_set():
                raise Ets100Error("下载已终止")
            if chunk:
                chunks += chunk
                downloaded += len(chunk)
                if on_progress is not None:
                    on_progress(downloaded, total_bytes)
    finally:
        resp.close()
    return bytes(chunks)


def download_to_file(
    url: str,
    path: str,
    timeout: int = 120,
    cancel=None,
    on_progress: Callable[[int, int], None] | None = None,
) -> int:
    """流式下载到 path，返回字节数。

    与 download() 的区别是全程只有一个 32 KB 缓冲区在内存里。旧实现把整包
    攒进 bytearray 再 bytes() 复制一份，峰值是文件体积的两倍，十几 MB 的资源包
    在并发下载时能直接把进程顶到 cgroup 上限。
    """
    host = "cdn.subject.ets100.com" if "cdn.subject.ets100.com" in url else "api.ets100.com"
    try:
        resp = _http_session().get(
            url,
            headers={"Host": host, "User-Agent": "libcurl-agent/1.0", "Accept": "*/*"},
            timeout=timeout,
            verify=False,
            stream=True,
        )
    except requests.RequestException as exc:
        raise Ets100Error(f"下载失败：{exc}") from exc
    if resp.status_code != 200:
        resp.close()
        raise Ets100Error(f"下载失败：HTTP {resp.status_code}")

    headers = getattr(resp, "headers", None) or {}
    raw_len = (headers.get("content-length") or headers.get("Content-Length") or "").strip()
    total_bytes = int(raw_len) if raw_len.isdigit() else 0
    downloaded = 0
    if on_progress is not None:
        on_progress(0, total_bytes)

    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    try:
        with open(path, "wb") as fp:
            for chunk in resp.iter_content(chunk_size=32768):
                if cancel is not None and cancel.is_set():
                    raise Ets100Error("下载已终止")
                if chunk:
                    fp.write(chunk)
                    downloaded += len(chunk)
                    if on_progress is not None:
                        on_progress(downloaded, total_bytes)
    except BaseException:
        try:
            os.remove(path)
        except OSError:
            pass
        raise
    finally:
        resp.close()
    return downloaded


# ---------------------------------------------------------------------------
# 阿里云 OSS 直传（multipart/form-data，对齐 uploadOssForm）
# ---------------------------------------------------------------------------


def oss_upload_form(
    host: str,
    dir_name: str,
    file_name: str,
    access_id: str,
    policy: str,
    signature: str,
    callback: str,
    content: bytes,
) -> str:
    base = (host or "").rstrip("/")
    if not base.startswith("http"):
        base = "https://" + base
    boundary = "------------------------" + uuid.uuid4().hex

    buf = io.BytesIO()

    def field(name: str, value: str) -> None:
        buf.write(f"--{boundary}\r\n".encode())
        buf.write(f'Content-Disposition: form-data; name="{name}"\r\n\r\n'.encode())
        buf.write(value.encode())
        buf.write(b"\r\n")

    field("name", file_name)
    field("key", dir_name + file_name)
    field("OSSAccessKeyId", access_id)
    field("policy", policy)
    field("signature", signature)
    field("callback", callback)

    buf.write(f"--{boundary}\r\n".encode())
    buf.write(
        f'Content-Disposition: form-data; name="file"; filename="{file_name}"\r\n'.encode()
    )
    buf.write(b"Content-Type: application/octet-stream\r\n\r\n")
    buf.write(content)
    buf.write(b"\r\n")
    buf.write(f"--{boundary}--\r\n".encode())
    body = buf.getvalue()

    last_error: Exception | None = None
    for attempt in range(3):
        try:
            resp = _http_session().post(
                base,
                data=body,
                headers={"Content-Type": f"multipart/form-data; boundary={boundary}"},
                timeout=TIMEOUT,
                verify=False,
            )
            if 200 <= resp.status_code < 300:
                return base + "/" + dir_name + file_name
            last_error = Ets100Error(
                f"OSS 上传响应 {resp.status_code}：{resp.text[:200]}"
            )
        except requests.RequestException as exc:
            last_error = exc
        if attempt < 2:
            time.sleep(2 * (attempt + 1))
    raise last_error or Ets100Error("OSS 上传失败")


# ---------------------------------------------------------------------------
# 远端 ZIP 分段读取：只取需要的成员，不下载整包
# ---------------------------------------------------------------------------


class RangeUnavailable(Ets100Error):
    """CDN 不支持分段下载，调用方应回退到整包下载。"""


class _RemoteZipFile(io.RawIOBase):
    """把远端文件的任意区间按需拉取，伪装成本地文件供 zipfile 随机访问。

    ZIP 的中央目录在文件末尾，所以只读「末尾目录 + 需要的成员」就能取到指定
    文件，剩下 99% 的字节（mp3/mp4 素材）完全不碰。按块缓存，避免重复请求。
    """

    def __init__(self, url, size, block=65536, timeout=120, cancel=None):
        super().__init__()
        self._url = url
        self._size = size
        self._block = block
        self._timeout = timeout
        self._cancel = cancel
        self._pos = 0
        self._cache = {}
        self.requests = 0
        self.fetched_bytes = 0

    def seekable(self):
        return True

    def readable(self):
        return True

    def writable(self):
        return False

    def tell(self):
        return self._pos

    def seek(self, offset, whence=0):
        if whence == 0:
            self._pos = offset
        elif whence == 1:
            self._pos += offset
        elif whence == 2:
            self._pos = self._size + offset
        else:
            raise ValueError("invalid whence")
        return self._pos

    def read(self, n=-1):
        if n is None or n < 0:
            n = self._size - self._pos
        n = min(n, self._size - self._pos)
        if n <= 0:
            return b""
        out = bytearray()
        while n > 0:
            index = self._pos // self._block
            offset = self._pos % self._block
            chunk = self._block_at(index)
            if not chunk:
                break
            take = min(n, len(chunk) - offset)
            if take <= 0:
                break
            out += chunk[offset:offset + take]
            self._pos += take
            n -= take
        return bytes(out)

    def _block_at(self, index):
        if index in self._cache:
            return self._cache[index]
        if self._cancel is not None and self._cancel.is_set():
            raise Ets100Error("下载已终止")
        start = index * self._block
        end = min(start + self._block, self._size) - 1
        try:
            resp = _http_session().get(
                self._url,
                headers={"Range": f"bytes={start}-{end}", "Accept": "*/*"},
                timeout=self._timeout,
                verify=False,
            )
        except requests.RequestException as exc:
            raise RangeUnavailable(f"分段请求失败：{exc}") from exc
        self.requests += 1
        if resp.status_code != 206:
            raise RangeUnavailable(f"CDN 未返回分段内容（HTTP {resp.status_code}）")
        self._cache[index] = resp.content
        self.fetched_bytes += len(resp.content)
        return resp.content


def fetch_zip_entries(
    url: str,
    keep_exts=KEEP_EXTS,
    timeout: int = 120,
    block: int = 65536,
    cancel=None,
) -> dict:
    """只取 ZIP 里满足 keep_exts 的成员，其余字节一律不下载。

    典型用法是拿资源包里的 json（答案），跳过占 99.8% 的音频视频。
    CDN 不支持分段下载时抛 RangeUnavailable，调用方回退整包下载即可。
    """
    session = _http_session()
    try:
        probe = session.get(
            url,
            headers={"Range": "bytes=0-0", "Accept": "*/*"},
            timeout=timeout,
            verify=False,
        )
    except requests.RequestException as exc:
        raise RangeUnavailable(f"分段探测失败：{exc}") from exc
    if probe.status_code != 206:
        raise RangeUnavailable(f"CDN 不支持分段下载（HTTP {probe.status_code}）")
    total_text = (probe.headers.get("Content-Range") or "").rsplit("/", 1)[-1].strip()
    if not total_text.isdigit():
        raise RangeUnavailable("无法解析 Content-Range")
    total = int(total_text)
    if total <= ZIP_FOOTER_SIZE:
        raise RangeUnavailable("文件过小")

    try:
        foot = session.get(
            url,
            headers={
                "Range": f"bytes={total - ZIP_FOOTER_SIZE}-{total - 1}",
                "Accept": "*/*",
            },
            timeout=timeout,
            verify=False,
        )
    except requests.RequestException as exc:
        raise RangeUnavailable(f"读取包尾失败：{exc}") from exc
    if foot.status_code != 206:
        raise RangeUnavailable(f"读取包尾失败（HTTP {foot.status_code}）")

    # 加密包在 zip 之后额外挂了 336 字节签名块，未加密包（例如部分大包和模板包）
    # 没有。判断错了会把 EOCD 一起截掉，zipfile 就会报 "File is not a zip file"。
    payload = foot.content
    signed = (
        len(payload) >= ZIP_FOOTER_SIZE
        and (payload[0:8] == b"MSTCHINA" or payload[144:149] == b"EPLAT")
    )
    password = zip_password_from_bytes(payload) if signed else None
    pwd = password.encode("utf-8") if password else None
    logical_size = total - ZIP_FOOTER_SIZE if signed else total

    reader = _RemoteZipFile(
        url, logical_size, block=block, timeout=timeout, cancel=cancel
    )
    try:
        archive = zipfile.ZipFile(reader)
    except (zipfile.BadZipFile, OSError, Ets100Error) as exc:
        raise RangeUnavailable(f"远端 ZIP 解析失败：{exc}") from exc

    wants = tuple(keep_exts) if keep_exts else None
    entries: dict = {}
    try:
        with archive:
            for info in archive.infolist():
                name = info.filename.replace("\\", "/")
                if name.startswith("/") or ".." in name.split("/"):
                    continue
                if info.is_dir():
                    continue
                if wants and not name.lower().endswith(wants):
                    continue
                try:
                    with archive.open(info, pwd=pwd) as src:
                        entries[name] = src.read()
                except RuntimeError as exc:
                    text = str(exc).lower()
                    if "password" in text or "encrypted" in text:
                        raise Ets100Error(
                            "试卷包解密失败（密码推导不匹配或使用了不支持的加密格式）"
                        ) from exc
                    raise RangeUnavailable(f"成员读取失败：{exc}") from exc
    except (RangeUnavailable, Ets100Error):
        raise
    except Exception as exc:  # noqa: BLE001 - 任何意外都回退整包下载
        raise RangeUnavailable(f"分段读取异常：{exc}") from exc
    return entries


def write_zip_entries(entries: dict, dest_dir: str) -> int:
    """把 fetch_zip_entries 的结果落到 dest_dir，返回写入的字节数。"""
    os.makedirs(dest_dir, exist_ok=True)
    written = 0
    for name, data in entries.items():
        safe = str(name).replace("\\", "/")
        if safe.startswith("/") or ".." in safe.split("/"):
            continue
        target = os.path.join(dest_dir, safe)
        parent = os.path.dirname(target)
        if parent:
            os.makedirs(parent, exist_ok=True)
        with open(target, "wb") as fh:
            fh.write(data)
        written += len(data)
    return written


# ---------------------------------------------------------------------------
# ZIP 密码与解压
# ---------------------------------------------------------------------------


def zip_password_from_bytes(data: bytes) -> str | None:
    """尾部 336 字节 → 校验签名 → 取 [16:144] 128 字节种子 → 两次 MD5。

    密码 = upper(md5(seed)) + upper(md5(upper(md5(seed))))
    """
    if len(data) < ZIP_FOOTER_SIZE:
        return None
    footer = data[-ZIP_FOOTER_SIZE:]
    sig1 = footer[0:8] == b"MSTCHINA"
    sig2 = footer[144:149] == b"EPLAT"
    if not (sig1 or sig2):
        return None
    seed = footer[ZIP_SEED_START:ZIP_SEED_END]
    first = md5hex_bytes(seed).upper()
    second = md5hex_bytes(first.encode("ascii")).upper()
    return first + second


def zip_password_from_file(path: str) -> str | None:
    """从磁盘上的 zip 尾部推导密码，不把整包读进内存。"""
    try:
        size = os.path.getsize(path)
    except OSError:
        return None
    if size < ZIP_FOOTER_SIZE:
        return None
    with open(path, "rb") as fp:
        fp.seek(-ZIP_FOOTER_SIZE, os.SEEK_END)
        footer = fp.read(ZIP_FOOTER_SIZE)
    if len(footer) < ZIP_FOOTER_SIZE:
        return None
    sig1 = footer[0:8] == b"MSTCHINA"
    sig2 = footer[144:149] == b"EPLAT"
    if not (sig1 or sig2):
        return None
    seed = footer[ZIP_SEED_START:ZIP_SEED_END]
    first = md5hex_bytes(seed).upper()
    second = md5hex_bytes(first.encode("ascii")).upper()
    return first + second


def extract_zip(data: bytes, dest_dir: str, skip_media: bool = False) -> str:
    """解压试卷包到 dest_dir（密码从尾部推导）。返回 dest_dir。"""
    password = zip_password_from_bytes(data)
    try:
        archive = zipfile.ZipFile(io.BytesIO(data))
    except zipfile.BadZipFile as exc:
        raise Ets100Error(f"试卷包不是有效 ZIP：{exc}") from exc
    return _extract_archive(archive, dest_dir, password, skip_media)


def extract_zip_from_path(path: str, dest_dir: str, skip_media: bool = False) -> str:
    """解压磁盘上的试卷包：整包不进内存，只有解压流经过。返回 dest_dir。"""
    password = zip_password_from_file(path)
    try:
        archive = zipfile.ZipFile(path)
    except zipfile.BadZipFile as exc:
        raise Ets100Error(f"试卷包不是有效 ZIP：{exc}") from exc
    return _extract_archive(archive, dest_dir, password, skip_media)


def _extract_archive(
    archive: zipfile.ZipFile,
    dest_dir: str,
    password: str | None,
    skip_media: bool = False,
) -> str:
    """把已打开的 zip 解压到 dest_dir。返回 dest_dir。

    skip_media=True 时只落 KEEP_EXTS 里的文件（解析只需要 json），
    素材（mp3/mp4/jpg）直接跳过，不产生任何解压开销。
    """
    os.makedirs(dest_dir, exist_ok=True)
    pwd = password.encode("utf-8") if password else None

    with archive:
        for info in archive.infolist():
            # 防目录穿越
            name = info.filename.replace("\\", "/")
            if name.startswith("/") or ".." in name.split("/"):
                continue
            target = os.path.join(dest_dir, name)
            if info.is_dir():
                os.makedirs(target, exist_ok=True)
                continue
            if skip_media and not name.lower().endswith(KEEP_EXTS):
                continue
            os.makedirs(os.path.dirname(target), exist_ok=True)
            try:
                with archive.open(info, pwd=pwd) as src, open(target, "wb") as dst:
                    dst.write(src.read())
            except RuntimeError as exc:
                if "password" in str(exc).lower() or "encrypted" in str(exc).lower():
                    raise Ets100Error(
                        "试卷包解密失败（密码推导不匹配或使用了不支持的加密格式）"
                    ) from exc
                raise
    return dest_dir
