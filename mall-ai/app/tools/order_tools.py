"""订单工具（A3 智能客服）：经 `JavaClient` 的只读订单口取数，产出一段**事实文本**给渲染用。

两条口径：
  1. 🔴 `member_id` **只能来自票**（`grant.member_id`）。本模块的签名里它是必填参数、且没有默认值 ——
     这是刻意的：⛔ 不许从用户输入里取它（`plan/08` 批74 的越权对照测的就是这条边界）。
  2. **产事实、不产结论**：这里只把订单字段拼成一行行事实（状态文案由 Java 侧给），
      ⛔ 不在这一层写"已经发出去了/再等等"这种话 —— 那是生成层的事，且必须只依据这里的原文。
"""

from __future__ import annotations

from app.java_client import FallbackLevel, JavaClient

# 「这一轮是**主动查单**」的线索词：命中 ⇒ 看最新那单；不命中（如"上次那个订单呢"）⇒ 看上一轮真查到过的那单。
FRESH_HINTS = ("我的订单", "订单号", "查订单", "我的快递", "我的包裹")


def _fresh(text: str) -> bool:
    return any(hint in (text or "") for hint in FRESH_HINTS)


def _render(order: dict) -> str:
    items = "、".join(order.get("items") or []) or "（无商品明细）"
    return (f"订单号 {order.get('orderSn')}：当前状态「{order.get('statusText')}」；"
            f"下单时间 {order.get('createTime')}；发货时间 {order.get('deliveryTime') or '尚未发货'}；"
            f"收货时间 {order.get('receiveTime') or '尚未收货'}；应付金额 {order.get('payAmount')}；"
            f"商品：{items}")


async def recent_orders(java: JavaClient | None, member_id: int | None, *,
                        last_order_sn: str = "", text: str = "", page_size: int = 5) -> dict:
    """读该会员最近的订单，挑一单渲染成事实文本。

    返回值是"依据"形状：`{hit, text, orderSn?, total?, reason?}` —— `hit=False` 时 **text 为空**，
    ⛔ 不许用"没查到"编一句填上（那条由声明式话术负责）。
    """
    if java is None or member_id is None:
        return {"hit": False, "text": "", "reason": "no-channel"}
    res = await java.order_query(int(member_id), page_num=1, page_size=page_size)
    if res.fallback is FallbackLevel.FULL or not res.ok:
        return {"hit": False, "text": "", "reason": f"{res.tool}:{res.detail or res.fallback.value}"}
    data = res.data if isinstance(res.data, dict) else {}
    orders = data.get("list") or []
    if not orders:
        return {"hit": False, "text": "", "reason": "no-orders", "total": data.get("total") or 0}
    chosen = orders[0]
    reused = False
    # 判据②：这一轮没主动查单、而上一轮真查到过某单 ⇒ 就用那一单（"上次那个订单呢"）
    if last_order_sn and not _fresh(text):
        for order in orders:
            if order.get("orderSn") == last_order_sn:
                chosen = order
                reused = True
                break
    text_out = _render(chosen)
    if reused:
        # 🔴 不加这一句，模型会把"上次那个订单一"读成"用户在问一个它没见过的单" ——
        #    实测（09-30）：关联本身是对的（依据里就是上一轮那一单），但答复会变成
        #    「当前依据仅包含订单号 X 的信息，未提及"上次订单"相关内容」。这一句把"这是哪一单"说清楚。
        text_out = f"（用户问的是上一轮提到的那一单）{text_out}"
    return {"hit": True, "text": text_out, "orderSn": chosen.get("orderSn"), "reused": reused,
            "total": data.get("total") or len(orders)}
