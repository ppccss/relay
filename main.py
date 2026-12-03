"""
네이버 자동화 앱(com.example.naverauto) <-> 피클 중계 서버
=========================================================
폰(앱)이 몇 초마다 이 서버에 "할 일 있어요?" 하고 물어보고,
피클은 이 서버에 명령을 올려 두고 결과·캡처를 가져갑니다.

- 별도 DB 없이 메모리 + /tmp 파일 저장
- X-API-Key 헤더(또는 ?key=, Authorization: Bearer) 한 개로 인증
- 오래된 작업·이미지는 자동 정리

실행:
    pip install -r requirements.txt
    RELAY_API_KEY=... uvicorn main:app --host 0.0.0.0 --port 8080
"""

from __future__ import annotations

import base64
import binascii
import copy
import hmac
import os
import secrets
import shutil
import threading
import time
import uuid
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

from fastapi import Body, Depends, FastAPI, Header, HTTPException, Query, Request
from fastapi.responses import FileResponse, JSONResponse, Response

APP_VERSION = "1.0.0"

# ---------------------------------------------------------------- 설정 (환경변수)
API_KEY = os.environ.get("RELAY_API_KEY", "").strip()
DATA_DIR = Path(os.environ.get("RELAY_DATA_DIR", "/tmp/naver-auto-relay"))
IMAGE_DIR = DATA_DIR / "images"

TASK_TTL_HOURS = float(os.environ.get("TASK_TTL_HOURS", "24"))      # 지난 작업 보관 시간
MAX_TASKS = int(os.environ.get("MAX_TASKS", "500"))                  # 메모리에 들고 있을 최대 건수
LEASE_SECONDS = int(os.environ.get("TASK_LEASE_SECONDS", "180"))     # 앱이 가져간 작업의 점유 시간
MAX_ATTEMPTS = int(os.environ.get("TASK_MAX_ATTEMPTS", "3"))         # 같은 작업 재시도 한도
MAX_IMAGE_BYTES = int(os.environ.get("MAX_IMAGE_BYTES", str(10 * 1024 * 1024)))
MAX_BODY_BYTES = int(os.environ.get("MAX_BODY_BYTES", str(16 * 1024 * 1024)))
SWEEP_INTERVAL_SECONDS = int(os.environ.get("SWEEP_INTERVAL_SECONDS", "60"))
LONGPOLL_MAX_SECONDS = int(os.environ.get("LONGPOLL_MAX_SECONDS", "25"))

ALLOWED_TYPES = {
    "open_url",
    "open_naver",
    "launch_package",
    "click_text",
    "input_text",
    "set_text",
    "paste_text",
    "focus_text",
    "tap",
    "swipe",
    "scroll",
    "wait",
    "back",
    "home",
    "screenshot",
    "save_screenshot",
    "clear_gallery",
    "dump",
    "payload",
    "batch",
}

# ---------------------------------------------------------------- 메모리 저장소
_lock = threading.Condition()
_tasks: dict[str, dict[str, Any]] = {}
_order: list[str] = []
_started_at = time.time()


def _now() -> float:
    return time.time()


def _new_id() -> str:
    return "tsk_" + uuid.uuid4().hex[:16]


def _iso(ts: float | None) -> str | None:
    if not ts:
        return None
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(ts))


def _public(task: dict[str, Any], include_result: bool = True) -> dict[str, Any]:
    """밖으로 내보내는 형태로 복사 (내부 dict 오염 방지)."""
    out = {
        "id": task["id"],
        "type": task["type"],
        "status": task["status"],
        "device": task.get("device"),
        "note": task.get("note"),
        "timeout_s": task.get("timeout_s", 120),
        "attempts": task.get("attempts", 0),
        "created_at": _iso(task.get("created_at")),
        "started_at": _iso(task.get("started_at")),
        "finished_at": _iso(task.get("finished_at")),
        "screenshot_count": len(task.get("screenshots", [])),
        "screenshot_urls": [
            f"/tasks/{task['id']}/screenshot?index={i}"
            for i in range(len(task.get("screenshots", [])))
        ],
    }
    if include_result:
        out["result"] = copy.deepcopy(task.get("result"))
        out["error"] = task.get("error")
    return out


