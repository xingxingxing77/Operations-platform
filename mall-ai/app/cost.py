"""LLM 用量分账与预算控制（按能力统计）。

本模块只记录调用次数和 token 数，不内置价格表；要折算成金额必须由调用方显式传入单价，
没传就明说未配单价，不折算、不猜测。

记账规则：

1. 用量来源是 `LlmStream.last_usage`（StepFun 在最后一个流式块里返回 usage），
   各调用点读完后汇总到这里。
2. "没有 usage" 必须单独记：一轮若停在首 token 之前（超时/被掐/连接断），usage 不会返回，
   账上读到 0 不代表没花钱。所以 `calls` 与 `calls_without_usage` 是两个独立计数器，
   缺 usage 的调用不按 0 token 混进平均值。
3. 预算控制：`configure(max_cny=…, price_cny_per_1m_prompt=…, price_cny_per_1m_completion=…,
   max_calls_run=…)` 单价与上限必须一起给才生效——只给上限不配单价，金额恒为 0，等于没有上限。
   发送请求前用 `allow_next(prompt_chars, max_tokens)` 按投影值判一次上限（账本金额要等调用返回
   后才入账，读数滞后），记账那一刻 `record` 再按真实 usage 判一次；越线 `raise BudgetExceeded`
   （不退出进程，调用方需要把已花的钱如实报出来）。上限为 0 表示关闭，
   因此产品路径默认不受影响，只有 nightly 定时任务会配置它。

记账只在进程内进行，不跨重启、不落数据库；需要持久化是另一件事。
"""

from __future__ import annotations

import logging
from dataclasses import asdict, dataclass

LOGGER = logging.getLogger("mall-ai.cost")

#: 记进账的能力清单。新增名字时必须同时在该调用点接上记账，否则这一项永远是 0，会被误读成"没用过"。
CAPABILITIES: tuple[str, ...] = (
    "chat",              # 对话流（顶层图那条链路）
    "insight",           # 搜索结果的 AI 洞察
    "comment_analysis",  # 评价分析
    "text2sql",          # 自然语言查询规划
    "marketing",         # 营销建议
    "rerank_l2",         # 云端 listwise 精排
    "summary",           # 商品维度评价摘要
    "ops_coordinator",   # MallOps 多 Agent 诊断的协调器分派调用（2026-11-01 注册：
                         #    之前未注册会落 unknown 桶，费用读数看不出诊断这条线花在哪）
    "reply_suggestion",  # 商家回复建议起草：只回文本、不写库，但照样调用模型产生花费，所以单独记账；
                         #    不注册进这里，这一项就永远不在账上，会被读成"没用过"
    # nightly 定时任务里 LLM-as-Judge 评审的调用：这是评估侧自身的开销，单独一格，
    # 不并进被评估的能力账（并进去会让产品调用数与评估调用数混在同一行，看不出评估本身花了多少）。
    # 产品进程里它恒为 0（正常）；唯一调用点是 `jobs/nightly_eval.py::collect_and_record`。
    "judge",
)


class BudgetExceeded(RuntimeError):
    """预算越线异常。

    只抛出、不退出进程：调用方捕获后要把已花的钱如实报出来（nightly 任务就是这么用的）。
    `spent_cny` 是越线那一刻的累计花费（元），`reason` 是给人看的说明。
    """

    def __init__(self, reason: str, spent_cny: float) -> None:
        super().__init__(reason)
        self.reason = reason
        self.spent_cny = spent_cny


@dataclass
class Totals:
    """单个能力的用量汇总。`calls` 与 `calls_without_usage` 是两个独立计数器，见模块说明第 2 条。"""

    calls: int = 0
    calls_without_usage: int = 0
    prompt_tokens: int = 0
    completion_tokens: int = 0
    total_tokens: int = 0


