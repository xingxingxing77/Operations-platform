"""mall-ai 侧车服务的配置装载（批66-4）。

只从 Nacos 取，**不读 .env、不写默认值**：卡上判据⑥「服务只从 Nacos 起得来」与
判据⑦「三键缺一 ⇒ fail-loud 起不来」钉的就是这一份代码。缺键时抛
:class:`ConfigError` 并把**缺哪些键名**列出来（值一律不打，凭据不进日志）。

引导期唯一需要的东西是 Nacos 地址：那是「去哪读配置」而不是配置本身，
口径与 Java 侧 `application-dev.yml` 里写死的 `server-addr: localhost:8848` 一致。
"""

from __future__ import annotations

import os
from dataclasses import dataclass

import httpx
import yaml

# 写 127.0.0.1 而不是 localhost：`ssh -fN mallcloud` 的 LocalForward 绑的就是 127.0.0.1，
# 少一层名字解析就少一类「本机 curl 通、Python 不通」的排查面。
# ⚠️ 本批那条 ConnectError [WinError 10061] 的**真因是隧道掉了**（四个转发端口同时 000），
# 不是 localhost 解析问题——那条归因在抽取轮曾被我写重，已按现证收回。
NACOS_ADDR = os.environ.get("MALL_NACOS_ADDR", "127.0.0.1:8848")
NACOS_GROUP = os.environ.get("MALL_NACOS_GROUP", "DEFAULT_GROUP")
DATA_ID = os.environ.get("MALL_AI_DATA_ID", "mall-ai-dev.yaml")

# 契约面必填键。少任何一条 = 起不来，不做「先起来再说」。
REQUIRED_KEYS = (
    "mall.ai.llm.base-url",
    "mall.ai.llm.model",
    "mall.ai.llm.api-key",
    "mall.ai.internal.token",
    "mall.ai.portal.base-url",
)

# 🔴 批70 起的两个**可选**键 —— 刻意不进 REQUIRED_KEYS，理由写死在这里：
# 批66 已现证「配齐五键 ⇒ 服务起得来」，把它们改成必填会让那格回归（服务直接起不来）。
# 取值缺失时是**能力降级**而不是启动失败：没 search-base-url ⇒ java_client 的两个 ES 接口走 FULL 降级；
# 没 ticket-secret ⇒ 票仍走批66 的回源校验那条路。等 Nacos 发布完再考虑收成必填。
OPTIONAL_KEYS = (
    "mall.ai.search.base-url",
    "mall.ai.ticket.secret",
)


class ConfigError(RuntimeError):
    """配置缺失/不可读。只在启动期抛出，运行期不 catch。"""


@dataclass(frozen=True)
class Settings:
    llm_base_url: str
    llm_model: str
    llm_api_key: str
    internal_token: str
    portal_base_url: str
    data_id: str = DATA_ID
    # 可选（见 OPTIONAL_KEYS）：缺省 = 对应能力降级，不是启动失败
    search_base_url: str | None = None
    ticket_secret: str | None = None

    def fingerprint(self) -> dict[str, str]:
        """给 /health 用的无秘密指纹：只报主机与长度，不报值。"""
        return {
            "llmBaseHost": _host(self.llm_base_url),
            "llmModel": self.llm_model,
            "portalBaseHost": _host(self.portal_base_url),
            "searchBaseHost": _host(self.search_base_url) if self.search_base_url else "unset",
            "apiKeyLength": str(len(self.llm_api_key)),
            "internalTokenLength": str(len(self.internal_token)),
            "ticketSecretSet": "Y" if self.ticket_secret else "N",
            "dataId": self.data_id,
        }


def _host(url: str) -> str:
    without_scheme = url.split("://", 1)[-1]
    return without_scheme.split("/", 1)[0]


def _dig(tree: object, dotted: str) -> object:
    node = tree
    for part in dotted.split("."):
        if not isinstance(node, dict) or part not in node:
            return None
        node = node[part]
    return node


def fetch_raw_config(addr: str = NACOS_ADDR, group: str = NACOS_GROUP, data_id: str = DATA_ID) -> str:
    """Nacos v1 读接口。v3 的 console/admin 口要么 404 要么 403，只有 v1 可用（docs/architecture.md:75）。"""
    url = f"http://{addr}/nacos/v1/cs/configs"
    try:
        resp = httpx.get(url, params={"dataId": data_id, "group": group}, timeout=8.0)
    except httpx.HTTPError as e:
        raise ConfigError(f"读不到 Nacos（{addr}）：{type(e).__name__}；第一动作是确认 `ssh -fN mallcloud` 在跑") from e
    if resp.status_code != 200:
        raise ConfigError(f"Nacos 返回 HTTP {resp.status_code}，dataId={data_id} 大概还不存在")
    return resp.text


def _optional(tree: object, dotted: str) -> str | None:
    """可选键：缺/空都回 None（**不当**成缺键，也不给默认值）。"""
    value = _dig(tree, dotted)
    text = str(value).strip() if value else ""
    return text or None


def parse_config(text: str) -> Settings:
    try:
        tree = yaml.safe_load(text)
    except yaml.YAMLError as e:  # 语法错也要说人话，别把整份配置（含密钥）带进异常消息
        raise ConfigError(f"Nacos 内容不是合法 YAML：{type(e).__name__}") from e
    missing = [key for key in REQUIRED_KEYS if not _dig(tree, key)]
    if missing:
        raise ConfigError("mall-ai-dev.yaml 缺键（不给默认值，缺就起不来）：" + "、".join(missing))
    return Settings(
        llm_base_url=str(_dig(tree, "mall.ai.llm.base-url")).rstrip(),
        llm_model=str(_dig(tree, "mall.ai.llm.model")).strip(),
        llm_api_key=str(_dig(tree, "mall.ai.llm.api-key")).strip(),
        internal_token=str(_dig(tree, "mall.ai.internal.token")).strip(),
        portal_base_url=str(_dig(tree, "mall.ai.portal.base-url")).rstrip(),
        search_base_url=_optional(tree, "mall.ai.search.base-url"),
        ticket_secret=_optional(tree, "mall.ai.ticket.secret"),
    )


def load_settings() -> Settings:
    return parse_config(fetch_raw_config())
