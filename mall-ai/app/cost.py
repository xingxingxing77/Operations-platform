"""M7 · 成本分账与告警（按能力）—— **不花钱的那半**。

口径三条（每条都对应一条判据）：

1. **原料是 `LlmStream.last_usage`**（StepFun 在最后一个流式块里带 usage，探针 p10 现证；批70 起就在读它，
   只是各处只打日志、没有聚合）。
2. 🔴 **"没有 usage" 必须单独记**：一轮若停在首 token 之前（超时/被掐/连接断），usage **不回填** ⇒
   **账上读到 0 ≠ 没花钱**（本仓踩过：有界活体跑法那几条护栏就是这么来的）。所以 `calls` 与
   `calls_without_usage` 是两个独立计数器，⛔ 不把缺 usage 的那发按 0 token 混进平均值里。
3. **不发明价格**：本模块只报 **调用数与 token**；要折算成金额必须由调用方**显式给单价**，
   没给就明说"未配单价"（⛔ 不许拿一个估出来的价目表当读数）。
4. 🔴 **钱闸（批303 · B1）**：`configure(max_cny=…, price_cny_per_1m_prompt=…, price_cny_per_1m_completion=…,
   max_calls_run=…)` 四个键一起给才生效（只给上限不配单价 ⇒ 金额恒 0 = 没闸，那是假绿）。
   **发前**用 `allow_next(prompt_chars, max_tokens)` 投影一次（账本读数滞后，批290/10-05 两次现证），
   **记账那一刻** `record` 再按真 usage 判一次；越线 `raise BudgetExceeded`（⛔ 不 `exit` —— 调用方
   要把已花的钱如实报出来）。**0 = 关闭** ⇒ 产品路径默认不受影响（只有 nightly 会配它）。

🔴 记账**只在进程内**（配 D43 的单进程口径）；跨天/持久化是另一件事（要落表就是新 DDL，归用户/DBA）。
"""

from __future__ import annotations

import logging
from dataclasses import asdict, dataclass

LOGGER = logging.getLogger("mall-ai.cost")

#: 记进账的**能力**清单。⛔ 加名字要同时在该调用点接上记账，否则那一档永远是 0（会被误读成"没用过"）。
CAPABILITIES: tuple[str, ...] = (
    "chat",              # 对话流（顶层图那条）
    "insight",           # FA3 洞察
    "comment_analysis",  # A5 评价分析
    "text2sql",          # A6.1 查询规划
    "marketing",         # A6.2 营销建议
    "rerank_l2",         # A2.2 云端 listwise 精排
    "summary",           # A5 第二片：商品维度评价摘要（批169）
    "reply_suggestion",   # A5 第三片：商家回复建议起草（批259）—— 🔴 只回文本、零写库，但**照样花钱**，
                          #    所以必须单列一格；不注册进这里就等于那一档永远不在账上（会被读成"没用过"）
    # 🆕 批112：nightly 的 LLM-as-Judge 裁判那一发 —— **评估侧自己的开销**，⛔ 不并进被评能力
    #    （并进去 ⇒ "产品调用数"与"评估调用数"混在一行，读不出评估本身花了多少）。
    #    产品进程里它恒为 0（正常）；调用点唯一 = `jobs/nightly_eval.py::collect_and_record`。
    "judge",
)


class BudgetExceeded(RuntimeError):
    """钱闸越线（**只 raise 不 exit** —— 调用方要把已花的钱如实报出来，见 nightly 口径）。
    `spent_cny` 是越线那一刻的累计花费（元），`reason` 是人话原因。"""

    def __init__(self, reason: str, spent_cny: float) -> None:
        super().__init__(reason)
        self.reason = reason
        self.spent_cny = spent_cny


@dataclass
class Totals:
    """一个能力头上的账。`calls` 与 `calls_without_usage` 分开 —— 见模块注释第 2 条。"""

    calls: int = 0
    calls_without_usage: int = 0
    prompt_tokens: int = 0
    completion_tokens: int = 0
    total_tokens: int = 0