class UsageLedger:
    """按能力统计调用数/用量的账本，带越线告警和预算控制。账本只在进程内，单进程 asyncio 服务够用，不加锁。"""

    def __init__(self, capabilities: tuple[str, ...] = CAPABILITIES) -> None:
        self._capabilities = tuple(capabilities)
        self._rows: dict[str, Totals] = {c: Totals() for c in self._capabilities}
        self._unknown = Totals()
        self._max_total_tokens = 0
        self._max_calls_per_capability = 0
        self._alerted: set[str] = set()
        # 预算控制：0 表示关闭。单价必须由调用方显式传入，本模块不内置价格；通常只有 nightly 任务会配置。
        self._max_cny = 0.0
        self._price_in = 0.0
        self._price_out = 0.0
        self.spent_cny = 0.0

    def configure(self, *, max_total_tokens: int = 0, max_calls_per_capability: int = 0,
                  max_cny: float = 0.0,
                  price_cny_per_1m_prompt: float = 0.0,
                  price_cny_per_1m_completion: float = 0.0,
                  max_calls_run: int = 0) -> None:
        """设置告警线和预算上限。0 表示对应限制关闭：没配置不报错，也不影响启动。
        金额上限要生效必须单价与上限一起给——只给上限不配单价，金额恒为 0，等于没有限制。"""
        self._max_total_tokens = int(max_total_tokens or 0)
        self._max_calls_per_capability = int(max_calls_per_capability or 0)
        self._max_cny = float(max_cny or 0.0)
        self._price_in = float(price_cny_per_1m_prompt or 0.0) / 1e6
        self._price_out = float(price_cny_per_1m_completion or 0.0) / 1e6
        self.spent_cny = 0.0
        self._max_calls_run = int(max_calls_run or 0)

    def total_calls(self) -> int:
        """本次运行累计发出的调用数。含 unknown 桶，也含停在首 token 之前的调用（它们没有 usage 但照样算一次）。"""
        return sum(r.calls for r in [*self._rows.values(), self._unknown])

    def allow_next(self, prompt_chars: int, max_tokens: int) -> tuple[bool, str]:
        """发送请求前的预算检查：先看运行次数上限，再看投影金额是否越线。只读，不改状态。

        为什么发前还要按金额判一次：账本里的花费要等调用返回后才入账，读数滞后，
        只靠 `record` 拦不住单发很大的请求。次数上限单独存在，是因为停在首 token 之前的调用
        没有 usage、金额增量为 0，账面上看不出来。
        """
        if self._max_calls_run and self.total_calls() >= self._max_calls_run:
            return False, f"发数已达上限 {self._max_calls_run}（已花 CNY{self.spent_cny:.4f}）=> 停"
        if self._max_cny:
            projected = self.spent_cny + self.estimate_cny(prompt_chars, max_tokens)
            if projected > self._max_cny:
                return False, (f"投影成本 CNY{projected:.4f} > 上限 CNY{self._max_cny:.2f}"
                               f"（已花 CNY{self.spent_cny:.4f}）=> 停")
        return True, ""

    def estimate_cny(self, prompt_chars: int, max_tokens: int) -> float:
        """发送请求前估算这一发的费用上界：输入按字符数粗略折算（中文约 1 字 ≈ 1 token，宁高不低），
        输出按单发 `max_tokens` 上界计算。账本花费读数滞后，所以发前必须用这个投影判一次。"""
        return int(prompt_chars) * self._price_in + int(max_tokens) * self._price_out

    @property
    def capabilities(self) -> tuple[str, ...]:
        return self._capabilities

    def record(self, capability: str, usage: dict | None) -> Totals:
        """把一次调用的用量记到该能力头上。`usage` 直接传 `LlmStream.last_usage`，可能为 `None`。"""
        row = self._rows.get(capability)
        if row is None:
            LOGGER.warning("cost: 未知能力标签 %r ⇒ 记进 unknown 桶（⛔ 不吞，也不并进已登记能力）", capability)
            row = self._unknown
        row.calls += 1
        delta_cny = 0.0
        if not usage:
            row.calls_without_usage += 1
            LOGGER.warning("cost: %s 这一发没有 usage（= 可能停在首 token 之前；**账上 0 ≠ 没花钱**）", capability)
        else:
            p = int(usage.get("prompt_tokens") or 0)
            c = int(usage.get("completion_tokens") or 0)
            row.prompt_tokens += p
            row.completion_tokens += c
            row.total_tokens += int(usage.get("total_tokens") or 0)
            delta_cny = p * self._price_in + c * self._price_out
            self.spent_cny += delta_cny
        self._check_alerts(capability)
        # 记账这一刻按真实 usage 再判一次金额上限（发前已按投影值判过一轮）。只抛出，不退出进程。
        if self._max_cny and self.spent_cny > self._max_cny:
            raise BudgetExceeded(
                f"实际成本 CNY{self.spent_cny:.4f} > 上限 CNY{self._max_cny:.2f}"
                f"（本次运行累计发数 {self.total_calls()}，本发 +CNY{delta_cny:.4f}）=> 停", self.spent_cny)
        return row

    def snapshot(self) -> dict[str, dict]:
        """读出当前账本，供测试和运维查看。结果含 `unknown` 桶，不要假设没有未登记的能力。"""
        out = {c: asdict(self._rows[c]) for c in self._capabilities}
        out["unknown"] = asdict(self._unknown)
        return out

    def reset(self) -> None:
        for c in self._capabilities:
            self._rows[c] = Totals()
        self._unknown = Totals()
        self._alerted.clear()
        self.spent_cny = 0.0

    def alerts(self, *, max_total_tokens: int = 0, max_calls_per_capability: int = 0) -> list[str]:
        """纯函数：算出当前越线的条目，不写日志、不去重。`record` 里那层再基于它做去重。"""
        out: list[str] = []
        total = sum(r.total_tokens for r in [*self._rows.values(), self._unknown])
        if max_total_tokens and total >= int(max_total_tokens):
            out.append(f"total-tokens {total} >= {int(max_total_tokens)}")
        if max_calls_per_capability:
            limit = int(max_calls_per_capability)
            for name, row in {**self._rows, "unknown": self._unknown}.items():
                if row.calls >= limit:
                    out.append(f"calls[{name}] {row.calls} >= {limit}")
        return out

    def summary_text(self, *, price_per_1k_prompt: float | None = None,
                     price_per_1k_completion: float | None = None) -> str:
        """每个能力一行的文本账。没配单价时输出里明写"未配单价"，不折算、不猜测。"""
        lines = []
        for name, row in self.snapshot().items():
            head = (f"{name}: calls={row['calls']} (无usage={row['calls_without_usage']}) "
                    f"prompt={row['prompt_tokens']} completion={row['completion_tokens']} "
                    f"total={row['total_tokens']}")
            if price_per_1k_prompt is None or price_per_1k_completion is None:
                head += " | 金额：未配单价 ⇒ 不折算"
            else:
                money = (row["prompt_tokens"] / 1000.0) * float(price_per_1k_prompt) + \
                        (row["completion_tokens"] / 1000.0) * float(price_per_1k_completion)
                head += f" | 金额：{money:.4f}（按配置单价折，元）"
            lines.append(head)
        if self._max_cny:
            lines.append(f"本运行累计 CNY{self.spent_cny:.5f} / 上限 CNY{self._max_cny:.2f}"
                         f"（发数 {self.total_calls()}）")
        return "\n".join(lines)

    def _check_alerts(self, capability: str) -> None:
        for item in self.alerts(max_total_tokens=self._max_total_tokens,
                                max_calls_per_capability=self._max_calls_per_capability):
            # 去重键只取规则那一截（如 `calls[chat]` / `total-tokens`），不能取整条消息：
            # 消息里带着计数（`3 >= 2`），拿它当键会导致每次越线都算新告警，刷屏。
            key = item.split(" ", 1)[0]
            if key in self._alerted:
                continue
            self._alerted.add(key)
            LOGGER.warning("cost 告警（%s 触发）：%s", capability, item)


#: 进程内单例（服务是单进程）。其他地方不要再 new 一个 UsageLedger，否则会出现第二份账。
LEDGER = UsageLedger()


def record_usage(capability: str, llm: object) -> None:
    """调用点唯一需要写的一行：调完模型后，把这一次调用的用量记到该能力头上。

    必须在流读完之后调用：usage 在最后一个块里才返回；调在中间会记到 `calls_without_usage`。
    """
    LEDGER.record(capability, getattr(llm, "last_usage", None))
