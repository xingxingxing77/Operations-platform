"""批273 守卫：`probes/p8_hybrid_real.py` 是**破坏性流程**（DELETE → 建 → 灌 → 跑 → drop），
只许碰它自己的索引名。

背景（一手事故）：2026-10-10 批273 盲跑 p8 时它还在用生产名 `ai_product_vector` —— 跑完把生产索引
**净删掉**（恢复 = 跑 `jobs.embedding_job` 的 product 面：`run_tick` 检测空态 → 建索引 + 从 `pms` 重 embed 20 条；
恢复用时 ~1 分钟、无数据损失——内容全部由 `pms` 重建）。根治 = 探针改用 `p8_probe_vector`，
本判据把"⛔ 不许换回生产名"钉在源码上（同批270 `main.py` 不许出现 `field_overrides` 的源码级判据同族）。
"""

from pathlib import Path

P8 = Path(__file__).resolve().parents[1] / 'probes' / 'p8_hybrid_real.py'


def test_p8_probe_targets_only_its_own_index():
    src = P8.read_text(encoding='utf-8')
    assert "INDEX = 'p8_probe_vector'" in src, 'p8 的索引名常量不见了（被改名还是被删？）'
    for bad in ("DELETE', f'{ES}/ai_product_vector", "index='ai_product_vector'",
                'index="ai_product_vector"', "EsHybrid(client, ES, rrf_k"):
        assert bad not in src, f'p8 探针又指向/隐式落到生产索引：{bad!r}'
