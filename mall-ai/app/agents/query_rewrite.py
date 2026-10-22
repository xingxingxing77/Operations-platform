"""多轮导购的查询改写：把带指代/省略的口语补成可独立检索的句子。

背景：导购的检索式此前只由 `build_query` 拼 `scene + category`（见 `shopping_guide.py`），
槽位非空时不用用户原话 ⇒ 多轮里「这个多少钱」「那有便宜点的吗」这类话进不了检索式。

两档方案，都不新增模型调用：
- 主方案（搭车）：回答那一发的 prompt 追加一段输出协议（`REWRITE_INSTRUCTION`），让模型
  在正文前吐一行 `<rewrite>一句可独立检索的话</rewrite>`；应用层把这行截走（不进入用户
  可见流），存入按 `thread_id` 的缓存，下一轮检索前取用。不产生额外调用。
- 兜底方案（`fallback_query`，零模型调用）：本轮没有缓存改写、而用户话里有指代/省略词时，
  用画像里最近的 `category`/`scene` 把这句补成独立检索式；画像里没有就不补。

约束：检索层零改动；`has_evidence` 照常拦截改写式；归一与缓存键照常走 `normalize_query`。
日志只记长度与 hash，不记用户原话全文。
"""
from __future__ import annotations

import hashlib
import logging
from collections import OrderedDict

LOGGER = logging.getLogger(__name__)

REWRITE_OPEN = "<rewrite>"
REWRITE_CLOSE = "</rewrite>"
_HEAD_CAP = 400          # 头部缓冲上限：超过仍未闭合就判定"模型没按协议来"，已缓冲内容原样放行（不吞正文）
_CACHE_LIMIT = 256       # 缓存条目上界：长跑进程不许无限累积会话条目

#: 附加在系统提示词末尾的输出协议。只加在本就要调用模型的导购轮次上（main.py 里按 agent_path 门控）。
REWRITE_INSTRUCTION = (
    "\n\n回答的最前面单独输出一行 <rewrite>...</rewrite>：里面是一句**脱离上下文也能独立检索**的中文问法"
    "（把上一句里指代的东西说清楚，例如「500 元以内的蓝牙耳机」）。该行只给系统用，不要解释它，"
    "然后照常回答用户。"
)

#: 兜底补全的触发词：指代 / 省略 / 比较级追问。命中任何一个才考虑补全（不是每句都补）。
ANAPHORA = ("这个", "这款", "这台", "它", "他", "上面的", "上面那", "那个", "那款", "那些",
            "便宜点", "便宜些", "更便宜", "有没有便宜", "还有别的", "换个", "别的")

_TOPIC_SLOTS = ("category", "scene")   # 话题维度：指纹只由这两槽组成（budget 变化不算换题）

#: 场景词表的唯一来源是 shopping_guide.SCENE_WORDS，不在这里复制副本（副本会随时间漂移）
from app.agents.shopping_guide import SCENE_WORDS as _SCENE_WORDS  # noqa: E402


def topic_fingerprint(prefs: dict | None) -> str:
    """话题指纹：只由 `category`/`scene` 两槽组成。

    不含 budget 的原因：缓存里的改写式是上一轮产生、给下一轮用的，而下一轮最常见的形状是
    「那有便宜点的吗」（预算/价格槽变了、话题没变）⇒ 把 budget 放进指纹会让命中几乎永远是 miss。
    """
    p = prefs or {}
    joined = "|".join(f"{k}={str(p.get(k) or '').strip()}" for k in _TOPIC_SLOTS)
    return hashlib.sha1(joined.encode("utf-8")).hexdigest()[:16]


class RewriteCache:
    """`thread_id → 改写式` 的缓存：一轮有效（`take` 即取走）+ 话题不符即丢 + 有界 LRU。"""

    def __init__(self, limit: int = _CACHE_LIMIT) -> None:
        self._limit = limit
        self._store: "OrderedDict[str, tuple[str, str]]" = OrderedDict()

    def put(self, thread_id: str, fingerprint: str, query: str) -> None:
        if not thread_id or not query:
            return
        self._store[thread_id] = (fingerprint, query.strip())
        self._store.move_to_end(thread_id)
        while len(self._store) > self._limit:
            self._store.popitem(last=False)

    def take(self, thread_id: str, fingerprint: str) -> str:
        """命中就取走（一轮有效）；话题指纹不符 ⇒ 当作过期噪声丢弃，返回空串。"""
        got = self._store.pop(thread_id, None)
        if not got:
            return ""
        fp, query = got
        if fp != fingerprint:
            LOGGER.info("rewrite dropped for thread=%s len=%d (topic changed)", thread_id, len(query))
            return ""
        LOGGER.info("rewrite hit thread=%s len=%d sha8=%s", thread_id, len(query), _sha8(query))
        return query

    def drop(self, thread_id: str) -> None:
        self._store.pop(thread_id, None)

    def __len__(self) -> int:
        return len(self._store)


