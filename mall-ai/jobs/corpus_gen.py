"""合成语料生成器 —— AI/RAG 优化战役 阶段0-1 的数据面。

为什么要有它（一手读数，不是推断）：可检语料现在是**商品 20 / FAQ 16 / 评价 0**
（`plan/04` §6.5①，种子 `document/sql/mall.sql` 里 `pms_product` 只有 38 行），
而 `plan/04` §6.5② 拍板 B 原话是「语料 <300 条时测出来的是噪声」「语料只有 20 条时阶段一等于空转」
⇒ 在这份语料上，`rrf_k` / 候选池 / 字段权重 / 精排 这些调参点**改与不改都读不出差别**，
优化就成了信仰。本文件解决的就是「没有数据量去证伪」这一件事。

🔴 **构造即标注**：查询不是事后找人标的，而是**从已知文档反推**出来的 —— 生成那一刻就知道
ground truth（该命中哪几条、各值多少分）。这是唯一能在零人工、零 LLM 花费下把标注集做到千条级的路子，
也是 L1 检索指标（recall@k / MRR / nDCG@k）能成立的前提。

三条口径：
  1. **确定性**：同一个 `--seed` 两次生成逐字节相同（判据①）⇒ 语料产物不进 git，只进 seed + 计数。
  2. **零服务、零 LLM、零 DDL**：本文件只写本地文件；灌库/灌索引是**另一批**，且执行权在用户
     （`--emit-sql` 只产纸面 SQL 与回滚脚本，⛔ 不连库）。
  3. **判别力自带阳性对照**：`price` 类查询的标注集里必须**同时存在**超预算的同品类文档
     （判据④），否则「按预算筛」那条断言恒真、测不出东西 —— 这正是本仓 §6.2「变异证明」的口径。

用法：
    python jobs/corpus_gen.py --products 10000 --queries 1000 --seed 20261009 --out bench/out
    python jobs/corpus_gen.py --products 500 --queries 80 --seed 1 --out /tmp/x --emit-sql
"""

from __future__ import annotations

import argparse
import json
import math
import random
from collections.abc import Iterable
from dataclasses import dataclass, field
from pathlib import Path

# 🔴 专用 id 段位：远高于种子库的 AUTO_INCREMENT=46（现值 id 1~45），
#    于是「回滚」是一条带双守卫的 DELETE（id 段位 AND 货号前缀），⛔ 不需要人工挑行。
ID_FLOOR = 900_001
ID_CEIL = 999_999
SN_PREFIX = "AIBENCH"

# 类目骨架取自真种子（`document/sql/mall.sql` 的 `pms_product_category`，40 行里的叶子名逐字照抄）
# ⇒ 生成的语料与库里那 38 行**同一个类目词表**，`normalize` 的类目拆词才量得准。


@dataclass(frozen=True)
class LeafCat:
    """一个叶子类目 = 一组同分布的商品。"""

    name: str                       # 真类目名（逐字来自种子）
    parent: str
    brands: tuple[tuple[str, str], ...]   # (中文名, 英文名/型号词) —— 英文名喂 crosslingual 查询
    price: tuple[float, float]
    attrs: tuple[str, ...]          # 规格/功能词（进 name 与 keywords）
    scenes: tuple[str, ...]         # 场景词（进 sub_title；与 `shopping_guide.SCENE_WORDS` 有交集）
    unit: str = "件"


