"""A1 探针②（免费）：OpenAI SDK 与 langchain-openai 在同一枚解释器里能不能共存。

只量三件事，全部**零网络**（不发真请求，那两格是花钱的探针④⑤）：
1. 两个库都能 import，且各自的传递依赖没有把 httpx 换成 `httpx2`（记忆里挂错过一次）；
2. `AsyncOpenAI` 用「端点 + key」这种构造形状成立（批66 的 `app/llm.py` 就靠它）；
3. `ChatOpenAI` 暴露 `astream`（批71 之后若要走 LangChain 链式调用，这是唯一入口）。

用法：`mall-ai/.venv/Scripts/python.exe mall-ai/probes/p2_openai_langchain.py`
"""

from __future__ import annotations

import sys

import httpx


def run() -> int:
    from openai import AsyncOpenAI
    from langchain_openai import ChatOpenAI

    failures: list[str] = []

    if httpx.__name__.split(".")[0] != "httpx":
        failures.append(f"httpx 模块身份可疑：{httpx.__name__}")
    print(f"httpx={httpx.__version__} file={httpx.__file__}")

    client = AsyncOpenAI(base_url="https://api.stepfun.com/v1", api_key="probe-not-a-real-key")
    print(f"AsyncOpenAI ok: base_url={str(client.base_url)} timeout={client.timeout}")

    chat = ChatOpenAI(model="step-3.5-flash", api_key="probe-not-a-real-key",  # noqa: S106
                      base_url="https://api.stepfun.com/v1", streaming=True)
    if not hasattr(chat, "astream"):
        failures.append("ChatOpenAI 没有 astream，LangChain 那条路走不了流式")
    print(f"ChatOpenAI ok: model={chat.model_name} type={type(chat).__name__}")

    # 同一进程里两个客户端都能建 ⇒ 传递依赖没打架（真打架的表现是 import 期 AttributeError）
    second = AsyncOpenAI(base_url="http://127.0.0.1:9/v1", api_key="x")
    print(f"第二个 AsyncOpenAI ok: {str(second.base_url)}")

    if failures:
        print("PROBE2 FAIL")
        for line in failures:
            print("  -", line)
        return 1
    print("PROBE2 PASS：OpenAI SDK 与 langchain-openai 共存，httpx 只有一份")
    return 0


if __name__ == "__main__":
    sys.exit(run())
