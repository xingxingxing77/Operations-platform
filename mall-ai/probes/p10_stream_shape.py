"""一发诊断：把流式响应里 delta 的**字段形状**抓出来（`stream_text` 只看 `content`，思考型模型可能不吃这一份）。

闸：1 发、max_tokens=200（48 那一发把预算吃光在推理上 ⇒ 0 字可见，这条要证的就是"字到底在哪个字段"）。
"""
from __future__ import annotations

import asyncio
import sys
from collections import Counter

from openai import AsyncOpenAI

from app.config import load_settings


async def main() -> int:
    s = load_settings()
    base = sys.argv[1] if len(sys.argv) > 1 else 'https://api.stepfun.com/v1'
    client = AsyncOpenAI(base_url=base, api_key=s.llm_api_key, timeout=90.0)
    print(f'base={base} model={s.llm_model} 闸：发数=1 max_tokens=200')
    stream = await client.chat.completions.create(
        model=s.llm_model, messages=[{'role': 'user', 'content': '用一句话说明你能做什么'}],
        stream=True, max_tokens=200)
    fields = Counter()
    content_chars = 0
    reasoning_chars = 0
    finish = None
    usage = None
    async for chunk in stream:
        if getattr(chunk, 'usage', None):
            usage = chunk.usage.model_dump() if hasattr(chunk.usage, 'model_dump') else dict(chunk.usage)
        for choice in getattr(chunk, 'choices', []) or []:
            delta = choice.delta
            for name, val in (delta.model_dump() if hasattr(delta, 'model_dump') else {}).items():
                if val:
                    fields[name] += 1
            content_chars += len(getattr(delta, 'content', None) or '')
            reasoning_chars += len(getattr(delta, 'reasoning_content', None) or '')
            if choice.finish_reason:
                finish = choice.finish_reason
    print('delta 非空字段计数 =', dict(fields))
    print(f'content 字符数={content_chars} | reasoning_content 字符数={reasoning_chars} | finish_reason={finish}')
    print('usage =', usage)
    print('结论候选：', 'reasoning 吃满闸 ⇒ 内容字段是空的（stream_text 要透 reasoning 或调大 max_tokens）'
          if content_chars == 0 and reasoning_chars else 'content 有字 ⇒ stream_text 形状可用')
    return 0


if __name__ == '__main__':
    sys.exit(asyncio.run(main()))
