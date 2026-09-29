"""批66 模型侧那一格的最小真调用：**总量闸三件先落盘再发第一枪**。

闸：发数上限 1 / 单发 `max_tokens=48` / 发完再判（本脚本发一次就退出，不存在第二发路径）。
值不落盘：key 只从 Nacos 取，不打印。
"""
from __future__ import annotations

import asyncio
import sys
import time
from collections import Counter

from app.config import load_settings
from app.llm import LlmStream

MAX_CALLS = 1
MAX_TOKENS = 240  # 48 那一发实测被 reasoning 吃满 ⇒ content 空（见 p10 诊断）


async def main() -> int:
    settings = load_settings()
    if len(sys.argv) > 1:                      # 判别用：argv 覆盖基址（不改 Nacos，先看哪边能用）
        from dataclasses import replace
        settings = replace(settings, llm_base_url=sys.argv[1])
    print(f'base_url={settings.llm_base_url} model={settings.llm_model} '
          f'apiKeyLength={len(settings.llm_api_key)}（值不打印）')
    calls = Counter()

    # 🔴 闸数的是**请求数**，不是 chunk 数（上一版在 async-for 里 += 1 ⇒ 一发回 2 个 chunk 就报"超闸"，
    #    那是把限流写成了"内容越长越像违规"，真拿它当花费上限会误判）
    llm = LlmStream(settings)
    messages = [{'role': 'user', 'content': '只回三个字：你好吗'}]
    t0 = time.time()
    first_at = None
    pieces = []
    calls['chat'] += 1          # 一发请求 = 一个计数
    async for piece in llm.stream_text(messages, max_tokens=MAX_TOKENS):
        if first_at is None:
            first_at = time.time() - t0
        pieces.append(piece)
    text = ''.join(pieces)
    total = time.time() - t0
    print(f'闸：发数上限={MAX_CALLS} 单发 max_tokens={MAX_TOKENS} 发后实测发数={calls["chat"]}')
    print(f'首字延迟={first_at if first_at is None else round(first_at, 2)} s 总耗时={round(total, 2)} s '
          f'收到字符数={len(text)}')
    print(f'内容（截 60 字）={text[:60]!r}')
    print('超闸了吗 =', calls['chat'] > MAX_CALLS, '（超了本脚本会拒绝再发；这里只发一次）')
    print('⚠️ usage 没拿到：`stream_text` 只 yield 文本、不把 usage 透出来 ⇒ 成本分账（M7 验收项）需要它，已登记为缺口')
    return 0 if text else 1


if __name__ == '__main__':
    sys.exit(asyncio.run(main()))
