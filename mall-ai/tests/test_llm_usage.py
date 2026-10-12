"""`LlmStream` 的契约判据：`usage` 要接住（M7 分账的原料）、`finish_reason` 要接住（TB3 失败分流的原料）、
`reasoning_content` 不外露。

用假客户端把「最后一个块带 usage」「收尾块带 finish_reason」「思考内容走 reasoning_content」这几种形状喂进
**生产代码路径**（形状本身是探针 p10 / TB1 从 StepFun 真流里抓到的：
`{role:88, reasoning:70, reasoning_content:70, content:18}`、`finish_reason=length` 且 `completion_tokens` 恰等于上限）。
"""

from __future__ import annotations

import asyncio
from types import SimpleNamespace

import pytest

from app.config import Settings
from app.llm import LlmStream


def _settings() -> Settings:
    return Settings(llm_base_url='http://example.invalid/v1', llm_model='step-3.5-flash',
                    llm_api_key='not-a-real-key', internal_token='t', portal_base_url='http://example.invalid')


class _FakeStream:
    def __init__(self, chunks):
        self._chunks = chunks
        self.closed = False

    def __aiter__(self):
        return self

    async def __anext__(self):
        if not self._chunks:
            raise StopAsyncIteration
        return self._chunks.pop(0)

    async def close(self):
        self.closed = True


class _FakeCompletions:
    def __init__(self, chunks):
        self.chunks = chunks
        self.calls: list[dict] = []
        self.streams: list[_FakeStream] = []

    async def create(self, **kwargs):
        self.calls.append(kwargs)
        # 🔴 **不复制** chunks ⇒ 队列在两次调用之间是耗竭的：第二发天然是"服务端没回 usage"那一档。
        #    （复制的写法我第一版就是这么错的：两发拿到同一份含 usage 的块 ⇒ 那条阴性对照恒真）
        stream = _FakeStream(self.chunks)
        self.streams.append(stream)
        return stream


def _llm_with(chunks) -> tuple[LlmStream, _FakeCompletions]:
    llm = LlmStream(_settings())
    completions = _FakeCompletions(chunks)
    llm._client = SimpleNamespace(chat=SimpleNamespace(completions=completions))
    return llm, completions


def _content(text: str) -> SimpleNamespace:
    return SimpleNamespace(choices=[SimpleNamespace(delta=SimpleNamespace(content=text), finish_reason=None)],
                           usage=None)


def _with_usage(prompt: int, completion: int, total: int) -> SimpleNamespace:
    return SimpleNamespace(choices=[], usage=SimpleNamespace(
        prompt_tokens=prompt, completion_tokens=completion, total_tokens=total,
        model_dump=lambda: {'prompt_tokens': prompt, 'completion_tokens': completion, 'total_tokens': total}))


def _finish(reason: str) -> SimpleNamespace:
    """收尾块：`finish_reason` 非空、delta 里没有 content（真实流就是这个形状）。"""
    return SimpleNamespace(choices=[SimpleNamespace(delta=SimpleNamespace(content=None), finish_reason=reason)],
                           usage=None)


# ---------- usage 接住 ----------

async def test_usage_from_last_chunk_is_captured():
    llm, _ = _llm_with([_content('你'), _content('好'), _with_usage(17, 164, 181)])
    out = [piece async for piece in llm.stream_text([{'role': 'user', 'content': 'hi'}])]
    assert ''.join(out) == '你好'
    assert llm.last_usage == {'prompt_tokens': 17, 'completion_tokens': 164, 'total_tokens': 181}


async def test_usage_does_not_bleed_into_next_request():
    """🔴 阴性对照：**同一个实例**连发两发，第二发服务端没回 usage ⇒ 必须是 None。
    不置空的话会把上一发的数记到这一发头上（分账虚增），所以这条测的是 `self.last_usage = None` 那一行。
    """
    llm, _ = _llm_with([_content('a'), _with_usage(1, 2, 3)])
    async for _ in llm.stream_text([{'role': 'user', 'content': 'x'}]):
        pass
    assert llm.last_usage == {'prompt_tokens': 1, 'completion_tokens': 2, 'total_tokens': 3}

    async for _ in llm.stream_text([{'role': 'user', 'content': 'y'}]):   # 同实例、这一发无 usage
        pass
    assert llm.last_usage is None


async def test_stream_with_no_usage_keeps_last_usage_none_on_fresh_instance():
    llm, _ = _llm_with([_content('只回一个字')])
    async for _ in llm.stream_text([{'role': 'user', 'content': 'z'}]):
        pass
    assert llm.last_usage is None


# ---------- 并发隔离（批116） ----------


