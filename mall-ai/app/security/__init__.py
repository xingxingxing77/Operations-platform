"""mall-ai 安全四件（批70-1）。

四个模块各管一件事，互不耦合：
- :mod:`ai_ticket` —— 自签短期票的签发/验签（PyJWT，HS256），**签名承重**是判据①的变异对象；
- :mod:`auth` —— scope 门 + 审计留痕（判据②）；
- :mod:`redact` —— 出站帧脱敏名单（判据③，配阳性对照）；
- :mod:`prompt_boundary` —— 用户输入包进 ``<user_data>``（判据④，形状断言）。

⛔ 这里不引入任何"按 Agent 分权"的抽象（D43 裁决 4）：权限只按票上的 ``scope`` 判。
"""

from app.security import ai_ticket, auth, prompt_boundary, redact

__all__ = ["ai_ticket", "auth", "redact", "prompt_boundary"]