#: 进程内单例。改写式是会话态：不跨 thread 复用，也不写进 checkpoint 快照。
cache = RewriteCache()


def fallback_query(text: str, stored: dict | None, conflict: str = "") -> str:
    """兜底方案：把两类形状的口语补成独立检索式；补不出来就返回空串（逐字退回原来的行为）。

    ① 指代/省略词（「这个多少钱」「那有便宜点的吗」）⇒ 用画像里的话题补；
    ② 场景省略（「通勤的呢」）⇒ 类目取画像、场景取这句话里出现的那个词。
    `conflict`（本轮话术里抽到的类目）与画像类目不一致 ⇒ 判定为换题，不补：
    多轮测试集实测，没有这道守卫时，6 条换题负例里有 3 条会被旧话题污染（检索式指向错误的品类）。
    """
    t = (text or "").strip()
    if not t:
        return ""
    p = stored or {}
    said = (conflict or "").strip()
    stored_cat = str(p.get("category") or "").strip()
    if said and stored_cat and said != stored_cat:
        return ""                                        # 换题 ⇒ 旧话题是噪声，不能拿去补
    scene_tail = ""
    if any(k in t for k in ANAPHORA):
        topic = " ".join(w for w in (stored_cat, str(p.get("scene") or "").strip()) if w)
        if not topic:
            return ""
        return f"{topic} {t}".strip()
    for s in _SCENE_WORDS:                               # ②「X 的呢」：X 就是本轮要的场景
        if t.startswith(s) and t[len(s):].strip() in ("的呢", "的呢", "的"):
            if not stored_cat:
                return ""
            return f"{stored_cat} {s} {t}".strip()
    return ""


class HeadStripper:
    """把流式正文开头的 `<rewrite>…</rewrite>` 行截走；截不到就把内容一字不少地放行。

    `_HEAD_CAP` 存在的原因：模型不按协议时（返回别的标签、或把 `<rewrite>` 当成正文里的字符）
    不能无限缓冲 ⇒ 到上限就把已缓冲的内容原样吐出去，代价只是这一轮没有改写，而不是把答案吞了。
    """

    def __init__(self) -> None:
        self._buf = ""
        self._done = False          # 已经截过改写行（或已判定没有）⇒ 之后全部直通
        self._eat_nl = False        # 协议行的换行终止符不属于正文（模型可能把 </rewrite> 单独发一块）
        self.rewrite = ""

    def feed(self, piece: str) -> str:
        if self._done:
            if self._eat_nl and piece:
                piece = piece.lstrip("\r\n")
                self._eat_nl = False
            return piece
        self._buf += piece
        end = self._buf.find(REWRITE_CLOSE)
        if end != -1:
            start = self._buf.find(REWRITE_OPEN)
            if start == -1 or start > end:
                # 只出现闭标签、或闭在前开在后 ⇒ 不是我们的协议，原样放行
                return self._release()
            inner = self._buf[len(REWRITE_OPEN):end]
            rest = self._buf[end + len(REWRITE_CLOSE):]
            self.rewrite = inner.strip()
            self._buf = rest.lstrip("\r\n")
            self._done = True
            # 闭标签恰好在分块末尾 ⇒ 终止换行还在下一块里，标记吃掉一次（实测过分块形状）
            self._eat_nl = (rest == "" or self._buf == "")
            LOGGER.info("rewrite captured len=%d sha8=%s", len(self.rewrite), _sha8(self.rewrite))
            return self._buf
        # 还没见到闭标签：先排掉"肯定不是改写"的两种形状
        if len(self._buf) >= _HEAD_CAP:
            return self._release()
        if REWRITE_OPEN not in self._buf and not REWRITE_OPEN.startswith(self._buf.strip()):
            return self._release()
        if "\n" in self._buf and not self._buf.strip().startswith(REWRITE_OPEN):
            return self._release()
        return ""

    def flush(self) -> str:
        return "" if self._done else self._release()

    def _release(self) -> str:
        out, self._buf = self._buf, ""
        self._done = True
        return out


def _sha8(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()[:8]
