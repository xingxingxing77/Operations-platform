"""守卫 `probes/p8_hybrid_real.py`：它跑的是破坏性流程（删索引 → 建索引 → 灌数据 → 检索 → 删掉），
只允许操作自己的索引 `p8_probe_vector`。

这个守卫的来源：该探针曾使用生产索引名 `ai_product_vector`，跑完会把生产索引删掉。
当时的恢复办法是运行 `jobs/embedding_job` 的 product 面（`run_tick` 检测到索引为空时会重建索引，
并从 `pms` 的商品表重新 embed），耗时约 1 分钟，内容全部由 `pms` 重建，没有数据损失。
现在探针改用独立索引 `p8_probe_vector`，本用例直接在源码文本上检查它不许再指回生产索引名，
也检查它没有省略 index 参数而落回 `EsHybrid` 的默认索引。
"""

from pathlib import Path

P8 = Path(__file__).resolve().parents[1] / 'probes' / 'p8_hybrid_real.py'


def test_p8_probe_targets_only_its_own_index():
    """读探针源码文本比对：索引常量仍在，且没有出现指向生产索引的写法。"""
    src = P8.read_text(encoding='utf-8')
    assert "INDEX = 'p8_probe_vector'" in src, 'p8 的索引名常量不见了（被改名还是被删？）'
    for bad in ("DELETE', f'{ES}/ai_product_vector", "index='ai_product_vector'",
                'index="ai_product_vector"', "EsHybrid(client, ES, rrf_k"):
        assert bad not in src, f'p8 探针又指向/隐式落到生产索引：{bad!r}'
