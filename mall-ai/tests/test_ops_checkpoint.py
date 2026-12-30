# -*- coding: utf-8 -*-
"""P2-1 断点续跑底座：证据/事件去重、7 天 GC、夺权后 resume 接线。

不连库、不起容器；图级 resume 见 `test_ops_diagnosis.py::test_graph_resumes_from_checkpoint_after_crash`。
"""

from __future__ import annotations

from app import ops_events
from app.agents import ops_diagnosis
from jobs import ops_checkpoint_gc, ops_diagnose


def test_evidence_log_dedupes_same_canonical_payload_and_hydrates():
    persisted: list[dict] = []

    def persist(row: dict) -> int:
        persisted.append(row)
        return 100 + len(persisted)

    log = ops_diagnosis.EvidenceLog(7, persist=persist)
    first = log.sink({"domain": "A", "source_type": 1, "reference_id": "order:11",
                      "payload": {"data": {"status": 0}, "observed_at": "t1"}})
    again = log.sink({"domain": "A", "source_type": 1, "reference_id": "order:11",
                      "payload": {"data": {"status": 0}, "observed_at": "t2"}})
    changed = log.sink({"domain": "A", "source_type": 1, "reference_id": "order:11",
                        "payload": {"data": {"status": 1}, "observed_at": "t3"}})
    assert first == again == 101
    assert changed == 102
    assert len(persisted) == 2

    hydrated_persist: list[dict] = []
    resumed = ops_diagnosis.EvidenceLog(7, persist=lambda row: hydrated_persist.append(row) or 999)
    resumed.hydrate([{"id": 55, "domain": "A", "source_type": 1,
                      "reference_id": "order:11", "payload": {"data": {"status": 0}}}])
    replayed = resumed.sink({"domain": "A", "source_type": 1, "reference_id": "order:11",
                             "payload": {"data": {"status": 0}, "fetched_at": "t9"}})
    assert replayed == 55
    assert hydrated_persist == []


def test_event_writer_skips_events_already_in_the_run():
    existing = [{"event": "node_started", "data": {"runId": 7, "node": "analyze", "seq": 11}}]
    persisted: list[dict] = []
    seqs = iter([12, 13])
    writer = ops_events.OpsEventWriter(
        run_id=7, persist=lambda event: persisted.append(event) or next(seqs),
        existing_events=existing)
    duplicate = writer.append({"event": "node_started", "data": {"runId": 7, "node": "analyze"}})
    assert duplicate["data"]["seq"] == 11
    assert persisted == []
    fresh = writer.append({"event": "node_completed", "data": {"runId": 7, "node": "analyze"}})
    assert fresh["data"]["seq"] == 12
    assert len(persisted) == 1


async def test_checkpoint_gc_deletes_only_listed_terminal_threads(monkeypatch):
    deleted: list[str] = []

    class _Saver:
        async def adelete_thread(self, thread_id: str) -> None:
            deleted.append(thread_id)

    monkeypatch.setattr(ops_checkpoint_gc, "terminal_run_ids", lambda settings, days: [3, 4])
    result = await ops_checkpoint_gc.cleanup(None, retention_days=7, saver=_Saver())
    assert result["deleted"] == 2
    assert deleted == ["ops-run-3", "ops-run-4"]


async def test_resume_expired_run_takes_over_and_resumes(monkeypatch):
    calls: dict = {}

    class _Runtime:
        worker_id = "w"
        lease_seconds = 60

        def load_run(self, run_id):
            return {"status": 2}

        def lifecycle(self, **kwargs):
            assert kwargs["op"] == 3
            return {"result_code": "TAKEN_OVER", "new_fence": 5, "actual_status": 2}

    async def fake_run(run_id, **kwargs):
        calls.update({"run_id": run_id, **kwargs})
        return {"result": "DONE", "run_id": run_id}

    monkeypatch.setattr(ops_diagnose, "run_diagnosis", fake_run)

    class _Saver:
        """AG-P2：续跑前比对 checkpoint 里的场景 digest；这里给当前注册表 digest 走主路径。"""

        async def aget_tuple(self, thread):
            from app.ops_registry import current_registry
            digest = current_registry().registry.digest()

            class _Tuple:
                checkpoint = {"channel_values": {
                    "scenario": {"kind": "resolved", "registry_digest": digest}}}

            return _Tuple()

        async def adelete_thread(self, thread_id):
            pass

    out = await ops_diagnose.resume_expired_run(
        9, runtime=_Runtime(), checkpointer=_Saver(), model_version="m")
    assert out["result"] == "DONE" and out["resumed"] is True
    assert calls["claim_fence"] == 5
    assert calls["checkpointer"] is not None


async def test_worker_recover_uses_resume_when_checkpointer_present(monkeypatch):
    from jobs.ops_worker import DiagnosisWorker, WorkerCandidates

    calls: dict = {}

    async def fake_resume(run_id, **kwargs):
        calls.update({"run_id": run_id, **kwargs})
        return {"result": "DONE", "resumed": True}

    monkeypatch.setattr(ops_diagnose, "resume_expired_run", fake_resume)

    class _Runtime:
        worker_id = "w"
        lease_seconds = 60

    worker = DiagnosisWorker(
        runtime=_Runtime(),
        candidates_fn=lambda: WorkerCandidates(claimable=[], queue_expired=[], recoverable=[9]),
        executor_factory=lambda: None, usage_getter=lambda: None, model_version="m",
        cancel_check_factory=lambda run_id: (lambda: False),
        checkpointer=object())
    out = await worker.run_once()
    assert out["recovered"] == ["DONE"]
    assert calls["run_id"] == 9
    assert calls["checkpointer"] is not None


async def test_resume_expired_run_cancelling_finishes_cancelled():
    deleted: list[str] = []

    class _Saver:
        async def adelete_thread(self, thread_id: str) -> None:
            deleted.append(thread_id)

    class _Runtime:
        worker_id = "w"
        lease_seconds = 60

        def load_run(self, run_id):
            return {"status": 6}

        def lifecycle(self, **kwargs):
            if kwargs["op"] == 3:
                return {"result_code": "TAKEN_OVER", "new_fence": 7, "actual_status": 6}
            if kwargs["op"] == 4:
                return {"result_code": "FINISHED", "actual_status": 7}
            raise AssertionError(kwargs)

    out = await ops_diagnose.resume_expired_run(9, runtime=_Runtime(), checkpointer=_Saver())
    assert out["result"] == "RECOVERED" and out["final_status"] == 7
    assert deleted == ["ops-run-9"]
