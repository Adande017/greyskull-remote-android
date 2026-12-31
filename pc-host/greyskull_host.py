"""GREYSKULL Remote Desktop — PC Host Server (Live Screen Stream + Touch/Trackpad + Keyboard + Voice Control).

Run on Windows PC:
    python greyskull_host.py
Connect from Android phone on same Wi-Fi (or Tailscale):
    http://<PC-IP>:8765
"""

from __future__ import annotations

import asyncio
import ctypes
import io
import json
import re
import socket
import time
from typing import Any

import mss
import uvicorn
from fastapi import FastAPI, WebSocket, WebSocketDisconnect
from fastapi.responses import HTMLResponse, Response, StreamingResponse
from PIL import Image, ImageDraw

# ---------------------------------------------------------------------------
# Native Windows Input Engine (ctypes.windll.user32 — Zero External Deps)
# ---------------------------------------------------------------------------
user32 = ctypes.windll.user32
try:
    user32.SetProcessDPIAware()
except Exception:
    pass


class POINT(ctypes.Structure):
    _fields_ = [("x", ctypes.c_long), ("y", ctypes.c_long)]


class KEYBDINPUT(ctypes.Structure):
    _fields_ = [
        ("wVk", ctypes.c_ushort),
        ("wScan", ctypes.c_ushort),
        ("dwFlags", ctypes.c_ulong),
        ("time", ctypes.c_ulong),
        ("dwExtraInfo", ctypes.POINTER(ctypes.c_ulong)),
    ]


class _INPUT_UNION(ctypes.Union):
    _fields_ = [("ki", KEYBDINPUT)]


class INPUT(ctypes.Structure):
    _fields_ = [("type", ctypes.c_ulong), ("union", _INPUT_UNION)]


INPUT_KEYBOARD = 1
KEYEVENTF_KEYUP = 0x0002
KEYEVENTF_UNICODE = 0x0004

MOUSEEVENTF_LEFTDOWN = 0x0002
MOUSEEVENTF_LEFTUP = 0x0004
MOUSEEVENTF_RIGHTDOWN = 0x0008
MOUSEEVENTF_RIGHTUP = 0x0010
MOUSEEVENTF_WHEEL = 0x0800

VK_MAP: dict[str, int] = {
    "backspace": 0x08,
    "tab": 0x09,
    "enter": 0x0D,
    "shift": 0x10,
    "ctrl": 0x11,
    "alt": 0x12,
    "escape": 0x1B,
    "esc": 0x1B,
    "space": 0x20,
    "pageup": 0x21,
    "pagedown": 0x22,
    "end": 0x23,
    "home": 0x24,
    "left": 0x25,
    "up": 0x26,
    "right": 0x27,
    "down": 0x28,
    "delete": 0x2E,
    "win": 0x5B,
    "a": 0x41,
    "c": 0x43,
    "v": 0x56,
    "w": 0x57,
    "x": 0x58,
    "z": 0x5A,
    "f4": 0x73,
    "f5": 0x74,
}


def get_screen_size() -> tuple[int, int]:
    w = max(1, int(user32.GetSystemMetrics(0)))
    h = max(1, int(user32.GetSystemMetrics(1)))
    return w, h


def get_cursor_pos() -> tuple[int, int]:
    pt = POINT()
    user32.GetCursorPos(ctypes.byref(pt))
    return int(pt.x), int(pt.y)


def mouse_move_rel(dx: float, dy: float) -> tuple[int, int]:
    sw, sh = get_screen_size()
    cx, cy = get_cursor_pos()
    nx = max(0, min(sw - 1, int(round(cx + dx))))
    ny = max(0, min(sh - 1, int(round(cy + dy))))
    user32.SetCursorPos(nx, ny)
    return nx, ny


def mouse_move_abs(norm_x: float, norm_y: float) -> tuple[int, int]:
    sw, sh = get_screen_size()
    nx = max(0, min(sw - 1, int(round(norm_x * sw))))
    ny = max(0, min(sh - 1, int(round(norm_y * sh))))
    user32.SetCursorPos(nx, ny)
    return nx, ny


