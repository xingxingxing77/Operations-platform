"""A6.2 · 营销建议链（**单次流水线，不是 Agent**）。

🔴 归 `chains/` 而不是 `agents/`：它**没有多轮对话状态**（低频 + 运营确认），
与 A5 的评价分析、A6.1 的归因同族。评审说过「把函数叫成 Agent 会诱导别人给它建 StateGraph 状态与 prompt 模板」。

🔴 **本模块只产「建议」，一个字节都不落库、不发券。**
   真正落库在 Java 侧的 `AiMarketingController`，而且**必须等运营点确认**（A6.2 原文：AI 不直接改表/发券）。

出参形状是**有界且可机检**的（`{name, discountKind, amount, percent, minPoint, days, scopeProductId, rationale}`）：
- 每个字段都过范围校验，不合规整条作废（`analyzed=False`），⛔ 不拿默认值去顶；
- `days` 而不是绝对日期 —— 让模型别去编「2026-09-31」那种东西，落在哪个时间窗由 Java 侧按「现在」算；
- `rationale` 只做**展示**，⛔ 不许流进任何落库字段。
"""

from __future__ import annotations

import asyncio
import json
import re
from dataclasses import dataclass, field
from typing import Any, Callable

from app.cost import record_usage
from app.security.prompt_boundary import wrap_user_data

#: 卡片类型。⚠️ 前端（H5/admin）有 `card.kind` 白名单 —— 新增 kind 要**两端同批**改，
#: 否则会被降级成 `note` 文本（B-F3/FA0 契约：不在白名单就不猜结构）。
CARD_KIND = "marketing"

#: 券名白名单字符集（`sms_coupon.name` 是展示串，⛔ 不给它塞 free-form 文本）
NAME_SAFE = re.compile(r"[^0-9A-Za-z\u4e00-\u9fa5_\-（）() ]")
MAX_NAME = 32
MAX_RATIONALE = 200
MAX_QUESTION_CHARS = 200

#: 建议的两种形态：0 = 满减（按 `amount`）／1 = 折扣（按 `percent`）。
#: 🔴 **这不是 `sms_coupon.type`** —— 那一列是**券的种类**（0 全场赠券／1 会员赠券／2 购物赠券／3 注册赠券），
#: 与本字段无关。（批77-1 这里写成"与 `sms_coupon.type` 同义"是**误读**，批77-4 落库时才照出来，就地更正。）
#: ⚠️ 由此还有一条硬事实：本仓的券**只有满减语义**（`OmsPortalOrderServiceImpl.calcPerCouponAmount`
#: 拿 `amount` 按比例分摊），**折扣券在 `sms_coupon` 里没有落库位** ⇒ 落库那条链（Java 的
#: `MarketingCouponBuilder`）对 `discountKind=1` **明确拒**，而不是错映射成 `type=1`（那会静默建出一张会员赠券）。
DISCOUNT_AMOUNT = 0
DISCOUNT_PERCENT = 1

#: 卡片上那句"这是建议、还没落库"的说明。🔴 走 **card.note** 而不是再发一帧 `llm`：
#: `llm` 帧的文字会被模型重新组织，而"确认后才落库"是一句**不许被改写的**安全说明。
MARKETING_HINT = "以上是建议，我没有改动任何数据。请核对后在后台点「确认」——落库由后台按现有营销接口执行。"

AMOUNT_MIN, AMOUNT_MAX = 1.0, 10_000.0
PERCENT_MIN, PERCENT_MAX = 0.1, 9.9       # 「折」：8.5 折 = 0.85 的价
MINPOINT_MIN, MINPOINT_MAX = 0.0, 1_000_000.0
DAYS_MIN, DAYS_MAX = 1, 365

