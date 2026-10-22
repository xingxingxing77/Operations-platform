"""检索面：归一化 → 双路召回（BM25 + kNN）→ 客户端 RRF 融合 → 结果缓存。

热路径不调用 LLM：本包不许出现任何网络客户端或模型调用，
`tests/test_retrieval_normalize.py` 里有一条源码扫描断言在守住这个约束。
"""