LEAVES: tuple[LeafCat, ...] = (
    LeafCat("T恤", "服装", (("优衣库", "UNIQLO"), ("李宁", "LINING"), ("耐克", "Nike"), ("海澜之家", "HLA")),
            (39, 399), ("纯棉", "重磅", "宽松", "圆领", "印花", "速干", "透气"),
            ("通勤", "运动", "学生", "旅行")),
    LeafCat("外套", "服装", (("波司登", "BOSIDENG"), ("耐克", "Nike"), ("优衣库", "UNIQLO")),
            (199, 1999), ("防风", "加厚", "轻薄", "连帽", "冲锋", "保暖"),
            ("通勤", "旅行", "运动")),
    LeafCat("休闲裤", "服装", (("优衣库", "UNIQLO"), ("海澜之家", "HLA"), ("李宁", "LINING")),
            (79, 599), ("直筒", "弹力", "薄款", "工装", "束脚"),
            ("通勤", "办公", "学生")),
    LeafCat("牛仔裤", "服装", (("李维斯", "Levis"), ("杰克琼斯", "JackJones"), ("海澜之家", "HLA")),
            (129, 799), ("直筒", "修身", "水洗", "破洞", "高腰"),
            ("通勤", "学生")),
    LeafCat("衬衫", "服装", (("海澜之家", "HLA"), ("优衣库", "UNIQLO"), ("罗蒙", "ROMON")),
            (89, 699), ("免烫", "商务", "条纹", "长袖", "纯棉"),
            ("办公", "通勤")),
    LeafCat("男鞋", "服装", (("耐克", "Nike"), ("阿迪达斯", "Adidas"), ("李宁", "LINING"), ("安踏", "ANTA")),
            (199, 1599), ("跑步", "缓震", "透气", "复古", "轻便", "防滑"),
            ("跑步", "运动", "通勤", "旅行")),
    LeafCat("手机通讯", "手机数码", (("小米", "Redmi"), ("华为", "HUAWEI"), ("苹果", "iPhone"), ("三星", "Samsung")),
            (899, 12999), ("5G", "12+256GB", "8+128GB", "长续航", "快充", "大底主摄", "曲面屏"),
            ("办公", "学生", "游戏", "拍照")),
    LeafCat("手机配件", "手机数码", (("绿联", "UGREEN"), ("安克", "Anker"), ("倍思", "Baseus")),
            (19, 599), ("快充", "无线", "防摔", "磁吸", "20000mAh", "数据线"),
            ("通勤", "旅行", "办公")),
    LeafCat("影音娱乐", "手机数码", (("索尼", "Sony"), ("漫步者", "EDIFIER"), ("BOSE", "BOSE"), ("华为", "HUAWEI")),
            (99, 3999), ("蓝牙", "主动降噪", "入耳式", "头戴式", "长续航", "低延迟", "Hi-Res"),
            ("降噪", "听歌", "通勤", "运动", "游戏")),
    LeafCat("摄影摄像", "手机数码", (("佳能", "Canon"), ("尼康", "Nikon"), ("索尼", "Sony"), ("大疆", "DJI")),
            (1299, 29999), ("微单", "单反", "全画幅", "4K", "防抖", "长焦", "无人机"),
            ("拍照", "旅行", "学生")),
    LeafCat("数码配件", "手机数码", (("罗技", "Logitech"), ("雷蛇", "Razer"), ("闪迪", "SanDisk")),
            (29, 1299), ("机械键盘", "无线鼠标", "U盘", "扩展坞", "Type-C", "静音"),
            ("办公", "游戏", "学生")),
    LeafCat("智能设备", "手机数码", (("小米", "Xiaomi"), ("华为", "HUAWEI"), ("华米", "Amazfit")),
            (149, 2999), ("手环", "手表", "心率", "血氧", "GPS", "扫地机器人"),
            ("运动", "跑步", "通勤")),
    LeafCat("电视", "家用电器", (("海信", "Hisense"), ("TCL", "TCL"), ("索尼", "Sony"), ("小米", "Xiaomi")),
            (999, 19999), ("65英寸", "75英寸", "4K", "120Hz", "全面屏", "语音"),
            ("办公", "游戏", "听歌")),
    LeafCat("空调", "家用电器", (("格力", "GREE"), ("美的", "Midea"), ("海尔", "Haier")),
            (1599, 12999), ("1.5匹", "3匹", "变频", "新风", "自清洁", "静音"),
            ("办公", "学生")),
    LeafCat("洗衣机", "家用电器", (("海尔", "Haier"), ("小天鹅", "LittleSwan"), ("美的", "Midea")),
            (899, 9999), ("滚筒", "10公斤", "变频", "除菌", "洗烘一体"),
            ("办公",)),
    LeafCat("冰箱", "家用电器", (("海尔", "Haier"), ("美的", "Midea"), ("西门子", "Siemens")),
            (1299, 15999), ("对开门", "十字四门", "风冷无霜", "501升", "变频", "母婴"),
            ("办公",)),
    LeafCat("厨卫大电", "家用电器", (("老板", "ROBAM"), ("方太", "FOTILE"), ("万和", "Vanward")),
            (799, 8999), ("油烟机", "燃气灶", "热水器", "大吸力", "天然气", "恒温"),
            ("办公",)),
    LeafCat("厨房小电", "家用电器", (("美的", "Midea"), ("九阳", "Joyoung"), ("苏泊尔", "SUPOR")),
            (99, 1999), ("电饭煲", "破壁机", "空气炸锅", "多功能", "低糖", "大容量"),
            ("办公", "学生")),
    LeafCat("生活电器", "家用电器", (("戴森", "Dyson"), ("美的", "Midea"), ("飞利浦", "Philips")),
            (99, 4999), ("吸尘器", "加湿器", "电风扇", "无线", "除螨", "静音"),
            ("办公", "通勤")),
    LeafCat("个护健康", "家用电器", (("飞利浦", "Philips"), ("松下", "Panasonic"), ("飞科", "FLYCO")),
            (59, 2999), ("电动牙刷", "剃须刀", "吹风机", "声波", "负离子", "快充"),
            ("通勤", "旅行", "学生")),
    LeafCat("厨房卫浴", "家具家装", (("九牧", "JOMOO"), ("箭牌", "ARROW"), ("摩恩", "Moen")),
            (199, 6999), ("花洒", "马桶", "水龙头", "恒温", "增压", "陶瓷"),
            ("办公",)),
    LeafCat("灯饰照明", "家具家装", (("欧普", "OPPLE"), ("雷士", "NVC"), ("飞利浦", "Philips")),
            (49, 2999), ("吸顶灯", "台灯", "护眼", "三色变光", "无频闪", "智能"),
            ("办公", "学生")),
    LeafCat("五金工具", "家具家装", (("博世", "Bosch"), ("得力", "Deli"), ("史丹利", "Stanley")),
            (29, 2999), ("电钻", "扳手", "螺丝刀", "工具箱", "锂电", "多功能"),
            ("办公", "入门")),
    LeafCat("卧室家具", "家具家装", (("全友", "QUANU"), ("林氏", "Linshi"), ("源氏木语", "Genji")),
            (599, 9999), ("实木床", "床垫", "衣柜", "乳胶", "1.8米", "储物"),
            ("办公", "轻度")),
    LeafCat("客厅家具", "家具家装", (("全友", "QUANU"), ("林氏", "Linshi"), ("顾家", "KUKA")),
            (799, 19999), ("布艺沙发", "茶几", "电视柜", "科技布", "可拆洗", "组合"),
            ("办公", "轻度")),
    LeafCat("全新整车", "汽车用品", (("比亚迪", "BYD"), ("特斯拉", "Tesla"), ("五菱", "Wuling")),
            (39999, 299999), ("纯电", "混动", "续航600km", "四驱", "家用", "智能座舱"),
            ("通勤", "旅行")),
    LeafCat("车载电器", "汽车用品", (("飞利浦", "Philips"), ("米其林", "Michelin"), ("纽曼", "Newsmy")),
            (99, 2999), ("行车记录仪", "车载充电器", "胎压监测", "4K", "夜视", "无线"),
            ("通勤", "旅行")),
    LeafCat("维修保养", "汽车用品", (("壳牌", "Shell"), ("美孚", "Mobil"), ("博世", "Bosch")),
            (49, 1999), ("机油", "全合成", "5W-30", "刹车片", "雨刷", "滤芯"),
            ("通勤", "入门")),
    LeafCat("汽车装饰", "汽车用品", (("3M", "3M"), ("米其林", "Michelin"), ("雅兰", "Yalan")),
            (39, 1999), ("脚垫", "座垫", "遮阳", "全包围", "皮革", "无味"),
            ("通勤", "旅行")),
    LeafCat("平板电脑", "电脑办公", (("苹果", "iPad"), ("华为", "HUAWEI"), ("小米", "Xiaomi"), ("三星", "Samsung")),
            (999, 12999), ("11英寸", "128GB", "护眼屏", "手写笔", "二合一", "高刷"),
            ("学生", "办公", "游戏", "拍照")),
    LeafCat("笔记本", "电脑办公", (("联想", "Lenovo"), ("戴尔", "Dell"), ("华硕", "ASUS"), ("苹果", "MacBook")),
            (2999, 24999), ("轻薄本", "游戏本", "16G+512G", "i7", "R7", "独显", "2.8K屏"),
            ("办公", "学生", "游戏", "轻度", "入门")),
    LeafCat("硬盘", "电脑办公", (("西部数据", "WD"), ("希捷", "Seagate"), ("三星", "Samsung"), ("闪迪", "SanDisk")),
            (199, 4999), ("1TB", "2TB", "移动固态", "NVMe", "读写7000MB", "加密"),
            ("办公", "游戏", "学生")),
)