def mouse_click(button: str = "left") -> None:
    btn = button.lower().strip()
    if btn == "right":
        user32.mouse_event(MOUSEEVENTF_RIGHTDOWN, 0, 0, 0, 0)
        user32.mouse_event(MOUSEEVENTF_RIGHTUP, 0, 0, 0, 0)
    elif btn == "double":
        for _ in range(2):
            user32.mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0)
            user32.mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0)
            time.sleep(0.05)
    else:
        user32.mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, 0)
        user32.mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, 0)


def mouse_scroll(delta: int) -> None:
    user32.mouse_event(MOUSEEVENTF_WHEEL, 0, 0, int(delta), 0)


def send_vk(vk: int, keyup: bool = False) -> None:
    flags = KEYEVENTF_KEYUP if keyup else 0
    user32.keybd_event(vk, 0, flags, 0)


def press_key_combo(combo: str) -> None:
    parts = [p.strip().lower() for p in combo.split("+") if p.strip()]
    vks = [VK_MAP[p] for p in parts if p in VK_MAP]
    if not vks:
        return
    for vk in vks:
        send_vk(vk, False)
        time.sleep(0.015)
    for vk in reversed(vks):
        send_vk(vk, True)
        time.sleep(0.015)


def type_unicode_text(text: str) -> None:
    extra = ctypes.pointer(ctypes.c_ulong(0))
    for ch in text:
        if ch == "\n":
            press_key_combo("enter")
            continue
        code = ord(ch)
        inp_down = INPUT(type=INPUT_KEYBOARD, union=_INPUT_UNION(ki=KEYBDINPUT(0, code, KEYEVENTF_UNICODE, 0, extra)))
        inp_up = INPUT(type=INPUT_KEYBOARD, union=_INPUT_UNION(ki=KEYBDINPUT(0, code, KEYEVENTF_UNICODE | KEYEVENTF_KEYUP, 0, extra)))
        user32.SendInput(1, ctypes.byref(inp_down), ctypes.sizeof(INPUT))
        user32.SendInput(1, ctypes.byref(inp_up), ctypes.sizeof(INPUT))


