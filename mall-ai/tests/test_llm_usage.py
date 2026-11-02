"""LlmStream 的流式响应契约测试：usage 与 finish_reason 必须被接住，reasoning_content 不外露。

usage 是成本记账的数据来源，finish_reason 是失败分流的依据。
假客户端把几种真实流形状喂进生产代码路径：最后一个块带 usage、收尾块带 finish_reason、
思考内容走 reasoning_content。这些形状取自对接 StepFun 真实接口的抓包结果
（如 finish_reason=length 且 completion_tokens 恰好等于 max_tokens 上限）。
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
        # 这里故意不复制 chunks：队列在两次调用之间是耗尽的，第二发天然对应「服务端没回 usage」的情况。
        # 若复制，两发会拿到同一份含 usage 的块，第二条测试的对照就永远成立、失去意义。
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
    """构造收尾块：finish_reason 非空、delta 里没有 content，与真实流的形状一致。"""
    return SimpleNamespace(choices=[SimpleNamespace(delta=SimpleNamespace(content=None), finish_reason=reason)],
                           usage=None)


# ---------- usage 接住 ----------

async def test_usage_from_last_chunk_is_captured():
    llm, _ = _llm_with([_content('你'), _content('好'), _with_usage(17, 164, 181)])
    out = [piece async for piece in llm.stream_text([{'role': 'user', 'content': 'hi'}])]
    assert ''.join(out) == '你好'
    assert llm.last_usage == {'prompt_tokens': 17, 'completion_tokens': 164, 'total_tokens': 181}


async def test_usage_does_not_bleed_into_next_request():
    """对照用例：同一个实例连发两次，第二次服务端没回 usage，last_usage 必须是 None。
    若不每次请求前清空，上一发的数字会被记到这一发头上，成本记账虚增。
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


# ---------- usage 按并发任务隔离 ----------


async def test_concurrent_streams_do_not_bleed_usage_across_tasks():
    """同一个 LlmStream 实例会被并发请求共用（app.state.llm 全进程只有一个），usage 必须按任务隔离。

    旧实现把 usage 存在普通实例字段上：B 的写入覆盖 A 的，A 结束时读到的是 B 的数字（串账）。
    测试用事件把两个任务的交错顺序排定，不靠 sleep 碰运气：
    A 先写出自己的 usage，然后 B 才开始并写出自己的 usage，最后 A 才结束读取。
    在这个顺序下旧实现必失败：A 会读到 B 的 7/8/15。
    """
    llm = LlmStream(_settings())
    ev_a_written = asyncio.Event()      # A 的 usage 块已发出
    ev_b_written = asyncio.Event()      # B 的流已结束（其 usage 写入在此之前已完成）

    class AStream:
        def __init__(self):
            self._queue = [_content('a1'), _with_usage(1, 1, 2)]

        def __aiter__(self):
            return self

        async def __anext__(self):
            if self._queue:
                chunk = self._queue.pop(0)
                if not self._queue:                     # 正在发出的是最后一个块（usage 块）
                    ev_a_written.set()
                return chunk
            await ev_b_written.wait()                   # A 的结束时刻安排在 B 写出 usage 之后，复现串账窗口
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
            if not self._started:                       # 第一次取块就等待；若等队列空了再等，b1 会抢先发出
                self._started = True
                await ev_a_written.wait()               # B 等 A 先写出 usage 才开始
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

    await asyncio.gather(run('a'), run('b'))            # 同一实例、两条并发任务
    assert seen['a'] == {'prompt_tokens': 1, 'completion_tokens': 1, 'total_tokens': 2}, \
        f"A 读到了别人的账：{seen['a']}"
    assert seen['b'] == {'prompt_tokens': 7, 'completion_tokens': 8, 'total_tokens': 15}


# ---------- reasoning_content 不外露 ----------

async def test_reasoning_content_is_never_yielded():
    """思考内容走 delta.reasoning_content（实测形状），按对外的 SSE 协议不得输出给调用方。"""
    reasoning = SimpleNamespace(choices=[SimpleNamespace(
        delta=SimpleNamespace(content=None, reasoning_content='我在想该说什么'), finish_reason=None)], usage=None)
    llm, _ = _llm_with([reasoning, _content('答')])
    out = [piece async for piece in llm.stream_text([{'role': 'user', 'content': 'q'}])]
    assert out == ['答']                            # 只应看到 content，思考内容被过滤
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


# ---------- finish_reason 接住（失败分流依据） ----------


async def test_finish_reason_is_captured_and_does_not_bleed_into_next_request():
    """finish_reason 必须被接住（length 表示输出被 token 预算截断），并且与 usage 一样不跨请求残留。

    第二发的假流块已耗尽，相当于服务端什么都没回，last_finish_reason 必须回到 None——
    不每次清空的话，上一发的 "length" 会把这一发误判成截断，触发一次无谓的预算重发。
    """
    llm, _ = _llm_with([_content('你'), _finish('length')])
    async for _ in llm.stream_text([{'role': 'user', 'content': 'x'}]):
        pass
    assert llm.last_finish_reason == 'length'

    async for _ in llm.stream_text([{'role': 'user', 'content': 'y'}]):   # 同一实例，这次没有收到收尾块
        pass
    assert llm.last_finish_reason is None


async def test_upstream_stream_closed_when_consumer_abandons():
    """消费方中途退出（main.py 在 finally 里 await agen.aclose()）时，上游流必须被关闭，否则连接泄漏。"""
    llm, completions = _llm_with([_content('a'), _content('b')])
    agen = llm.stream_text([{'role': 'user', 'content': 'q'}])
    assert await agen.__anext__() == 'a'
    assert completions.streams[0].closed is False       # 还在读，不该已关
    await agen.aclose()
    assert completions.streams[0].closed is True


async def test_temperature_is_forwarded_only_when_configured():
    """评测要可复现时显式传 temperature=0；未配置时不下发该参数（沿用供应商默认）。"""
    pinned = LlmStream(_settings(), temperature=0.0)
    pinned_calls = _FakeCompletions([_content('x')])
    pinned._client = SimpleNamespace(chat=SimpleNamespace(completions=pinned_calls))
    async for _ in pinned.stream_text([{'role': 'user', 'content': 'q'}]):
        pass
    assert pinned_calls.calls[0]['temperature'] == 0.0

    default = LlmStream(_settings())
    default_calls = _FakeCompletions([_content('x')])
    default._client = SimpleNamespace(chat=SimpleNamespace(completions=default_calls))
    async for _ in default.stream_text([{'role': 'user', 'content': 'q'}]):
        pass
    assert 'temperature' not in default_calls.calls[0]