# 别名/同义表：既喂 `keywords`（BM25 的 keywords^2 与归一层的 lexicon 材料），
# 也用来生成 `paraphrase` 类查询。⚠️ 只放**真同义**，不放"相关"—— 放相关词会让标注失去意义。
ALIASES: dict[str, tuple[str, ...]] = {
    "手机通讯": ("智能手机", "移动电话", "手机"),
    "笔记本": ("手提电脑", "笔记本电脑", "笔电"),
    "电视": ("彩电", "智能电视", "电视机"),
    "影音娱乐": ("耳机", "无线耳机", "蓝牙耳机", "音箱"),
    "平板电脑": ("平板", "pad"),
    "男鞋": ("运动鞋", "跑鞋", "鞋子"),
    "T恤": ("短袖", "体恤", "T恤衫"),
    "冰箱": ("电冰箱", "冰柜"),
    "空调": ("冷气机", "空气调节器"),
    "摄影摄像": ("相机", "单反", "微单"),
    "个护健康": ("牙刷", "剃须刀", "电吹风"),
    "硬盘": ("固态硬盘", "移动硬盘", "SSD"),
}

# 形近/同音错字表（typo 类查询用）。⛔ 只做单字替换，不改词长 —— 改词长会把"错别字"变成"另一个词"。
TYPO_MAP: dict[str, str] = {
    "机": "鸡", "脑": "恼", "耳": "而", "鞋": "斜", "衫": "山", "箱": "湘", "调": "条",
    "盘": "盆", "灯": "登", "床": "窗", "沙": "纱", "刀": "到", "刷": "耍", "视": "是",
}