def _drop_locked(task_id: str) -> None:
    _tasks.pop(task_id, None)
    try:
        _order.remove(task_id)
    except ValueError:
        pass


def _requeue_expired_locked() -> int:
    """앱이 작업을 가져간 뒤 응답 없이 죽은 경우 다시 대기열로 돌린다."""
    now = _now()
    n = 0
    for t in _tasks.values():
        if t["status"] != "running":
            continue
        lease = t.get("lease_until") or 0
        if lease and lease > now:
            continue
        if t.get("attempts", 0) >= MAX_ATTEMPTS:
            t["status"] = "failed"
            t["error"] = t.get("error") or "앱이 결과를 보내지 않아 실패 처리됨(재시도 한도 초과)"
            t["finished_at"] = now
        else:
            t["status"] = "queued"
            t["started_at"] = None
            t["lease_until"] = None
        t["updated_at"] = now
        n += 1
    return n


def _sweep_once() -> dict[str, int]:
    """오래된 작업/이미지 정리 + 점유 만료 복구 + 최대 건수 제한."""
    removed = 0
    requeued = 0
    with _lock:
        requeued = _requeue_expired_locked()
        cutoff = _now() - TASK_TTL_HOURS * 3600
        for tid in list(_order):
            t = _tasks.get(tid)
            if t is None:
                _order.remove(tid)
                continue
            if t.get("created_at", 0) < cutoff:
                _drop_locked(tid)
                removed += 1
        # 최대 건수 초과 시 끝난 작업부터 오래된 순으로 제거
        if len(_order) > MAX_TASKS:
            finished = [
                tid for tid in _order
                if _tasks.get(tid, {}).get("status") in ("done", "error", "failed", "canceled")
            ]
            for tid in finished:
                if len(_order) <= MAX_TASKS:
                    break
                _drop_locked(tid)
                removed += 1
        _lock.notify_all()
    for p in IMAGE_DIR.glob("*"):
        try:
            if p.is_dir() and p.name not in _tasks:
                if p.stat().st_mtime < _now() - TASK_TTL_HOURS * 3600:
                    shutil.rmtree(p, ignore_errors=True)
        except OSError:
            pass
    return {"removed": removed, "requeued": requeued}


def _sweeper_loop() -> None:
    while True:
        time.sleep(SWEEP_INTERVAL_SECONDS)
        try:
            _sweep_once()
        except Exception:  # 청소 실패가 서버를 죽이지 않게
            pass


@asynccontextmanager
async def lifespan(_: FastAPI):
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    IMAGE_DIR.mkdir(parents=True, exist_ok=True)
    thread = threading.Thread(target=_sweeper_loop, name="relay-sweeper", daemon=True)
    thread.start()
    if not API_KEY:
        print("[relay] 경고: RELAY_API_KEY 가 비어 있습니다. 모든 API 요청이 503 으로 거절됩니다.")
    yield


app = FastAPI(
    title="네이버 자동화 중계 서버",
    version=APP_VERSION,
    description="폰 앱이 작업을 가져가고 결과·캡처를 올리는 경량 중계 서버",
    lifespan=lifespan,
)


# ---------------------------------------------------------------- 인증
def verify_key(
    request: Request,
    x_api_key: str | None = Header(default=None, alias="X-API-Key"),
    key: str | None = Query(default=None),
) -> None:
    if not API_KEY:
        raise HTTPException(
            status_code=503,
            detail="서버에 RELAY_API_KEY 환경변수가 설정되지 않았습니다. 배포 설정에서 키를 넣어 주세요.",
        )
    token = x_api_key or key or ""
    if not token:
        auth = request.headers.get("authorization", "")
        if auth.lower().startswith("bearer "):
            token = auth[7:].strip()
    if not token or not hmac.compare_digest(token, API_KEY):
        raise HTTPException(status_code=401, detail="API 키가 올바르지 않습니다.")