SYSTEM_PROMPT = (
    "你是电商营销策略助手。根据运营的诉求，给出**一个**优惠券建议，输出 JSON：\n"
    '{"name":"券名（≤32 字，中文/字母/数字/下划线/短横线）",'
    '"discountKind":0 或 1,'
    '"amount":满减金额（discountKind=0 时必填，1~10000）,'
    '"percent":折扣（discountKind=1 时必填，0.1~9.9，例如 8.5 表示八五折）,'
    '"minPoint":使用门槛（0~1000000，0 = 无门槛）,'
    '"days":有效天数（1~365）,'
    '"scopeProductId":限定商品的 id（没有就 null）,'
    '"rationale":"一句话理由（≤200 字，只用于展示）"}\n'
    "⛔ 只依据运营给出的诉求与给定事实，不许编造商品、销量或价格；"
    "信息不足时给出一个保守的建议并把 rationale 写清「依据不足」。"
    "只输出 JSON，不要解释、不要 markdown 代码块。"
)


class ProposalUnavailable(RuntimeError):
    """模型这一侧不可用（429/超时/非 JSON/不合规）。调用方据此**不出建议**。"""


@dataclass(frozen=True)
class Proposal:
    """一条**有界**的营销建议。`analyzed=False` ⇒ 其余字段无意义。"""

    analyzed: bool
    name: str = ""
    discount_kind: int = DISCOUNT_AMOUNT
    amount: float | None = None
    percent: float | None = None
    min_point: float = 0.0
    days: int = 7
    scope_product_id: int | None = None
    rationale: str = ""
    reason: str | None = None
    raw: dict[str, Any] = field(default_factory=dict)


def parse_proposal(raw: str) -> Proposal:
    """把模型输出**严格**解析成合规建议；任何不合规都抛 `ProposalUnavailable`。

    🔴 「不合规就整条作废」而不是"取能用的那半"：一条半对的券建议比没有更危险
    （运营点确认时看到的是完整的话术，落库的却是另一组数）。
    """
    payload = _first_valid_json(raw, _validate)
    return payload


def _json_candidates(raw: str) -> list[str]:
    """模型输出里所有**括号各自配对**的 `{...}` 候选（围栏里的排第一，其后是正文里逐个配对的）。

    🔴 2026-10-05 批185：原实现取 `text.find("{")` 到 `text.rfind("}")` 那一段 —— **贪婪**，
    会把「推理/散文里出现的 `{...}`」与真正的对象**连成一段** ⇒ `json.loads` 必失败
    （与 `jobs/nightly_eval.py` 批184、`app/text2sql.py` 批185 同族缺陷）。
    """
    text = (raw or "").strip()
    cands: list[str] = []
    fenced = re.search(r"```(?:json)?\s*(\{.*?\})\s*```", text, re.S)
    if fenced:
        cands.append(fenced.group(1))
    depth, start = 0, -1
    for i, ch in enumerate(text):
        if ch == "{":
            if depth == 0:
                start = i
            depth += 1
        elif ch == "}" and depth > 0:
            depth -= 1
            if depth == 0:
                cands.append(text[start:i + 1])
    return cands


def _first_valid_json(raw: str, validate: Callable[[dict[str, Any]], Proposal]) -> Proposal:
    """逐个「配对对象」候选试**完整**校验（`_validate`），取第一个通过的；都不通过才抛。

    🔴 「不合规就整条作废」这条口径**不变** —— 候选只用来跳过"推理里的花括号"，⛔ 不放宽任何字段校验，
    也⛔ 不在候选里挑"半对的"。失败时抛最后一个候选的错误（真答复通常在最后）。
    """
    last: ProposalUnavailable | None = None
    seen = False
    for cand in _json_candidates(raw):
        seen = True
        try:
            payload = json.loads(cand)
        except json.JSONDecodeError as e:
            last = ProposalUnavailable(f"bad-json:{e.msg}")
            continue
        if not isinstance(payload, dict):
            last = ProposalUnavailable("not-an-object")
            continue
        try:
            return validate(payload)
        except ProposalUnavailable as e:
            last = e
    if not seen:
        raise ProposalUnavailable("no-json-object")
    raise last if last is not None else ProposalUnavailable("no-json-object")