# 口语包装模板（colloquial 类）：真实用户不会说"蓝牙耳机 主动降噪"，会说一整句。
COLLOQUIAL: tuple[str, ...] = (
    "有没有{price_hint}{scene}用的{q}啊",
    "我想买个{q}，主要{scene}用，{price_hint}有推荐吗",
    "帮我看看{q}哪个好一点，{scene}的时候用",
    "{q}有什么好的推荐不？预算{budget}左右",
    "麻烦推荐一下{scene}能用的{q}",
)

# 不存在的品类（noanswer 类）：🔴 这一类的价值是**测"该说没有的时候有没有说没有"**，
#    标注里 relevant 恒为空 ⇒ 任何非空召回都是错。仓里 `cs.py:54` 那条 SHOP_NOT_FOUND_PHRASE
#    就是为了这个形状（2026-10-01 活体现证：库里 0 耳机时 kNN 仍给 5 条，端出了鞋和 T 恤）。
NO_ANSWER: tuple[str, ...] = (
    "有没有卖火箭的", "宠物恐龙多少钱", "二手拖拉机", "有没有宇航服",
    "核反应堆家用款", "恐龙化石摆件", "时光机", "有没有卖直升机的",
)


@dataclass
class Doc:
    """一条合成商品（字段面与 `ai_product_vector` / `pms` 索引对齐，⛔ 不发明新字段）。"""

    id: int
    name: str
    sub_title: str
    keywords: str
    category_name: str
    parent_name: str
    brand_cn: str
    brand_en: str
    price: float
    pic: str
    publish_status: int
    delete_status: int
    sale: int
    stock: int
    unit: str
    attrs: tuple[str, ...] = field(default_factory=tuple)
    scenes: tuple[str, ...] = field(default_factory=tuple)


def _price(rng: random.Random, lo: float, hi: float) -> float:
    """对数均匀分布：真实价格不是均匀的（便宜的多、贵的少），均匀分布会让"按预算筛"的判据失真。"""
    return round(math.exp(rng.uniform(math.log(lo), math.log(hi))), 2)


def _name(rng: random.Random, leaf: LeafCat, brand_cn: str, attrs: tuple[str, ...]) -> str:
    """四种标题形态，覆盖真实电商的写法差异（形态单一会让 BM25 白捡便宜）。"""
    a = list(attrs)
    kind = rng.randrange(4)
    if kind == 0:
        return f"{brand_cn} {a[0]}{leaf.name} {a[1] if len(a) > 1 else ''}".strip()
    if kind == 1:
        return f"{brand_cn}{leaf.name}{' ' + a[0] if a else ''} 官方旗舰店正品"
    if kind == 2:
        return f"{brand_cn} {leaf.name} {' '.join(a[:3])}"
    return f"{' '.join(a[:2])} {brand_cn}{leaf.name}"