# ---------------------------------------------------------------------------
# Voice Command Engine (Nepali / Roman-Nepali + English)
# ---------------------------------------------------------------------------
def execute_voice_command(raw_text: str) -> dict[str, Any]:
    text = (raw_text or "").strip()
    low = text.lower()
    if not low:
        return {"ok": False, "spoken": text, "action": "none", "detail": "Empty voice command"}

    # Step distance modifier (small vs normal vs far)
    step = 130
    if any(w in low for w in ("ali", "thorei", "thori", "little", "bit", "slow", "अलि", "थोरै")):
        step = 50
    elif any(w in low for w in ("dherai", "far", "fast", "full", "धेरै", "छिटो")):
        step = 280

    # Typing command: "type hello world" / "lekha hello" / "लेख ..."
    m_type = re.match(r"^(?:type|write|lekha|lekh|लेख|टाइप)\s+(.+)$", text, flags=re.IGNORECASE)
    if m_type:
        payload = m_type.group(1).strip()
        type_unicode_text(payload)
        return {"ok": True, "spoken": text, "action": "type", "detail": f"Typed: {payload}"}

    # Scroll commands
    if any(w in low for w in ("scroll up", "mathi scroll", "scroll mathi", "माथि स्क्रोल", "page up")):
        mouse_scroll(360)
        return {"ok": True, "spoken": text, "action": "scroll_up", "detail": "Scrolled Up"}
    if any(w in low for w in ("scroll down", "tala scroll", "scroll tala", "तल स्क्रोल", "page down")):
        mouse_scroll(-360)
        return {"ok": True, "spoken": text, "action": "scroll_down", "detail": "Scrolled Down"}

    # Click commands
    if any(w in low for w in ("double click", "duichoti", "dui choti", "दुई चोटी", "डबल क्लिक")):
        mouse_click("double")
        return {"ok": True, "spoken": text, "action": "double_click", "detail": "Double Clicked"}
    if any(w in low for w in ("right click", "daya click", "दायाँ क्लिक", "राइट क्लिक")):
        mouse_click("right")
        return {"ok": True, "spoken": text, "action": "right_click", "detail": "Right Clicked"}
    if any(w in low for w in ("click", "thicha", "thich", "dabau", "क्लिक", "थिच")):
        mouse_click("left")
        return {"ok": True, "spoken": text, "action": "left_click", "detail": "Left Clicked"}

    # Mouse movement commands (supports combined directions too!)
    dx, dy = 0, 0
    if any(w in low for w in ("left", "baya", "बायाँ", "लेफ्ट")):
        dx -= step
    if any(w in low for w in ("right", "daya", "दायाँ", "राइट")):
        dx += step
    if any(w in low for w in ("up", "mathi", "माथि", "अप")):
        dy -= step
    if any(w in low for w in ("down", "tala", "तल", "डाउन")):
        dy += step
    if dx != 0 or dy != 0:
        nx, ny = mouse_move_rel(dx, dy)
        return {"ok": True, "spoken": text, "action": "move", "detail": f"Moved mouse ({dx:+d}, {dy:+d}) -> ({nx}, {ny})"}

    # Keyboard shortcuts & special keys
    if any(w in low for w in ("enter", "इन्टर")):
        press_key_combo("enter")
        return {"ok": True, "spoken": text, "action": "key", "detail": "Pressed Enter"}
    if any(w in low for w in ("backspace", "delete", "metau", "मेटाउ")):
        press_key_combo("backspace")
        return {"ok": True, "spoken": text, "action": "key", "detail": "Pressed Backspace"}
    if any(w in low for w in ("escape", "esc", "cancel", "बन्द")):
        press_key_combo("escape")
        return {"ok": True, "spoken": text, "action": "key", "detail": "Pressed Escape"}
    if any(w in low for w in ("copy", "कपी")):
        press_key_combo("ctrl+c")
        return {"ok": True, "spoken": text, "action": "key", "detail": "Pressed Ctrl+C"}
    if any(w in low for w in ("paste", "पेस्ट")):
        press_key_combo("ctrl+v")
        return {"ok": True, "spoken": text, "action": "key", "detail": "Pressed Ctrl+V"}
    if any(w in low for w in ("undo", "अन्डु")):
        press_key_combo("ctrl+z")
        return {"ok": True, "spoken": text, "action": "key", "detail": "Pressed Ctrl+Z"}
    if any(w in low for w in ("switch window", "alt tab", "अर्को विन्डो")):
        press_key_combo("alt+tab")
        return {"ok": True, "spoken": text, "action": "key", "detail": "Pressed Alt+Tab"}
    if any(w in low for w in ("start menu", "windows", "विन्डोज")):
        press_key_combo("win")
        return {"ok": True, "spoken": text, "action": "key", "detail": "Pressed Windows Key"}

    return {"ok": False, "spoken": text, "action": "unknown", "detail": f"Unrecognized command: '{text}' (try: left, right, up, down, click gara, scroll down, type ...)"}


# ---------------------------------------------------------------------------
# Fast Live Screen Capture (MJPEG + Snapshot with Visible Live Cursor)
# ---------------------------------------------------------------------------
def capture_jpeg_frame(scale: float = 0.72, quality: int = 62) -> bytes:
    with mss.mss() as sct:
        mon = sct.monitors[1]
        raw = sct.grab(mon)
        img = Image.frombytes("RGB", raw.size, raw.bgra, "raw", "BGRX")
        sw, sh = raw.size
        cx, cy = get_cursor_pos()
        if scale < 0.99:
            nw, nh = max(320, int(sw * scale)), max(180, int(sh * scale))
            img = img.resize((nw, nh), Image.Resampling.BILINEAR)
            px = int((cx - mon["left"]) * scale)
            py = int((cy - mon["top"]) * scale)
        else:
            px = cx - mon["left"]
            py = cy - mon["top"]

        # Draw crisp cursor indicator so user always sees exact pointer position on phone
        draw = ImageDraw.Draw(img)
        r = 7
        draw.ellipse((px - r, py - r, px + r, py + r), outline=(56, 189, 248), width=3)
        draw.ellipse((px - 2, py - 2, px + 2, py + 2), fill=(255, 255, 255))

        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=quality, optimize=False)
        return buf.getvalue()


