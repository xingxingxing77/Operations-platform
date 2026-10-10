"""B6 查询改写接线（批288 · Wave B / B6 案 A 主 + 案 C 降级）。

**要修的形状**（`docs/operations/query-rewrite-plan.md` §1）：A4 导购的检索式只由 `build_query` 拼
`scene + category`（`shopping_guide.py:99-103`），槽位非空时**连用户原话都不用** ⇒
多轮里「这个多少钱」「那有便宜点的吗」这类话术进不了检索式。

**两档，都不新增模型调用**：
- **A 案（搭车）**：回答那一发的 prompt 多一段输出协议，让模型**在正文前**吐一行
  `<rewrite>一句可独立检索的话</rewrite>`；应用层把这行截走（⛔ 不进用户可见流），
  存进 `thread_id` 级缓存 ⇒ **下一轮**检索前取用。零新增调用（§7 D 定稿那条"不额外加调用"没被破）。
- **C 案（零 LLM 兜底）**：本轮没有缓存改写、而用户话里有指代/省略词 ⇒ 用画像里最近的
  `category/scene` 把这句补成 standalone 检索式（不猜品类，⛔ 表里没有就不补）。

三条不破（§3）：A2 检索层零改动、`has_evidence` 照常拦改写式、归一/缓存键照常走 `normalize_query`。
红线（§6）：日志只记**长度与 hash**，⛔ 不记用户原话全文。
"""
from __future__ import annotations

import hashlib
import logging
from collections import OrderedDict

LOGGER = logging.getLogger(__name__)

REWRITE_OPEN = "<rewrite>"
REWRITE_CLOSE = "</rewrite>"
_HEAD_CAP = 400          # 缓冲上限：超过还没闭合 ⇒ 判定"模型没按协议来"，原样放行（⛔ 不许吞正文）
_CACHE_LIMIT = 256       # 有界：进程长跑不许无上限攒线程

#: 搭在系统提示词尾巴上的输出协议。只加在**这一发已经要调 LLM 的 A4 轮**（`main.py` 里按 agent_path 门控）。
REWRITE_INSTRUCTION = (
    "\n\n回答的最前面单独输出一行 <rewrite>...</rewrite>：里面是一句**脱离上下文也能独立检索**的中文问法"
    "（把上一句里指代的东西说清楚，例如「500 元以内的蓝牙耳机」）。该行只给系统用，不要解释它，"
    "然后照常回答用户。"
)

#: C 案的触发词：指代 / 省略 / 比较级追问。命中任何一个才考虑补全（⛔ 不是任何一句都补）。
ANAPHORA = ("这个", "这款", "这台", "它", "他", "上面的", "上面那", "那个", "那款", "那些",
            "便宜点", "便宜些", "更便宜", "有没有便宜", "还有别的", "换个", "别的")

_TOPIC_SLOTS = ("category", "scene")   # 🔴 话题轴：只有这两槽进指纹（budget 变不算换题）

#: 场景词表**单一来源** = `shopping_guide.SCENE_WORDS`（⛔ 不在这里抄一份，抄了就会漂）
from app.agents.shopping_guide import SCENE_WORDS as _SCENE_WORDS  # noqa: E402


def topic_fingerprint(prefs: dict | None) -> str:
    """话题指纹 = 只由 `category/scene` 组成。

    为什么不含 budget：案 A 的改写是**上一轮**产的、给**下一轮**用，而下一轮最常见的形状就是
    「那有便宜点的吗」（预算/价格槽变了、话题没变）⇒ 把 budget 放进指纹会让命中几乎永远是 miss。
    """
    p = prefs or {}
    joined = "|".join(f"{k}={str(p.get(k) or '').strip()}" for k in _TOPIC_SLOTS)
    return hashlib.sha1(joined.encode("utf-8")).hexdigest()[:16]


class RewriteCache:
    """`thread_id → 改写式`，**一轮有效**（`take` 即摘走）+ 话题不符即丢 + 有界 LRU。"""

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
        """命中就摘走（一轮有效）；话题指纹不符 ⇒ 当噪声丢掉并回空。"""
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


#: 进程内单例（改写是会话态，⛔ 不许跨 thread 复用，也⛔ 不写进 checkpoint 快照）。
cache = RewriteCache()


def fallback_query(text: str, stored: dict | None, conflict: str = "") -> str:
    """C 案：两类形状补成 standalone 检索式；补不出来就回空串（逐字回退今天的行为）。

    ① 指代/省略词（「这个多少钱」「那有便宜点的吗」）⇒ 用画像里的话题补；
    ② 场景省略（「通勤的呢」）⇒ 类目取画像、场景取**这句话里**那个词。
    🔴 `conflict`（本轮话术里抽到的类目）与画像类目不一致 ⇒ **判定为换题，不补**：
       批289 的多轮集现证，没这道守卫时 6 条换题负类里有 3 条被旧话题污染（检索式指向错的那类东西）。
    """
    t = (text or "").strip()
    if not t:
        return ""
    p = stored or {}
    said = (conflict or "").strip()
    stored_cat = str(p.get("category") or "").strip()
    if said and stored_cat and said != stored_cat:
        return ""                                        # 换题 ⇒ 旧话题是噪声，⛔ 不许拿去补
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
    """把流式正文开头的 `<rewrite>…</rewrite>` 行截走；截不到就**一个字不少**地放行。

    为什么要有 `_HEAD_CAP`：模型不按协议时（回别的标签、或把 `<rewrite>` 当成正文里的字）
    不能无限缓冲 ⇒ 到上限就把已缓冲的内容原样吐出去，代价只是这一轮没有改写，不是把答案吞了。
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
            # 闭标签正好把这一块用完 ⇒ 终止换行还在后面那块里，标记吃一次（判据 splits2 现证）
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