def gen_products(count: int, seed: int, *, off_shelf_ratio: float = 0.03,
                 deleted_ratio: float = 0.01) -> list[Doc]:
    """生成 `count` 条商品。

    🔴 **刻意混进下架与已删除的文档**（`off_shelf_ratio` / `deleted_ratio`）：
       `es_hybrid.knn()` 那一路**不带 filter**（`app/retrieval/es_hybrid.py:114-118`，
       只有 `bm25()` 带 `publish_status=1 / delete_status=0`），语料里没有下架品 ⇒ 这个缺口
       **永远测不出来**（判据恒真）。这就是 §6.2「变异证明」在数据面的同一条口径。
    """
    rng = random.Random(seed)
    docs: list[Doc] = []
    seen_names: set[str] = set()
    for i in range(count):
        leaf = LEAVES[i % len(LEAVES)]            # 轮转取样 ⇒ 各类目条数均衡，⛔ 不按权重（权重会让长尾类目召不到）
        brand_cn, brand_en = leaf.brands[rng.randrange(len(leaf.brands))]
        attrs = tuple(rng.sample(leaf.attrs, k=min(len(leaf.attrs), rng.randint(2, 4))))
        name = _name(rng, leaf, brand_cn, attrs)
        while name in seen_names:                   # 重名会让"精确标题查询"的 ground truth 变成多条 ⇒ 必须唯一
            name = _name(rng, leaf, brand_cn, attrs) + f" {rng.randrange(2, 99)}代"
        seen_names.add(name)
        scenes = tuple(rng.sample(leaf.scenes, k=min(len(leaf.scenes), rng.randint(1, 2))))
        price = _price(rng, *leaf.price)
        alias = ALIASES.get(leaf.name, ())
        keywords = ",".join(dict.fromkeys([*alias, brand_en, *attrs, leaf.name]))
        roll = rng.random()
        publish = 0 if roll < off_shelf_ratio else 1
        delete = 1 if roll >= 1 - deleted_ratio else 0
        docs.append(Doc(
            id=ID_FLOOR + i, name=name,
            sub_title=f"{' '.join(scenes)}{' ' if scenes else ''}{' '.join(attrs[:2])} 官方直营 全国联保",
            keywords=keywords, category_name=leaf.name, parent_name=leaf.parent,
            brand_cn=brand_cn, brand_en=brand_en, price=price,
            pic=f"http://localhost:9000/mall/images/aibench/{ID_FLOOR + i}.png",
            publish_status=publish, delete_status=delete,
            sale=rng.randint(0, 5000), stock=rng.randint(0, 500), unit=leaf.unit,
            attrs=attrs, scenes=scenes,
        ))
    return docs


def _live(docs: list[Doc]) -> list[Doc]:
    """只在**上架且未删除**的文档里选 ground truth —— 标注必须与商品面的 filter 同口径。"""
    return [d for d in docs if d.publish_status == 1 and d.delete_status == 0]


def _typo(rng: random.Random, text: str) -> str:
    hits = [(i, ch) for i, ch in enumerate(text) if ch in TYPO_MAP]
    if not hits:
        return text
    i, ch = hits[rng.randrange(len(hits))]
    return text[:i] + TYPO_MAP[ch] + text[i + 1:]


def _paraphrase(rng: random.Random, leaf_name: str) -> str:
    alias = ALIASES.get(leaf_name)
    return rng.choice(alias) if alias else leaf_name


def _by_sale(docs: Iterable[Doc]) -> list[Doc]:
    """按销量降序。**只为输出稳定**（判据①确定性），⛔ 不再是「取前几条」的截断位。

    🔴 **批262 取消了这里的封顶**（原值 `MAX_RELEVANT_PER_QUERY = 8`）—— 那是量具缺陷，不是相关性好。
    一手读数（1 万条基准索引，`plan/04` §7.5 批261 那一行）：封顶时只标了「销量前 8」，而同词面在索引里
    真有 **303~2696** 条候选（21 条抽样：`attr-94` 12/1601、`colloquial-46` 9/2696、`price-43` 8/303），
    检索器没有任何依据知道是哪 8 条 ⇒ recall@10 量的是「有没有恰好撞到我挑的那 8 条」，
    期望 ≈ `10/N`（`attr` 观测 0.0413 正对上 N≈300 的预测 0.033），⛔ 不是排序质量。
    补齐成**同词面全池**之后：nDCG@10 不再被分母绑住（IDCG 取理想前 10 ⇒ 前 10 名都在池内即满分），
    recall@10 仍有 `k/N` 的结构上限，但那一档由 `evals/retrieval_metrics.py` 的 `recallCeiling` 同栏摆出来，
    加上不受分母绑住的 `precision`（= 前 k 名里落在池内的比例），A/B 就看这两栏。
    ⛔ 分级规则（3/2/1 各档**指什么**）本批一字未动，只去掉截断位 —— 前后差要能归因到「封顶」这一件事。
    """
    return sorted(docs, key=lambda d: -d.sale)