async def test_concurrent_streams_do_not_bleed_usage_across_tasks():
    """🔴 同一枚 `LlmStream` 被并发请求共用（`app.state.llm` 全进程一枚）⇒ usage 必须**按任务隔离**。

    旧写法把 usage 存在普通实例字段上：B 的写入会覆盖 A 的，A 收尾时读到的是 **B 的账**（串账）。
    交错是**排定**的（事件门），⛔ 不靠 sleep 撞运气：
    ① A 先走（写出自己的 usage）→ ② B 才开始（写出自己的 usage）→ ③ A 才收尾读账。
    在这个顺序下旧码必红：A 读到的会是 B 的 7/8/15。
    """
    llm = LlmStream(_settings())
    ev_a_written = asyncio.Event()      # A 的 usage 已随块发出
    ev_b_written = asyncio.Event()      # B 的流已收尾（它的 usage 写入在此前已发生）

    class AStream:
        def __init__(self):
            self._queue = [_content('a1'), _with_usage(1, 1, 2)]

        def __aiter__(self):
            return self

        async def __anext__(self):
            if self._queue:
                chunk = self._queue.pop(0)
                if not self._queue:                     # 正在发的是"最后一个块"（usage 块）
                    ev_a_written.set()
                return chunk
            await ev_b_written.wait()                   # 🔴 A 的收尾**压在 B 写完之后**（这就是串账窗口）
            raise StopAsyncIteration

        async def close(self):
            pass

    class BStream:
        def __init__(self):
            self._queue = [_content('b1'), _with_usage(7, 8, 15)]
            self._started = False

        def __aiter__(self):
            return self

        async def __anext__(self):
            if not self._started:                       # 🔴 首取就等（⛔ 不是"等空了再等"——那会让 b1 抢跑）
                self._started = True
                await ev_a_written.wait()               # B 等 A 先把 usage 写出来才开始
            if self._queue:
                return self._queue.pop(0)
            ev_b_written.set()
            raise StopAsyncIteration

        async def close(self):
            pass

    class Completions:
        def __init__(self):
            self._streams = [AStream(), BStream()]

        async def create(self, **kwargs):
            return self._streams.pop(0)

    llm._client = SimpleNamespace(chat=SimpleNamespace(completions=Completions()))
    seen: dict[str, dict | None] = {}

    async def run(tag: str) -> None:
        async for _ in llm.stream_text([{'role': 'user', 'content': tag}]):
            pass
        seen[tag] = llm.last_usage

    await asyncio.gather(run('a'), run('b'))            # 同一枚实例、两条并发任务
    assert seen['a'] == {'prompt_tokens': 1, 'completion_tokens': 1, 'total_tokens': 2}, \
        f"A 读到了别人的账：{seen['a']}"
    assert seen['b'] == {'prompt_tokens': 7, 'completion_tokens': 8, 'total_tokens': 15}


# ---------- reasoning_content 不外露 ----------

async def test_reasoning_content_is_never_yielded():
    """思考内容走 `delta.reasoning_content`（p10 现证），按 §2 契约**不进 SSE 帧**。"""
    reasoning = SimpleNamespace(choices=[SimpleNamespace(
        delta=SimpleNamespace(content=None, reasoning_content='我在想该说什么'), finish_reason=None)], usage=None)
    llm, _ = _llm_with([reasoning, _content('答')])
    out = [piece async for piece in llm.stream_text([{'role': 'user', 'content': 'q'}])]
    assert out == ['答']                            # 🔴 只该看见 content
    assert all('在想' not in piece for piece in out)


# ---------- max_tokens 闸 ----------

async def test_max_tokens_only_sent_when_given():
    llm, completions = _llm_with([_content('a')])
    async for _ in llm.stream_text([{'role': 'user', 'content': 'q'}]):
        pass
    assert 'max_tokens' not in completions.calls[0]

    async for _ in llm.stream_text([{'role': 'user', 'content': 'q'}], max_tokens=240):
        pass
    assert completions.calls[1]['max_tokens'] == 240
    assert completions.calls[1]['stream'] is True


# ---------- finish_reason 接住（批314·TB3） ----------


async def test_finish_reason_is_captured_and_does_not_bleed_into_next_request():
    """`finish_reason` 要接住（TB3 失败分流的原料：`length` = 被预算截断），且与 usage 同规矩**不残留**。

    第二发（chunks 已耗竭 = 服务端什么都没回）必须回到 `None` —— 不置空的话，
    上一发的 `"length"` 会把这一发误判成 A 类（截断），触发一次白加的预算重发。
    """
    llm, _ = _llm_with([_content('你'), _finish('length')])
    async for _ in llm.stream_text([{'role': 'user', 'content': 'x'}]):
        pass
    assert llm.last_finish_reason == 'length'

    async for _ in llm.stream_text([{'role': 'user', 'content': 'y'}]):   # 同实例、这一发没回收尾块
        pass
    assert llm.last_finish_reason is None


async def test_upstream_stream_closed_when_consumer_abandons():
    """客户端中途走（`main.py` 的 `finally: await agen.aclose()`）⇒ 上游流必须被关掉，否则连接泄漏。"""
    llm, completions = _llm_with([_content('a'), _content('b')])
    agen = llm.stream_text([{'role': 'user', 'content': 'q'}])
    assert await agen.__anext__() == 'a'
    assert completions.streams[0].closed is False       # 还在读，不该已关
    await agen.aclose()
    assert completions.streams[0].closed is True