# ---------------------------------------------------------------- 모델 검증 (직접)
def _validate_task(body: Any) -> dict[str, Any]:
    if not isinstance(body, dict):
        raise HTTPException(status_code=422, detail="작업 본문은 JSON 객체여야 합니다.")
    ttype = body.get("type")
    if not isinstance(ttype, str) or ttype not in ALLOWED_TYPES:
        raise HTTPException(
            status_code=422,
            detail=f"type 은 다음 중 하나여야 합니다: {sorted(ALLOWED_TYPES)}",
        )
    payload = body.get("payload")
    if payload is not None and not isinstance(payload, (dict, list)):
        raise HTTPException(status_code=422, detail="payload 는 객체 또는 배열이어야 합니다.")
    if ttype == "batch" and payload is not None:
        steps = payload.get("steps") if isinstance(payload, dict) else payload
        if not isinstance(steps, list) or not steps:
            raise HTTPException(status_code=422, detail="batch 는 payload.steps 배열이 필요합니다.")
    timeout_s = body.get("timeout_s", 120)
    try:
        timeout_s = int(timeout_s)
    except (TypeError, ValueError):
        raise HTTPException(status_code=422, detail="timeout_s 는 정수(초)여야 합니다.")
    timeout_s = max(5, min(timeout_s, 3600))
    device = body.get("device")
    if device is not None and not isinstance(device, str):
        raise HTTPException(status_code=422, detail="device 는 문자열이어야 합니다.")
    note = body.get("note")
    if note is not None and not isinstance(note, str):
        raise HTTPException(status_code=422, detail="note 는 문자열이어야 합니다.")
    return {
        "type": ttype,
        "payload": copy.deepcopy(payload) if payload is not None else {},
        "timeout_s": timeout_s,
        "device": (device or None),
        "note": (note or None)[:300] if note else None,
    }


def _create_locked(spec: dict[str, Any]) -> dict[str, Any]:
    tid = _new_id()
    now = _now()
    task = {
        "id": tid,
        "type": spec["type"],
        "payload": spec["payload"],
        "timeout_s": spec["timeout_s"],
        "device": spec["device"],
        "note": spec["note"],
        "status": "queued",
        "created_at": now,
        "updated_at": now,
        "started_at": None,
        "finished_at": None,
        "lease_until": None,
        "attempts": 0,
        "result": None,
        "error": None,
        "screenshots": [],
    }
    _tasks[tid] = task
    _order.append(tid)
    return task


# ---------------------------------------------------------------- 기본 정보
@app.get("/health")
def health() -> dict[str, Any]:
    with _lock:
        counts: dict[str, int] = {}
        for t in _tasks.values():
            counts[t["status"]] = counts.get(t["status"], 0) + 1
    return {
        "ok": True,
        "version": APP_VERSION,
        "time": _iso(_now()),
        "uptime_s": round(_now() - _started_at, 1),
        "auth_required": bool(API_KEY),
        "tasks": counts,
    }


@app.get("/")
def root() -> dict[str, Any]:
    return {
        "name": "네이버 자동화 중계 서버",
        "version": APP_VERSION,
        "endpoints": [
            "GET  /health",
            "POST /tasks",
            "GET  /tasks/next?device=&wait=20",
            "POST /tasks/{id}/result  (JSON 또는 multipart)",
            "GET  /tasks/{id}",
            "GET  /tasks/{id}/screenshot?index=0",
            "POST /tasks/{id}/cancel",
            "GET  /tasks?status=&limit=",
        ],
        "auth": "X-API-Key 헤더 (또는 ?key=, Authorization: Bearer)",
    }


# ---------------------------------------------------------------- 작업 등록
@app.post("/tasks", status_code=201)
def create_task(body: Any = Body(...), _: None = Depends(verify_key)) -> Any:
    """명령 1건 등록. JSON 객체 하나 또는 객체 배열을 받는다."""
    if isinstance(body, list):
        if not body:
            raise HTTPException(status_code=422, detail="빈 배열입니다.")
        if len(body) > 50:
            raise HTTPException(status_code=422, detail="한 번에 50건까지만 등록할 수 있습니다.")
        specs = [_validate_task(b) for b in body]
        with _lock:
            created = [_public(_create_locked(s), include_result=False) for s in specs]
            _lock.notify_all()
        return {"created": len(created), "tasks": created}

    spec = _validate_task(body)
    with _lock:
        task = _create_locked(spec)
        out = _public(task, include_result=False)
        _lock.notify_all()
    return out