def gen_queries(docs: list[Doc], count: int, seed: int) -> list[dict]:
    """按 9 类难度反推标注查询。每类**等量**（除不尽的余数摊给前几类）。

    标注形状：`relevant = {str(doc_id): gain}`，gain 分级（3=完全对题 / 2=同品类对题 / 1=弱相关）
    ⇒ nDCG@k 才有意义（二元标注下 nDCG 退化成 recall 的变体）。
    🔴 集合型那几档（attr/paraphrase/colloquial/price/crosslingual）的标注 = **同词面全池**，⛔ 不封顶
       （批262；理由与读数见 `_by_sale` 的说明）。后果要在指标侧同读两栏才看得清：`recall@10` 的结构上限
       是 `k/|pool|`（池子几百条时必然 tiny），而 nDCG@10 的上限仍是 1.0 ⇒ A/B 认 nDCG 与 precision。
    """
    rng = random.Random(seed + 7919)
    pool = _live(docs)
    by_leaf: dict[str, list[Doc]] = {}
    for d in pool:
        by_leaf.setdefault(d.category_name, []).append(d)
    leaf_of = {leaf.name: leaf for leaf in LEAVES}
    # 🔴 小语料（几十条）时不是每个类目都够 4 条 ⇒ 退到"有文档的类目"，⛔ 不许 IndexError 崩掉整个生成
    usable = [k for k, v in by_leaf.items() if len(v) >= 4] or [k for k, v in by_leaf.items() if v]
    if not usable:
        return []
    types = ("exact", "attr", "paraphrase", "typo", "colloquial",
             "price", "crosslingual", "noanswer", "longtail")
    per = max(1, count // len(types))
    out: list[dict] = []
    seq: dict[str, int] = {}
    # 🔴 所有 id 一律落成**字符串**（`relevant` 的键、`sourceDocs`、`overBudgetDocs`）。
    #    批211 活体现证过这个坑：真 ES 回 int、标注文件写 str ⇒ `{26} & {"26"} = ∅`，每条 recall 假 0，
    #    而那会被读成"检索质量差"。归一只在这一处做，⛔ 不许让消费方各自 str()。
    id_keys = ("sourceDocs", "overBudgetDocs")

    def emit(qtype: str, text: str, relevant: dict[str, int], **extra) -> None:
        for key in id_keys:
            if key in extra:
                extra[key] = [str(i) for i in extra[key]]
        seq[qtype] = seq.get(qtype, 0) + 1
        out.append({"id": f"{qtype}-{seq[qtype]}", "type": qtype, "text": text,
                    "relevant": {str(k): int(v) for k, v in relevant.items()},
                    "expectZero": not relevant, **extra})

    for qtype in types:
        n = per + (1 if qtype in types[:count - per * len(types)] else 0)
        for _ in range(n):
            if len(out) >= count:
                return out
            leaf = rng.choice(usable)
            group = by_leaf[leaf]
            if qtype == "exact":
                d = rng.choice(group)
                emit("exact", d.name, {d.id: 3}, sourceDocs=[d.id])
            elif qtype == "attr":
                attr = rng.choice(leaf_of[leaf].attrs)
                strong = [d for d in group if attr in d.attrs]
                if not strong:
                    continue                      # 这个类目里没人带这个属性 ⇒ 标注会是空的，跳过（不硬凑）
                weak = [d for d in group if d not in strong]
                emit("attr", f"{leaf} {attr}",
                     {**{d.id: 3 for d in _by_sale(strong)}, **{d.id: 1 for d in _by_sale(weak)}},
                     attr=attr, category=leaf)
            elif qtype == "paraphrase":
                d = rng.choice(group)
                head = d.attrs[0] if d.attrs else ""
                # 🔴 成员判定 = 「带着 head 这个词」，⛔ 不是「head 恰好在 attrs[0]」：查询文本里出现的就是
                #    这个词本身，属性排在第 2、3 位的文档同样对题。按位置判会把**检索对了的文档标成无关**
                #    （量具反过来惩罚正确结果）；截断位一去掉，这条不修就长成新的封顶来源。
                peers = [x for x in group if x is not d and head and head in x.attrs]
                emit("paraphrase", f"{_paraphrase(rng, leaf)} {head}".strip(),
                     {d.id: 3, **{x.id: 2 for x in _by_sale(peers)}},
                     sourceDocs=[d.id])
            elif qtype == "typo":
                # 🔴 只在"标题里真有可改错字"的文档里挑：否则 `_typo` 原样返回，
                #    这一类就退化成 exact 的副本（判据恒真、没有牙）⇒ 宁缺勿假。
                #    本类目里没有就**退到全池**挑（1 万条语料上按类目挑只有 80/111 条，样本白丢三成）。
                cands = [d for d in group if any(ch in TYPO_MAP for ch in d.name)] or \
                        [d for d in pool if any(ch in TYPO_MAP for ch in d.name)]
                if not cands:
                    continue
                d = rng.choice(cands)
                emit("typo", _typo(rng, d.name), {d.id: 3}, sourceDocs=[d.id])
            elif qtype == "colloquial":
                d = rng.choice(group)
                scene = d.scenes[0] if d.scenes else "办公"
                budget = int(d.price * rng.choice((1.2, 1.5, 2.0)))
                text = rng.choice(COLLOQUIAL).format(
                    q=_paraphrase(rng, leaf), scene=scene, budget=budget,
                    price_hint=f"{budget}元以内 " if rng.random() < 0.5 else "")
                peers = [x for x in group if x is not d and x.price <= budget]
                emit("colloquial", text, {d.id: 3, **{x.id: 2 for x in _by_sale(peers)}},
                     sourceDocs=[d.id], budget=budget)
            elif qtype == "price":
                # 🔴 阳性对照在这：`over` 是**同品类但超预算**的文档，必须存在（判据④）——
                #    没有它们，"按预算筛"这条查询就没有判别力，召回全对也可能是运气。
                cap = _price(rng, *leaf_of[leaf].price)
                within = [d for d in group if d.price <= cap]
                over = [d for d in group if d.price > cap]
                if len(within) < 3 or not over:
                    continue
                emit("price", f"{int(cap)}元以内的{leaf}",
                     {d.id: 3 for d in _by_sale(within)},
                     budget=int(cap), overBudgetDocs=[d.id for d in over[:8]], category=leaf)
            elif qtype == "crosslingual":
                cands = [d for d in group if d.brand_en]
                d = rng.choice(cands)
                peers = [x for x in cands if x is not d and x.brand_en == d.brand_en]
                emit("crosslingual", f"{d.brand_en} {leaf}".strip(),
                     {d.id: 3, **{x.id: 2 for x in _by_sale(peers)}}, sourceDocs=[d.id])
            elif qtype == "noanswer":
                emit("noanswer", rng.choice(NO_ANSWER), {})
            else:  # longtail：稀有属性组合 + 长标题，测深池召回
                d = max(group, key=lambda x: len(x.name))
                emit("longtail", f"{d.brand_cn} {' '.join(d.attrs[:3])} {leaf}", {d.id: 3},
                     sourceDocs=[d.id])
    return out


_SQL_COLS = ("id", "brand_id", "product_category_id", "name", "pic", "product_sn",
             "delete_status", "publish_status", "new_status", "recommand_status", "verify_status",
             "sort", "sale", "price", "promotion_price", "sub_title", "original_price", "stock",
             "low_stock", "unit", "keywords", "brand_name", "product_category_name")


def _q(v: object) -> str:
    """SQL 字符串转义。🔴 只处理单引号与反斜杠 —— 合成语料里没有别的控制字符，
    ⛔ 不做"通用转义"（那会把口径搞成谁也说不清）。"""
    return "'" + str(v).replace("\\", "\\\\").replace("'", "''") + "'"


def emit_sql(docs: list[Doc], out_dir: Path) -> tuple[Path, Path]:
    """产 INSERT 与**回滚** SQL（纸面件，⛔ 本文件不连库、不执行）。"""
    ins = out_dir / "bench_insert.sql"
    rb = out_dir / "bench_rollback.sql"
    with ins.open("w", encoding="utf-8") as f:
        f.write("-- AI 基准语料（合成）。执行权在用户；回滚见 bench_rollback.sql\n")
        f.write("-- 🔴 双守卫标记：id 段位 %d~%d AND product_sn LIKE '%s-%%'\n" % (ID_FLOOR, ID_CEIL, SN_PREFIX))
        for i, d in enumerate(docs):
            # 🔴 brand_id / product_category_id 写 NULL：合成语料**不指向**真品牌与真类目行
            #    （指 0 会造出一个库里不存在的 id ⇒ admin 的类目/品牌筛选与 join 会读出怪东西）。
            #    类目**名**照写（`product_category_name`），那是 AI 商品面真正用到的那一列。
            vals = (d.id, "NULL", "NULL", _q(d.name), _q(d.pic), _q(f"{SN_PREFIX}-{d.id}"),
                    d.delete_status, d.publish_status, 0, 0, 1, 0, d.sale,
                    f"{d.price:.2f}", "NULL", _q(d.sub_title), f"{d.price * 1.2:.2f}", d.stock,
                    10, _q(d.unit), _q(d.keywords), _q(d.brand_cn), _q(d.category_name))
            f.write("INSERT INTO `pms_product` (%s) VALUES (%s);\n" % (", ".join(f"`{c}`" for c in _SQL_COLS),
                                                                       ", ".join(str(v) for v in vals)))
    with rb.open("w", encoding="utf-8") as f:
        f.write("-- 回滚：只删本工装写进去的那些行（双守卫，⛔ 不许裸 DELETE）\n")
        f.write("DELETE FROM `pms_product` WHERE `id` BETWEEN %d AND %d AND `product_sn` LIKE '%s-%%';\n"
                % (ID_FLOOR, ID_CEIL, SN_PREFIX))
    return ins, rb


def es_docs(docs: list[Doc]) -> list[dict]:
    """ES 文档形状（与 `jobs/embedding_job.py` 落的那几列同名；`vec` 由灌索引那批补）。"""
    return [{"id": d.id, "product_id": d.id, "name": d.name, "subTitle": d.sub_title,
             "keywords": d.keywords, "categoryName": d.category_name, "price": d.price,
             "pic": d.pic, "publish_status": d.publish_status, "delete_status": d.delete_status,
             "brand": d.brand_cn, "sale": d.sale} for d in docs]


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="AI 基准语料与标注查询集生成器")
    ap.add_argument("--products", type=int, default=1000)
    ap.add_argument("--queries", type=int, default=200)
    ap.add_argument("--seed", type=int, default=20261009)
    ap.add_argument("--out", default="bench/out")
    ap.add_argument("--off-shelf-ratio", type=float, default=0.03)
    ap.add_argument("--deleted-ratio", type=float, default=0.01)
    ap.add_argument("--emit-sql", action="store_true", help="另外产 INSERT/回滚 SQL（仍不执行）")
    args = ap.parse_args(argv)

    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)
    docs = gen_products(args.products, args.seed, off_shelf_ratio=args.off_shelf_ratio,
                        deleted_ratio=args.deleted_ratio)
    queries = gen_queries(docs, args.queries, args.seed)

    with (out_dir / "corpus.jsonl").open("w", encoding="utf-8") as f:
        for d in es_docs(docs):
            f.write(json.dumps(d, ensure_ascii=False) + "\n")
    (out_dir / "queries.json").write_text(
        json.dumps({"version": 1, "seed": args.seed, "note": "构造即标注：relevant 由生成时的文档反推，gain 3/2/1 分级",
                    "cases": queries}, ensure_ascii=False, indent=1), encoding="utf-8")

    per_type: dict[str, int] = {}
    for q in queries:
        per_type[q["type"]] = per_type.get(q["type"], 0) + 1
    pools: dict[str, list[int]] = {}
    for q in queries:
        if q["relevant"]:
            pools.setdefault(q["type"], []).append(len(q["relevant"]))
    manifest = {
        "seed": args.seed, "products": len(docs), "queries": len(queries),
        "liveDocs": len(_live(docs)),
        "offShelf": sum(1 for d in docs if d.publish_status == 0),
        "deleted": sum(1 for d in docs if d.delete_status == 1),
        "idRange": [ID_FLOOR, ID_CEIL], "snPrefix": SN_PREFIX,
        "queriesPerType": per_type,
        "avgRelevantPerQuery": round(sum(len(q["relevant"]) for q in queries) / max(1, len(queries)), 2),
        "priceQueriesWithPositiveControl": sum(1 for q in queries if q.get("overBudgetDocs")),
        # 🔴 批262：标注池的**逐档尺寸**（取消封顶之后这一栏就是"池子有多大"的一手读数）。
        #    它决定哪一栏能当 A/B 判据：`recall@10` 的结构上限 = 10/池子，池子几百条时 recall 天然 tiny。
        "labelPoolPerType": {
            t: {"cases": len(v), "avg": round(sum(v) / len(v), 1), "max": max(v),
                "recallAt10Ceiling": round(sum(min(1.0, 10.0 / s) for s in v) / len(v), 4)}
            for t, v in sorted(pools.items()) if v},
    }
    sql_paths: list[str] = []
    if args.emit_sql:
        ins, rb = emit_sql(docs, out_dir)
        sql_paths = [str(ins), str(rb)]
    manifest["sql"] = sql_paths
    (out_dir / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=1), encoding="utf-8")
    print(json.dumps(manifest, ensure_ascii=False, indent=1))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
