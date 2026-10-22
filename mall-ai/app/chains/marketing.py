"""营销建议链：单次流水线产出一条优惠券建议，不是多轮 Agent。

归入 `chains/` 而不是 `agents/`：它没有多轮对话状态（低频场景，且必须经运营确认），
与评价分析、销量归因同族。名字刻意不叫 Agent，是为了避免后来者给它配 `StateGraph`
状态机与面向对话的 prompt 模板。

本模块只产建议，不写库、不发券。真正落库在 Java 侧的 `AiMarketingController`，
且必须等运营在后台点确认——AI 不直接改表或发券。

出参形状有界且可机检（`{name, discountKind, amount, percent, minPoint, days, scopeProductId, rationale}`）：
- 每个字段都过范围校验，任一不合规整条作废（`analyzed=False`），不拿默认值补齐；
- 给 `days`（有效天数）而不是绝对日期，避免模型编造"2026-09-31"这类不存在的日期，
  实际时间窗由 Java 侧按当前时间计算；
- `rationale` 只用于展示，不许流进任何落库字段。
"""

from __future__ import annotations

import asyncio
import json
import re
from dataclasses import dataclass, field
from typing import Any, Callable

from app.cost import BudgetExceeded, record_usage
from app.json_extract import iter_candidates
from app.security.prompt_boundary import wrap_user_data

#: 卡片类型。前端（H5/admin）有 `card.kind` 白名单——新增 kind 要两端同批加白名单，
#: 否则会被降级成 `note` 文本（白名单外的 kind 不猜测其结构）。
CARD_KIND = "marketing"

#: 券名白名单字符集（`sms_coupon.name` 是展示串，不接受自由格式文本）
NAME_SAFE = re.compile(r"[^0-9A-Za-z\u4e00-\u9fa5_\-（）() ]")
MAX_NAME = 32
MAX_RATIONALE = 200
MAX_QUESTION_CHARS = 200

#: 建议的两种形态：0 = 满减（按 `amount`）/ 1 = 折扣（按 `percent`）。
#: 这不是 `sms_coupon.type`——那一列是券的种类（0 全场赠券 / 1 会员赠券 / 2 购物赠券 / 3 注册赠券），
#: 与本字段无关，两者不可互相映射。
#: 由此还有一条硬事实：本项目的券目前只有满减语义（`OmsPortalOrderServiceImpl.calcPerCouponAmount`
#: 拿 `amount` 按比例分摊），折扣券在 `sms_coupon` 里没有落库位置。因此 Java 侧的落库链
#: （`MarketingCouponBuilder`）对 `discountKind=1` 明确拒绝，而不是错映射成 `type=1`
#: （那会静默建出一张会员赠券）。
DISCOUNT_AMOUNT = 0
DISCOUNT_PERCENT = 1

#: 卡片上那句"这是建议、还没落库"的说明。走 card.note 而不是再发一帧 `llm`：
#: `llm` 帧的文字会被模型重新组织，而"确认后才落库"是不许被改写的固定安全说明。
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
    """模型这一侧不可用（429/超时/返回非 JSON/内容不合规）。调用方据此不产出建议。"""


@dataclass(frozen=True)
class Proposal:
    """一条字段有界的营销建议。`analyzed=False` 时其余字段无意义。"""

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
    """把模型输出严格解析成合规建议；任何不合规都抛 `ProposalUnavailable`。

    不合规就整条作废，而不是"取能用的那半"：一条半对的券建议比没有更危险——
    运营点确认时看到的是完整话术，落库的却是另一组数。
    """
    payload = _first_valid_json(raw, _validate)
    return payload


def _json_candidates(raw: str) -> list[str]:
    """模型输出里的 JSON 候选：代码围栏里的排第一，其后是正文中逐个配对的 `{...}`。

    扫描统一由 `app.json_extract.iter_candidates` 提供：它识别字符串字面量，
    字符串里落单的 `{`/`}` 不会带偏花括号计数（粗暴的贪婪扫描会把推理文字里的
    花括号和真正的对象连成一段）。
    """
    return list(iter_candidates(raw))


def _first_valid_json(raw: str, validate: Callable[[dict[str, Any]], Proposal]) -> Proposal:
    """逐个对候选做完整校验（`_validate`），返回第一个通过的；全部不通过才抛异常。

    候选只用来跳过"推理里的花括号"，不因此放宽任何字段校验，也不在候选里挑半合规的。
    失败时抛最后一个候选的错误（模型的正式答复通常在输出末尾）。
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

    # minPoint 为 null 与缺省同等对待，记 0。不能写成 payload.get("minPoint", 0)：
    # key 存在但值是 null 时拿到的是 None，_num 会先抛错，导致下面那条 null→0 分支永远走不到。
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
        except BudgetExceeded:                  # 预算越线是策略性停止（本次运行到此为止），不能被折叠成「建议不可用」
            raise
        except Exception as e:  # noqa: BLE001 —— 429/网络/鉴权都收敛成"建议不可用"
            raise ProposalUnavailable(type(e).__name__) from e
        if not raw.strip():
            raise ProposalUnavailable("empty-generation")
        return parse_proposal(raw)

    async def _collect(self, messages: list[dict]) -> str:
        pieces: list[str] = []
        async for piece in self._llm.stream_text(messages, max_tokens=self._max_tokens):
            pieces.append(piece)
        record_usage("marketing", self._llm)   # 按调用方分账成本
        return "".join(pieces)


def card_payload(proposal: Proposal) -> dict[str, Any]:
    """卡片载荷：只带可展示的字段，`rationale` 明确标为展示用。

    这里出的是给人看的建议；真正落库的 payload 由 Java 侧在运营确认后自己重建，
    前端回传的字段一律不信。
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