# ---------------------------------------------------------------- 앱: 다음 작업 가져가기
@app.get("/tasks/next")
def next_task(
    request: Request,
    device: str | None = Query(default=None),
    wait: int = Query(default=0, ge=0),
    _: None = Depends(verify_key),
) -> Any:
    """대기 중인 작업 1건을 running 으로 바꿔서 내준다. 없으면 204."""
    wait = min(int(wait), LONGPOLL_MAX_SECONDS)
    deadline = _now() + wait
    with _lock:
        while True:
            _requeue_expired_locked()
            for tid in _order:
                t = _tasks.get(tid)
                if not t or t["status"] != "queued":
                    continue
                if t.get("device") and device and t["device"] != device:
                    continue
                if t.get("device") and not device:
                    continue
                now = _now()
                t["status"] = "running"
                t["started_at"] = now
                t["updated_at"] = now
                t["lease_until"] = now + LEASE_SECONDS
                t["attempts"] = t.get("attempts", 0) + 1
                task = _public(t)
                task["payload"] = copy.deepcopy(t["payload"])
                task["client_ip"] = request.client.host if request.client else None
                return JSONResponse(task)
            remaining = deadline - _now()
            if remaining <= 0:
                return Response(status_code=204)
            _lock.wait(min(remaining, 5.0))


# ---------------------------------------------------------------- 앱: 결과 업로드
def _decode_image(data: bytes, name: str) -> tuple[bytes, str]:
    if len(data) > MAX_IMAGE_BYTES:
        raise HTTPException(status_code=413, detail=f"이미지가 너무 큽니다(최대 {MAX_IMAGE_BYTES} bytes).")
    if data[:8] == b"\x89PNG\r\n\x1a\n":
        return data, "png"
    if data[:3] == b"\xff\xd8\xff":
        return data, "jpg"
    raise HTTPException(status_code=415, detail=f"{name}: PNG 또는 JPEG 이미지만 올릴 수 있습니다.")


def _save_image(task_id: str, data: bytes, index: int) -> str:
    data, ext = _decode_image(data, f"image{index}")
    folder = IMAGE_DIR / task_id
    folder.mkdir(parents=True, exist_ok=True)
    filename = f"{index}.{ext}"
    (folder / filename).write_bytes(data)
    return filename


def _parse_b64(value: Any) -> bytes:
    if not isinstance(value, str):
        raise HTTPException(status_code=422, detail="base64 이미지는 문자열이어야 합니다.")
    s = value.strip()
    if s.startswith("data:") and "," in s:
        s = s.split(",", 1)[1]
    try:
        return base64.b64decode(s, validate=False)
    except (binascii.Error, ValueError):
        raise HTTPException(status_code=422, detail="base64 이미지를 해석할 수 없습니다.")


