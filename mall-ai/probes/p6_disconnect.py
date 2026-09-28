"""A1 探针⑥（免费，本批判据③的那一格）：SSE 断连信号在**真 uvicorn + 真 FastAPI** 上从哪一条通道来。

背景：前端 FA0 那轮在 Node/mock 上实测过「`req.on('close')` 从不触发，只有 `res.on('close')`」
（反哺 B-F8）。Python 侧对应的三种可能机制谁也没量过：
1. `await request.is_disconnected()` 轮询；
2. 生成器被 `aclose()` ⇒ 抛 `GeneratorExit`；
3. uvicorn 把响应任务取消 ⇒ 抛 `asyncio.CancelledError`。

本探针把三条通道各挂一个旗标，用**裸 socket** 发一次 HTTP 请求、读两帧后立刻 RST，
然后读回服务端到底看见哪一种、停在第几帧。`app/main.py` 的断连分支照这份读数写。

用法：`mall-ai/.venv/Scripts/python.exe mall-ai/probes/p6_disconnect.py`
"""

from __future__ import annotations

import asyncio
import socket
import struct
import sys
import threading
import time

import uvicorn
from fastapi import FastAPI, Request
from fastapi.responses import StreamingResponse

PORT = 8791
TOTAL_FRAMES = 40
FRAME_GAP_S = 0.05

observed = {
    "frames_sent": 0,
    "is_disconnected_at": -1,
    "generator_exit": False,
    "cancelled": False,
    "ran_to_completion": False,
    "finally_ran": False,
}

app = FastAPI()


@app.get("/slow")
async def slow(request: Request):
    async def gen():
        try:
            for i in range(TOTAL_FRAMES):
                if await request.is_disconnected():
                    observed["is_disconnected_at"] = i
                    return
                observed["frames_sent"] += 1
                yield f"data: {i}\n\n"
                await asyncio.sleep(FRAME_GAP_S)
            observed["ran_to_completion"] = True
        except GeneratorExit:
            observed["generator_exit"] = True
            raise
        except asyncio.CancelledError:
            observed["cancelled"] = True
            raise
        finally:
            observed["finally_ran"] = True

    return StreamingResponse(gen(), media_type="text/event-stream")


def abort_after_two_frames() -> int:
    """裸 socket 发请求、读两帧、然后带 SO_LINGER(0) 关闭 ⇒ 真 RST，等价于浏览器点「停止」。"""
    s = socket.create_connection(("127.0.0.1", PORT), timeout=10)
    s.sendall(b"GET /slow HTTP/1.1\r\nHost: 127.0.0.1\r\nAccept: text/event-stream\r\n\r\n")
    got = b""
    deadline = time.monotonic() + 10
    frames = 0
    while time.monotonic() < deadline and frames < 2:
        chunk = s.recv(4096)
        if not chunk:
            break
        got += chunk
        frames = got.count(b"data:") - 1  # 最后一帧可能不完整，减一
    # 强制 RST：linger l_onoff=1, l_linger=0
    s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
    s.close()
    return frames


def main() -> int:
    config = uvicorn.Config(app, host="127.0.0.1", port=PORT, log_level="warning")
    server = uvicorn.Server(config)
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    for _ in range(80):
        if server.started:
            break
        time.sleep(0.1)
    else:
        print("P6 FAIL：uvicorn 没起来")
        return 1

    got_frames = abort_after_two_frames()
    # 断连后服务端最多还会走 (TOTAL_FRAMES × gap) 才自然结束；等它落定
    time.sleep(TOTAL_FRAMES * FRAME_GAP_S + 1.5)
    server.should_exit = True
    time.sleep(0.8)

    print(f"客户端读到帧数={got_frames}（故意在第 2 帧后 RST）")
    print(f"服务端读数={observed}")
    stopped_early = observed["frames_sent"] < TOTAL_FRAMES
    signal_seen = (observed["is_disconnected_at"] >= 0 or observed["generator_exit"]
                   or observed["cancelled"])
    print()
    print(f"通道判定：is_disconnected 轮询={observed['is_disconnected_at']} "
          f"GeneratorExit={observed['generator_exit']} CancelledError={observed['cancelled']}")
    print(f"生成器确实提前停了={stopped_early} / finally 跑到了={observed['finally_ran']}")
    if not (stopped_early and signal_seen):
        print("P6 FAIL：客户端已经断了，服务端却把 40 帧全发完 —— 断连根本没传进来，"
              "那 app/main.py 里的断连分支就是恒不成立的死码")
        return 1
    print("P6 PASS：断连信号可观测。写进 main.py 的机制 = "
          + ("is_disconnected 轮询" if observed["is_disconnected_at"] >= 0 else "异常通道"))
    return 0


if __name__ == "__main__":
    sys.exit(main())
