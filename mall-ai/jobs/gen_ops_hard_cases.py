# -*- coding: utf-8 -*-
"""P2-3 硬题集 48 案生成器（P0-2 PREREG 的样本真源）。

组成（全部与旧 173/留出 32 的 case_id 不相交）：
- 仓外评测集 ADV 29 + B_edge 4（33 案，硬在对抗/边界，不在旧 173 里）；
- 从 ADV/B 的 21 个模板中各取 1 案，克隆成 15 个新订单槽的新案（只跑 15 个模板）。
共 48 案。模板只取仓外 ADV/B 的 21 个（`script` 字段指向仓内 SCRIPT_TABLE 的剧本键）。
⛔ 本脚本只读仓外评测集，只写仓内 `evals/ops_diagnosis_hard_cases.json`。
"""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BASE = ROOT / "mall-ai" / "evals" / "ops_diagnosis_cases.json"
DEFAULT_EXT = Path("E:/java-agent/mall-dev-评测集/cases")
OUT = ROOT / "mall-ai" / "evals" / "ops_diagnosis_hard_cases.json"
CLONES = 15
SLOT_BASE = 3001
ORDER_BASE = 90000


def _load(path: Path) -> dict:
    return json.loads(path.read_text(encoding="utf-8"))


def _case_ids(doc: dict) -> list[str]:
    return [str(c["case_id"]) for c in doc.get("cases") or []]


def _sample_sha(ids: list[str]) -> str:
    return hashlib.sha256(json.dumps(ids, ensure_ascii=False).encode("utf-8")).hexdigest()


def build(ext_dir: Path) -> tuple[dict, dict]:
    base = _load(BASE)
    adv = _load(ext_dir / "ADV_adversarial.json")
    edge = _load(ext_dir / "B_edge.json")
    old_ids = set(_case_ids(_load(ext_dir / "L3_e2e.json"))) | set(_case_ids(_load(ext_dir / "H_holdout.json")))

    templates: dict[str, dict] = {}
    for doc in (adv, edge):
        for tpl in doc.get("templates") or []:
            templates[str(tpl["template_id"])] = dict(tpl)
    hyp = dict(base.get("hypothesis_root_causes") or {})
    hyp.update(adv.get("hypothesis_root_causes") or {})
    hyp.update(edge.get("hypothesis_root_causes") or {})

    sources = [dict(c) for c in (adv.get("cases") or []) + (edge.get("cases") or [])]
    for case in sources:
        case.pop("ext", None)
    by_template: dict[str, dict] = {}
    for case in sorted(sources, key=lambda c: (str(c["template_id"]), str(c["case_id"]))):
        by_template.setdefault(str(case["template_id"]), case)

    clones: list[dict] = []
    for i, tpl_id in enumerate(sorted(by_template)[:CLONES]):
        src = by_template[tpl_id]
        case = json.loads(json.dumps(src, ensure_ascii=False))
        case["case_id"] = f"HARD-{tpl_id}-01"
        case["order_slot"] = SLOT_BASE + i
        case["order_id"] = ORDER_BASE + i
        case["order_sn"] = f"HARD-{i + 1:02d}"
        case["repeats"] = 1
        incident = dict(case.get("incident") or {})
        incident["incident_no"] = f"INC-HARD-{i + 1:02d}"
        incident["order_id"] = case["order_id"]
        incident["order_sn"] = case["order_sn"]
        case["incident"] = incident
        clones.append(case)

    cases = sources + clones
    ids = [str(c["case_id"]) for c in cases]
    overlap = sorted(set(ids) & old_ids)
    if overlap:
        raise SystemExit(f"硬题集与旧 173/留出 32 的 case_id 重叠：{overlap[:5]}")
    if len(ids) != 48 or len(set(ids)) != 48:
        raise SystemExit(f"硬题集应为 48 个唯一 case（实得 {len(ids)}/{len(set(ids))}）")
    if len(by_template) < CLONES:
        raise SystemExit(f"ADV/B 模板不足 {CLONES} 个（实得 {len(by_template)}）")

    doc = {
        "version": "hard-48-2026-11-20",
        "layer": "H4_hard_48",
        "source": "仓外 ADV_adversarial 29 + B_edge 4 + 15 个新槽克隆；模板来自同两文件（script 指向仓内剧本）",
        "description": "P0-2 PREREG 冻结样本：对抗/边界 33 案 + 15 个新订单槽克隆；与旧 173/留出 32 的 case_id 零重叠",
        "sample_sha256": _sample_sha(ids),
        "sample_ids": ids,
        "hypothesis_root_causes": hyp,
        "templates": list(templates.values()),
        "cases": cases,
    }
    meta = {"count": len(ids), "adv": len(adv.get("cases") or []), "edge": len(edge.get("cases") or []),
            "clones": len(clones), "templates": len(templates), "sample_sha256": doc["sample_sha256"],
            "sample_ids": ids}
    return doc, meta


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="生成 P2-3 硬题集 48 案")
    ap.add_argument("--ext", default=str(DEFAULT_EXT), help="仓外评测集 cases 目录（只读）")
    ap.add_argument("--out", default=str(OUT))
    args = ap.parse_args(argv)
    doc, meta = build(Path(args.ext))
    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(doc, ensure_ascii=False, indent=1) + "\n", encoding="utf-8")
    print(json.dumps({k: meta[k] for k in ("count", "adv", "edge", "clones", "templates")}, ensure_ascii=False))
    print("sample_sha256", meta["sample_sha256"])
    print("out", out)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