app = FastAPI(title="GREYSKULL PC Remote Host", version="2.7.0")


@app.get("/api/health")
async def api_health() -> dict[str, Any]:
    sw, sh = get_screen_size()
    cx, cy = get_cursor_pos()
    return {
        "ok": True,
        "host": socket.gethostname(),
        "screen": {"width": sw, "height": sh},
        "cursor": {"x": cx, "y": cy},
    }


@app.get("/frame.jpg")
async def api_frame(scale: float = 0.72, quality: int = 62) -> Response:
    jpg = await asyncio.to_thread(capture_jpeg_frame, scale, quality)
    return Response(content=jpg, media_type="image/jpeg", headers={"Cache-Control": "no-store"})


@app.get("/stream.mjpeg")
async def api_stream(fps: int = 12, scale: float = 0.72, quality: int = 60) -> StreamingResponse:
    delay = 1.0 / max(2, min(20, fps))

    async def gen():
        while True:
            t0 = time.perf_counter()
            try:
                jpg = await asyncio.to_thread(capture_jpeg_frame, scale, quality)
                yield (
                    b"--frame\r\n"
                    b"Content-Type: image/jpeg\r\n"
                    b"Content-Length: " + str(len(jpg)).encode() + b"\r\n\r\n"
                    + jpg + b"\r\n"
                )
            except Exception:
                await asyncio.sleep(0.25)
            elapsed = time.perf_counter() - t0
            if elapsed < delay:
                await asyncio.sleep(delay - elapsed)

    return StreamingResponse(gen(), media_type="multipart/x-mixed-replace; boundary=frame")


@app.post("/api/voice")
async def api_voice(payload: dict[str, Any]) -> dict[str, Any]:
    return await asyncio.to_thread(execute_voice_command, str(payload.get("text", "")))


@app.post("/api/input")
async def api_input(payload: dict[str, Any]) -> dict[str, Any]:
    return await asyncio.to_thread(_dispatch_input, payload)


def _dispatch_input(msg: dict[str, Any]) -> dict[str, Any]:
    t = str(msg.get("type", "")).lower()
    if t == "move_rel":
        nx, ny = mouse_move_rel(float(msg.get("dx", 0)), float(msg.get("dy", 0)))
        return {"ok": True, "x": nx, "y": ny}
    if t == "move_abs":
        nx, ny = mouse_move_abs(float(msg.get("nx", 0.5)), float(msg.get("ny", 0.5)))
        if msg.get("click"):
            mouse_click(str(msg.get("button", "left")))
        return {"ok": True, "x": nx, "y": ny}
    if t == "click":
        mouse_click(str(msg.get("button", "left")))
        return {"ok": True}
    if t == "scroll":
        mouse_scroll(int(msg.get("delta", 0)))
        return {"ok": True}
    if t == "type":
        type_unicode_text(str(msg.get("text", "")))
        return {"ok": True}
    if t == "key":
        press_key_combo(str(msg.get("key", "")))
        return {"ok": True}
    if t == "voice":
        return execute_voice_command(str(msg.get("text", "")))
    return {"ok": False, "error": f"Unknown input type: {t}"}


@app.websocket("/ws")
async def ws_control(ws: WebSocket) -> None:
    await ws.accept()
    try:
        while True:
            raw = await ws.receive_text()
            msg = json.loads(raw)
            res = await asyncio.to_thread(_dispatch_input, msg)
            if msg.get("type") == "voice":
                await ws.send_text(json.dumps(res))
    except WebSocketDisconnect:
        return
    except Exception:
        return