class UsageLedger:
    """按能力的调用/用量账 + 越线告警。⚠️ 进程内、非线程安全的那一套在这里够用（单进程 asyncio）。"""

    def __init__(self, capabilities: tuple[str, ...] = CAPABILITIES) -> None:
        self._capabilities = tuple(capabilities)
        self._rows: dict[str, Totals] = {c: Totals() for c in self._capabilities}
        self._unknown = Totals()
        self._max_total_tokens = 0
        self._max_calls_per_capability = 0
        self._alerted: set[str] = set()
        # 🔴 钱闸（批303 · B1）：**0 = 关闭**。单价必须**显式给**（本模块⛔不发明），只 nightly 会配它。
        self._max_cny = 0.0
        self._price_in = 0.0
        self._price_out = 0.0
        self.spent_cny = 0.0

    def configure(self, *, max_total_tokens: int = 0, max_calls_per_capability: int = 0,
                  max_cny: float = 0.0,
                  price_cny_per_1m_prompt: float = 0.0,
                  price_cny_per_1m_completion: float = 0.0,
                  max_calls_run: int = 0) -> None:
        """装上告警线 / 钱闸。**0 = 关闭**（⛔ 不因没配就报，也不因没配就起不来）。
        🔴 钱闸要生效必须**单价与上限都给**（只给上限不配单价 ⇒ 金额恒 0，等于没闸，那是假绿）。"""
        self._max_total_tokens = int(max_total_tokens or 0)
        self._max_calls_per_capability = int(max_calls_per_capability or 0)
        self._max_cny = float(max_cny or 0.0)
        self._price_in = float(price_cny_per_1m_prompt or 0.0) / 1e6
        self._price_out = float(price_cny_per_1m_completion or 0.0) / 1e6
        self.spent_cny = 0.0
        self._max_calls_run = int(max_calls_run or 0)

    def total_calls(self) -> int:
        """本次运行累计发数（含 unknown 桶 + 停在首 token 前那些 —— 它们 usage 不回填但**照样算一发**）。"""
        return sum(r.calls for r in [*self._rows.values(), self._unknown])

    def allow_next(self, prompt_chars: int, max_tokens: int) -> tuple[bool, str]:
        """**发前**闸（每发之前调）：发数上限 + 投影金额上限。⚠️ 纯读、不改状态。
        🔴 为什么发前还要判一次金额：账本读数是**滞后**的（批290/10-05 两次现证）—— 只靠 `record`
        那一下拦不住"单发很大"的那种；而发数上限独立存在，是因为停在首 token 前时 `usage` 不回填、
        金额增量为 0（账上 0 ≠ 没花钱）。"""
        if self._max_calls_run and self.total_calls() >= self._max_calls_run:
            return False, f"发数已达上限 {self._max_calls_run}（已花 CNY{self.spent_cny:.4f}）=> 停"
        if self._max_cny:
            projected = self.spent_cny + self.estimate_cny(prompt_chars, max_tokens)
            if projected > self._max_cny:
                return False, (f"投影成本 CNY{projected:.4f} > 上限 CNY{self._max_cny:.2f}"
                               f"（已花 CNY{self.spent_cny:.4f}）=> 停")
        return True, ""

    def estimate_cny(self, prompt_chars: int, max_tokens: int) -> float:
        """**发前估**（每发之前调）：prompt 用字符数粗折算（中文约 1 字 ≈ 1 token，宁高不低），
        输出按单发 `max_tokens` 上界。⚠️ 账本读数是**滞后**的（批290/10-05 两次现证）⇒ 只靠 `spent_cny`
        拦不住单发，所以发前必须用这个投影一次。"""
        return int(prompt_chars) * self._price_in + int(max_tokens) * self._price_out

    @property
    def capabilities(self) -> tuple[str, ...]:
        return self._capabilities

    def record(self, capability: str, usage: dict | None) -> Totals:
        """把**一发调用**记到该能力头上。`usage` 直接吃 `LlmStream.last_usage`（可能为 `None`）。"""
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
        # 🔴 钱闸：**记账那一刻再判一次**（发前估过一轮，这里按真 usage 收口）。只 raise 不 exit。
        if self._max_cny and self.spent_cny > self._max_cny:
            raise BudgetExceeded(
                f"实际成本 CNY{self.spent_cny:.4f} > 上限 CNY{self._max_cny:.2f}"
                f"（本次运行累计发数 {self.total_calls()}，本发 +CNY{delta_cny:.4f}）=> 停", self.spent_cny)
        return row

    def snapshot(self) -> dict[str, dict]:
        """读账口（供判据/运维读）。含 `unknown` 桶 —— ⛔ 别把它当"没有杂项"。"""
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
        """纯函数：算出**当前**越线的条目（不写日志、不去重）。判据用它，`record` 里那层再用它去重。"""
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
        """一行一能力的文本账。🔴 不配单价 ⇒ 输出里**明写"未配单价"**，⛔ 不折算、不猜。"""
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
            # 🔴 去重键取**规则那一截**（`calls[chat]` / `total-tokens`），⛔ 不是整条消息：
            #    消息里带着计数（`3 >= 2`），拿它当键 ⇒ 每一发都算新告警 ⇒ 刷屏。
            key = item.split(" ", 1)[0]
            if key in self._alerted:
                continue
            self._alerted.add(key)
            LOGGER.warning("cost 告警（%s 触发）：%s", capability, item)


#: 进程内单例（D43：单进程单图）。⛔ 别在别处再 new 一个 —— 那会得到第二份账。
LEDGER = UsageLedger()


def record_usage(capability: str, llm: object) -> None:
    """**调用点唯一要写的一行**：调完模型后把这一发的用量记到该能力头上。

    ⚠️ 必须在**流读完之后**调（usage 在最后一个块里才到）；调在中间会记到 `calls_without_usage`。
    """
    LEDGER.record(capability, getattr(llm, "last_usage", None))
