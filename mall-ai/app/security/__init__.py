"""mall-ai 安全模块集合。

四个子模块各管一件事，互不耦合：
- :mod:`ai_ticket` — 自签短期票的签发与验签（PyJWT，HS256）；
- :mod:`auth` — scope 门控与审计留痕；
- :mod:`redact` — 出站帧脱敏名单；
- :mod:`prompt_boundary` — 将用户输入包裹在 ``<user_data>`` 标签内，防止提示注入。

权限只按票上的 ``scope`` 字段判定，不按 Agent 类型分权。
"""

from app.security import ai_ticket, auth, prompt_boundary, redact

__all__ = ["ai_ticket", "auth", "redact", "prompt_boundary"]