# ---------------------------------------------------------------------------
# Chrome-Remote-Desktop-Style Web UI (Live Screen + Transparent Touch Layer + KB Toggle + Voice)
# ---------------------------------------------------------------------------
CLIENT_HTML = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
<title>GREYSKULL Remote Desktop</title>
<style>
  * { box-sizing: border-box; user-select: none; -webkit-user-select: none; -webkit-tap-highlight-color: transparent; }
  html, body { margin: 0; padding: 0; width: 100%; height: 100%; overflow: hidden; background: #070b12; color: #f8fafc; font-family: system-ui, -apple-system, sans-serif; }
  #stage { position: relative; width: 100vw; height: 100vh; display: flex; align-items: center; justify-content: center; background: #000; }
  #screen { max-width: 100%; max-height: 100%; width: 100%; height: 100%; object-fit: contain; pointer-events: none; display: block; }
  /* Transparent Touch / Trackpad Overlay Layer right on top of the live screen */
  #touchLayer { position: absolute; inset: 0; z-index: 10; touch-action: none; }
  #hud { position: fixed; top: 8px; left: 50%; transform: translateX(-50%); z-index: 30; display: flex; gap: 6px; padding: 6px 10px;
         background: rgba(15, 23, 42, 0.86); border: 1px solid #334155; border-radius: 999px; backdrop-filter: blur(8px); flex-wrap: nowrap; max-width: 96vw; overflow-x: auto; }
  .pill { border: 1px solid #334155; background: #1e293b; color: #e2e8f0; border-radius: 999px; padding: 5px 11px; font-size: 12px; font-weight: 600; white-space: nowrap; cursor: pointer; }
  .pill.active { background: #2563eb; border-color: #60a5fa; color: #fff; }
  .pill.voice-on { background: #dc2626; border-color: #f87171; color: #fff; }
  #kbBar { position: fixed; bottom: 0; left: 0; right: 0; z-index: 35; background: rgba(15, 23, 42, 0.95); border-top: 1px solid #334155;
           padding: 8px; display: none; flex-direction: column; gap: 6px; }
  #kbBar.show { display: flex; }
  #kbKeys { display: flex; gap: 6px; overflow-x: auto; }
  #kbInputRow { display: flex; gap: 6px; }
  #kbInput { flex: 1; background: #0b1120; color: #fff; border: 1px solid #334155; border-radius: 8px; padding: 8px 10px; font-size: 14px; }
  #toast { position: fixed; bottom: 64px; left: 50%; transform: translateX(-50%); z-index: 40; background: rgba(15, 23, 42, 0.92);
           border: 1px solid #38bdf8; color: #e0f2fe; padding: 6px 14px; border-radius: 999px; font-size: 12px; opacity: 0; transition: opacity .2s; pointer-events: none; }
  #toast.show { opacity: 1; }
</style>
</head>
<body>
<div id="stage">
  <img id="screen" src="/stream.mjpeg?fps=12&scale=0.72&quality=60" alt="Live PC Screen" />
  <div id="touchLayer"></div>
</div>

<div id="hud">
  <button id="modeBtn" class="pill active">Touch: Trackpad</button>
  <button id="kbToggleBtn" class="pill">Keyboard: OFF</button>
  <button id="voiceBtn" class="pill">Voice: OFF</button>
  <button id="rClickBtn" class="pill">Right Click</button>
  <button id="hideHudBtn" class="pill">Hide</button>
</div>

<div id="kbBar">
  <div id="kbKeys">
    <button class="pill" data-k="escape">Esc</button>
    <button class="pill" data-k="tab">Tab</button>
    <button class="pill" data-k="win">Win</button>
    <button class="pill" data-k="ctrl+c">Ctrl+C</button>
    <button class="pill" data-k="ctrl+v">Ctrl+V</button>
    <button class="pill" data-k="ctrl+z">Undo</button>
    <button class="pill" data-k="alt+tab">Alt+Tab</button>
    <button class="pill" data-k="left">←</button>
    <button class="pill" data-k="up">↑</button>
    <button class="pill" data-k="down">↓</button>
    <button class="pill" data-k="right">→</button>
    <button class="pill" data-k="backspace">⌫</button>
    <button class="pill" data-k="enter">Enter</button>
  </div>
  <div id="kbInputRow">
    <input id="kbInput" type="text" placeholder="Type text to send to PC..." autocomplete="off" />
    <button id="kbSendBtn" class="pill active">Send</button>
  </div>
</div>

<div id="toast"></div>

<script>
(() => {
  const screenImg = document.getElementById("screen");
  const touchLayer = document.getElementById("touchLayer");
  const modeBtn = document.getElementById("modeBtn");
  const kbToggleBtn = document.getElementById("kbToggleBtn");
  const kbBar = document.getElementById("kbBar");
  const kbInput = document.getElementById("kbInput");
  const kbSendBtn = document.getElementById("kbSendBtn");
  const voiceBtn = document.getElementById("voiceBtn");
  const rClickBtn = document.getElementById("rClickBtn");
  const hideHudBtn = document.getElementById("hideHudBtn");
  const hud = document.getElementById("hud");
  const toastEl = document.getElementById("toast");

  let mode = "trackpad"; // "trackpad" | "direct"
  let ws = null;
  let toastTimer = null;

  function toast(msg) {
    toastEl.textContent = msg;
    toastEl.classList.add("show");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => toastEl.classList.remove("show"), 2000);
  }

  function connectWs() {
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    ws = new WebSocket(`${proto}//${location.host}/ws`);
    ws.onopen = () => toast("Connected to GREYSKULL PC");
    ws.onmessage = (e) => {
      try {
        const d = JSON.parse(e.data);
        if (d.detail) toast("Voice: " + d.detail);
      } catch (_e) {}
    };
    ws.onclose = () => setTimeout(connectWs, 1500);
  }
  connectWs();

  function send(msg) {
    if (ws && ws.readyState === 1) {
      ws.send(JSON.stringify(msg));
    } else {
      fetch("/api/input", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(msg) }).catch(() => {});
    }
  }

  // Transparent Touch / Trackpad Overlay Logic
  let lastX = 0, lastY = 0, moved = 0, startTime = 0, twoFinger = false, lastTwoY = 0;

  function getImageRect() {
    const r = screenImg.getBoundingClientRect();
    const natW = screenImg.naturalWidth || 16, natH = screenImg.naturalHeight || 9;
    const scale = Math.min(r.width / natW, r.height / natH);
    const w = natW * scale, h = natH * scale;
    return { left: r.left + (r.width - w) / 2, top: r.top + (r.height - h) / 2, width: w, height: h };
  }

  touchLayer.addEventListener("touchstart", (e) => {
    e.preventDefault();
    startTime = Date.now();
    moved = 0;
    if (e.touches.length === 2) {
      twoFinger = true;
      lastTwoY = (e.touches[0].clientY + e.touches[1].clientY) / 2;
      return;
    }
    twoFinger = false;
    lastX = e.touches[0].clientX;
    lastY = e.touches[0].clientY;
  }, { passive: false });

  touchLayer.addEventListener("touchmove", (e) => {
    e.preventDefault();
    if (e.touches.length === 2) {
      const cy = (e.touches[0].clientY + e.touches[1].clientY) / 2;
      const dy = cy - lastTwoY;
      lastTwoY = cy;
      if (Math.abs(dy) > 4) send({ type: "scroll", delta: Math.round(dy * 6) });
      moved += Math.abs(dy);
      return;
    }
    if (mode === "trackpad" && e.touches.length === 1) {
      const cx = e.touches[0].clientX, cy = e.touches[0].clientY;
      const dx = (cx - lastX) * 1.9, dy = (cy - lastY) * 1.9;
      lastX = cx; lastY = cy;
      moved += Math.hypot(dx, dy);
      send({ type: "move_rel", dx, dy });
    }
  }, { passive: false });

  touchLayer.addEventListener("touchend", (e) => {
    e.preventDefault();
    if (twoFinger && moved < 20) {
      send({ type: "click", button: "right" });
      toast("Right Click");
      twoFinger = false;
      return;
    }
    if (mode === "direct" && e.changedTouches.length === 1) {
      const t = e.changedTouches[0];
      const box = getImageRect();
      const nx = Math.max(0, Math.min(1, (t.clientX - box.left) / Math.max(1, box.width)));
      const ny = Math.max(0, Math.min(1, (t.clientY - box.top) / Math.max(1, box.height)));
      send({ type: "move_abs", nx, ny, click: true, button: "left" });
    } else if (mode === "trackpad" && moved < 14 && (Date.now() - startTime) < 350) {
      send({ type: "click", button: "left" });
    }
  }, { passive: false });

  modeBtn.addEventListener("click", () => {
    mode = mode === "trackpad" ? "direct" : "trackpad";
    modeBtn.textContent = mode === "trackpad" ? "Touch: Trackpad" : "Touch: Direct";
    toast(mode === "trackpad" ? "Trackpad Mode: Drag to move, Tap to click" : "Direct Touch Mode: Tap exact spot on screen");
  });

  function toggleKeyboard(force) {
    const show = typeof force === "boolean" ? force : !kbBar.classList.contains("show");
    kbBar.classList.toggle("show", show);
    kbToggleBtn.classList.toggle("active", show);
    kbToggleBtn.textContent = show ? "Keyboard: ON" : "Keyboard: OFF";
    if (show) setTimeout(() => kbInput.focus(), 60);
    else kbInput.blur();
  }
  kbToggleBtn.addEventListener("click", () => toggleKeyboard());

  kbSendBtn.addEventListener("click", () => {
    const val = kbInput.value;
    if (val) { send({ type: "type", text: val }); kbInput.value = ""; }
  });
  kbInput.addEventListener("keydown", (e) => {
    if (e.key === "Enter") {
      e.preventDefault();
      if (kbInput.value) { send({ type: "type", text: kbInput.value }); kbInput.value = ""; }
      else send({ type: "key", key: "enter" });
    } else if (e.key === "Backspace" && !kbInput.value) {
      send({ type: "key", key: "backspace" });
    }
  });
  document.querySelectorAll("#kbKeys [data-k]").forEach((b) => {
    b.addEventListener("click", () => send({ type: "key", key: b.dataset.k }));
  });
  rClickBtn.addEventListener("click", () => send({ type: "click", button: "right" }));
  hideHudBtn.addEventListener("click", () => { hud.style.display = "none"; toast("Use Android Menu bar to restore"); });

  // Bridge hooks for Android Native Wrapper (v2.7 Voice, Trackpad & Keyboard)
  window.greyskullVoiceCommand = (text) => {
    send({ type: "voice", text });
    toast("Voice: " + text);
  };
  window.greyskullToggleKeyboard = (force) => toggleKeyboard(force);
  window.greyskullSetTouchMode = (m) => {
    mode = m === "direct" ? "direct" : "trackpad";
    modeBtn.textContent = mode === "trackpad" ? "Touch: Trackpad" : "Touch: Direct";
  };
  window.addEventListener("greyskull-mouse-move", (e) => {
    if (e.detail) send({ type: "move_rel", dx: e.detail.dx * 1.8, dy: e.detail.dy * 1.8 });
  });
  window.addEventListener("greyskull-mouse-click", (e) => {
    send({ type: "click", button: (e.detail && e.detail.button) || "left" });
  });

  // Web Speech API fallback when opened in normal mobile Chrome
  let rec = null, voiceOn = false;
  voiceBtn.addEventListener("click", () => {
    const SR = window.SpeechRecognition || window.webkitSpeechRecognition;
    if (!SR) { toast("Use the Android app's Voice button for native mic!"); return; }
    if (voiceOn && rec) { voiceOn = false; rec.stop(); voiceBtn.textContent = "Voice: OFF"; voiceBtn.classList.remove("voice-on"); return; }
    rec = new SR();
    rec.continuous = true;
    rec.interimResults = false;
    rec.lang = "en-US";
    rec.onresult = (ev) => {
      const spoken = ev.results[ev.results.length - 1][0].transcript;
      window.greyskullVoiceCommand(spoken);
    };
    rec.onend = () => { if (voiceOn) try { rec.start(); } catch (_e) {} };
    voiceOn = true;
    rec.start();
    voiceBtn.textContent = "Voice: ON";
    voiceBtn.classList.add("voice-on");
    toast("Listening: say 'mouse left tira', 'right', 'click gara'...");
  });
})();
</script>
</body>
</html>
"""


@app.get("/", response_class=HTMLResponse)
async def index() -> HTMLResponse:
    return HTMLResponse(CLIENT_HTML)


if __name__ == "__main__":
    uvicorn.run(app, host="0.0.0.0", port=8765, log_level="info")