def _validate(payload: dict[str, Any]) -> Proposal:
    kind = payload.get("discountKind")
    if kind not in (DISCOUNT_AMOUNT, DISCOUNT_PERCENT):
        raise ProposalUnavailable("bad-discountKind")

    name = NAME_SAFE.sub("", str(payload.get("name") or "")).strip()[:MAX_NAME]
    if not name:
        raise ProposalUnavailable("empty-name")

    if kind == DISCOUNT_AMOUNT:
        amount = _num(payload.get("amount"), AMOUNT_MIN, AMOUNT_MAX, "amount")
        percent = None
    else:
        percent = _num(payload.get("percent"), PERCENT_MIN, PERCENT_MAX, "percent")
        amount = None

    # 🔴 null 与缺省同档 ⇒ 0：旧写法先 `_num(payload.get("minPoint", 0))` —— key 在但值是 null 时拿到
    # 的是 None，`_num` 先抛 ⇒ 下面那行 `isinstance(..., NoneType)` 的"null→0"分支**永远不可达**（批116 修）。
    raw_min = payload.get("minPoint")
    min_point = 0.0 if raw_min is None else _num(raw_min, MINPOINT_MIN, MINPOINT_MAX, "minPoint")

    days_raw = payload.get("days")
    if not isinstance(days_raw, int) or isinstance(days_raw, bool):
        raise ProposalUnavailable("bad-days")
    if not (DAYS_MIN <= days_raw <= DAYS_MAX):
        raise ProposalUnavailable("days-out-of-range")

    pid = payload.get("scopeProductId")
    if pid is not None and (not isinstance(pid, int) or isinstance(pid, bool) or pid <= 0):
        raise ProposalUnavailable("bad-scopeProductId")

    rationale = str(payload.get("rationale") or "").strip()[:MAX_RATIONALE]

    return Proposal(analyzed=True, name=name, discount_kind=kind, amount=amount,
                    percent=percent, min_point=min_point, days=days_raw,
                    scope_product_id=pid, rationale=rationale, raw=payload)


def _num(value: Any, lo: float, hi: float, field_name: str) -> float:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise ProposalUnavailable(f"bad-{field_name}")
    got = float(value)
    if not (lo <= got <= hi):
        raise ProposalUnavailable(f"{field_name}-out-of-range")
    return got


class MarketingPlanner:
    """把运营的诉求规划成一条建议。等一次生成，失败一律收敛成"出不了建议"。"""

    def __init__(self, llm: object, *, max_tokens: int = 1200, timeout_seconds: float = 30.0) -> None:
        self._llm = llm
        self._max_tokens = max_tokens
        self._timeout = timeout_seconds

    async def plan(self, request: str) -> Proposal:
        text = (request or "").strip()[:MAX_QUESTION_CHARS]
        if not text:
            raise ProposalUnavailable("empty-request")
        messages = [
            {"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": wrap_user_data(text)},
        ]
        try:
            raw = await asyncio.wait_for(self._collect(messages), timeout=self._timeout)
        except asyncio.TimeoutError as e:
            raise ProposalUnavailable("timeout") from e
        except Exception as e:  # noqa: BLE001 —— 429/网络/鉴权都收敛成"建议不可用"
            raise ProposalUnavailable(type(e).__name__) from e
        if not raw.strip():
            raise ProposalUnavailable("empty-generation")
        return parse_proposal(raw)

    async def _collect(self, messages: list[dict]) -> str:
        pieces: list[str] = []
        async for piece in self._llm.stream_text(messages, max_tokens=self._max_tokens):
            pieces.append(piece)
        record_usage("marketing", self._llm)   # M7 成本分账
        return "".join(pieces)


def card_payload(proposal: Proposal) -> dict[str, Any]:
    """卡片载荷。🔴 **只带可展示的字段**，且 `rationale` 明确标成展示用。

    ⛔ 这里出的是给**人看**的建议；落库 payload 由 Java 侧在运营确认后**自己重建**
    （前端回传的字段一律不信 —— 同批 P-25/P-26 那条口径）。
    """
    item: dict[str, Any] = {
        "name": proposal.name,
        "discountKind": proposal.discount_kind,
        "minPoint": proposal.min_point,
        "days": proposal.days,
        "rationale": proposal.rationale,
    }
    if proposal.discount_kind == DISCOUNT_AMOUNT:
        item["amount"] = proposal.amount
    else:
        item["percent"] = proposal.percent
    if proposal.scope_product_id is not None:
        item["scopeProductId"] = proposal.scope_product_id
    return {"kind": CARD_KIND, "items": [item], "note": MARKETING_HINT}