@app.post("/tasks/{task_id}/result")
async def post_result(task_id: str, request: Request, _: None = Depends(verify_key)) -> dict[str, Any]:
    """결과(JSON) + 캡처(PNG base64 또는 multipart 파일) 업로드."""
    with _lock:
        task = _tasks.get(task_id)
        if task is None:
            raise HTTPException(status_code=404, detail="그런 작업이 없습니다.")
        if task["status"] in ("done", "error", "failed", "canceled"):
            raise HTTPException(status_code=409, detail=f"이미 끝난 작업입니다(status={task['status']}).")

    raw_len = int(request.headers.get("content-length") or 0)
    if raw_len > MAX_BODY_BYTES:
        raise HTTPException(status_code=413, detail="요청 본문이 너무 큽니다.")

    ct = (request.headers.get("content-type") or "").lower()
    result: dict[str, Any] = {}
    error: str | None = None
    status = "done"
    images: list[bytes] = []

    if ct.startswith("multipart/form-data"):
        form = await request.form()
        raw = form.get("result")
        if isinstance(raw, str) and raw.strip():
            try:
                import json as _json
                result = _json.loads(raw)
            except ValueError:
                result = {"raw": raw}
        elif isinstance(raw, str):
            result = {}
        error = form.get("error") if isinstance(form.get("error"), str) else None
        st = form.get("status")
        if isinstance(st, str) and st.lower() in ("error", "failed", "fail"):
            status = "error"
        for field in ("screenshot", "screenshots", "image", "images", "file", "files"):
            for upload in form.getlist(field):
                if hasattr(upload, "read"):
                    images.append(await upload.read())
    elif ct.startswith("application/json") or not ct:
        try:
            body = await request.json()
        except Exception:
            raise HTTPException(status_code=422, detail="JSON 본문을 해석할 수 없습니다.")
        if not isinstance(body, dict):
            raise HTTPException(status_code=422, detail="JSON 객체여야 합니다.")
        result = body.get("result") if isinstance(body.get("result"), dict) else {}
        if body.get("result") is not None and not isinstance(body.get("result"), dict):
            result = {"raw": body.get("result")}
        error = body.get("error") if isinstance(body.get("error"), str) else None
        if str(body.get("status", "")).lower() in ("error", "failed", "fail"):
            status = "error"
        for field in ("screenshot_base64", "screenshots_base64", "image_base64"):
            val = body.get(field)
            if val is None:
                continue
            if isinstance(val, list):
                images.extend(_parse_b64(v) for v in val)
            else:
                images.append(_parse_b64(val))
    else:
        raise HTTPException(
            status_code=415,
            detail="multipart/form-data 또는 application/json 으로 보내 주세요.",
        )

    if error:
        status = "error"

    with _lock:
        task = _tasks.get(task_id)
        if task is None:
            raise HTTPException(status_code=404, detail="그런 작업이 없습니다.")
        if task["status"] in ("done", "error", "failed", "canceled"):
            raise HTTPException(status_code=409, detail=f"이미 끝난 작업입니다(status={task['status']}).")
        start_index = len(task["screenshots"])
        for i, data in enumerate(images):
            filename = _save_image(task_id, data, start_index + i)
            task["screenshots"].append(filename)
        task["result"] = result or None
        task["error"] = error
        task["status"] = status
        task["finished_at"] = _now()
        task["updated_at"] = task["finished_at"]
        task["lease_until"] = None
        out = _public(task)
        _lock.notify_all()
    return {"ok": True, **out}


# ---------------------------------------------------------------- 피클: 결과 조회
@app.get("/tasks/{task_id}")
def get_task(task_id: str, _: None = Depends(verify_key)) -> dict[str, Any]:
    with _lock:
        task = _tasks.get(task_id)
        if task is None:
            raise HTTPException(status_code=404, detail="그런 작업이 없습니다.")
        out = _public(task)
    return out


@app.get("/tasks/{task_id}/screenshot")
def get_screenshot(
    task_id: str,
    index: int = Query(default=0, ge=0),
    _: None = Depends(verify_key),
) -> FileResponse:
    with _lock:
        task = _tasks.get(task_id)
        if task is None:
            raise HTTPException(status_code=404, detail="그런 작업이 없습니다.")
        shots = list(task.get("screenshots", []))
    if index >= len(shots):
        raise HTTPException(status_code=404, detail="해당 순번의 캡처가 없습니다.")
    filename = shots[index]
    path = IMAGE_DIR / task_id / filename
    if not path.exists():
        raise HTTPException(status_code=404, detail="캡처 파일이 서버 재시작으로 사라졌습니다.")
    media = "image/png" if filename.endswith(".png") else "image/jpeg"
    return FileResponse(path, media_type=media, headers={"Cache-Control": "no-store"})


@app.get("/tasks")
def list_tasks(
    status: str | None = Query(default=None),
    limit: int = Query(default=20, ge=1, le=100),
    _: None = Depends(verify_key),
) -> dict[str, Any]:
    with _lock:
        items = [_public(_tasks[tid], include_result=False) for tid in reversed(_order) if tid in _tasks]
    if status:
        items = [i for i in items if i["status"] == status]
    return {"count": len(items[:limit]), "tasks": items[:limit]}


@app.post("/tasks/{task_id}/cancel")
def cancel_task(task_id: str, _: None = Depends(verify_key)) -> dict[str, Any]:
    with _lock:
        task = _tasks.get(task_id)
        if task is None:
            raise HTTPException(status_code=404, detail="그런 작업이 없습니다.")
        if task["status"] in ("done", "error", "failed", "canceled"):
            return {"ok": False, "status": task["status"], "detail": "이미 끝난 작업입니다."}
        task["status"] = "canceled"
        task["finished_at"] = _now()
        task["updated_at"] = task["finished_at"]
        task["lease_until"] = None
        out = _public(task)
        _lock.notify_all()
    return {"ok": True, **out}
