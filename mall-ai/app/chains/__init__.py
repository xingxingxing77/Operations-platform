"""单次流水线（不是 Agent）：跑一趟就出结果，没有多轮对话状态。

与 `app/agents/` 的分界见 `app/agents/cs.py` 的模块注释：只有 `intent_classifier` / `customer_service` /
`shopping_guide` 有跨轮状态，其余（评价分析、归因、**营销建议**）都归这里。
"""
