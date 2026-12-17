"""校验 contracts/examples 下的示例是否符合 contracts/schemas 下的 schema。

用法（需要一个带 jsonschema 的解释器，系统 python3 通常已有）：
    /usr/bin/python3 contracts/validate.py

除正向校验示例外，还会跑一组反向用例，确保关键约束（result 必须是对象、
顶层未知字段拒绝、wait_seconds 上限、payload 不含 gold patch 等）真的生效。
"""

from __future__ import annotations

import json
import pathlib
import sys

from jsonschema import Draft7Validator, RefResolver

SCHEMA_DIR = pathlib.Path(__file__).parent / "schemas"
EXAMPLE_DIR = pathlib.Path(__file__).parent / "examples"

_cached: dict[str, dict] = {}


def _load_schemas() -> dict[str, dict]:
    docs = {}
    for path in SCHEMA_DIR.glob("*.json"):
        docs[path.name] = json.loads(path.read_text(encoding="utf-8"))
    return docs


def _validator(name: str) -> Draft7Validator:
    docs = _load_schemas()
    schema = docs[name]
    # 文件名与 $id 都注册，覆盖相对 $ref 与绝对 $id 两种写法
    store: dict[str, dict] = {}
    for key, value in docs.items():
        store[key] = value
        store[value["$id"]] = value
    resolver = RefResolver(base_uri=schema["$id"], referrer=schema, store=store)
    return Draft7Validator(schema, resolver=resolver)


def _example(rel: str) -> dict:
    return json.loads((EXAMPLE_DIR / rel).read_text(encoding="utf-8"))


def _accept(name: str, doc: dict, label: str) -> bool:
    errors = sorted(_validator(name).iter_errors(doc), key=lambda e: list(e.path))
    for error in errors:
        print(f"FAIL {label}: {list(error.path)} {error.message}")
    if errors:
        return False
    print(f"ok   {label}")
    return True


def _reject(name: str, doc: dict, label: str) -> bool:
    if _validator(name).is_valid(doc):
        print(f"FAIL {label}: 应当被拒绝但通过了")
        return False
    print(f"ok   {label} (被正确拒绝)")
    return True


def main() -> int:
    for name in _load_schemas():
        Draft7Validator.check_schema(_load_schemas()[name])
        print(f"schema-ok {name}")

    ok = True
    ok &= _accept("capability.schema.json", _example("claim/swebench-worker.json"),
                  "examples/claim/swebench-worker.json")
    ok &= _accept("task-envelope.schema.json", _example("task-envelope/astropy-12907.json"),
                  "examples/task-envelope/astropy-12907.json")
    ok &= _accept("task-envelope.schema.json", _example("task-envelope/astropy-12907-judge.json"),
                  "examples/task-envelope/astropy-12907-judge.json")
    ok &= _accept("complete-response.schema.json",
                  {"accepted": True, "judge_task_id": "b7d2e5f1-3c4a-4f8b-9d21-6e5a7c8b9d0e"},
                  "complete 响应带判分任务编号")
    ok &= _accept("complete-response.schema.json",
                  {"accepted": True, "judge_task_id": None},
                  "complete 响应无判分任务")
    ok &= _accept("task-result.schema.json", _example("complete/ok.json"),
                  "examples/complete/ok.json")
    ok &= _accept("task-result.schema.json", _example("complete/error.json"),
                  "examples/complete/error.json")
    ok &= _accept("agent-config.schema.json", _example("agent-config/full.json"),
                  "examples/agent-config/full.json")

    judge_envelope = _example("task-envelope/astropy-12907-judge.json")
    ok_result = _example("complete/ok.json")
    err_result = _example("complete/error.json")
    envelope = _example("task-envelope/astropy-12907.json")
    capability = _example("claim/swebench-worker.json")

    # 结果体是自由 JSON 对象：任意键、空对象都放行（内容由执行器的结果校验器决定）
    ok &= _accept("task-result.schema.json",
                  {"worker_id": "w", "attempt": 2, "status": "ok", "result": {}},
                  "结果体为空对象")
    ok &= _accept("task-result.schema.json",
                  {"worker_id": "w", "attempt": 2, "status": "ok", "result": {"unknown_metric": 12.5, "nested": {"k": [1]}}},
                  "结果体带未知键与嵌套")

    ok &= _accept("capability.schema.json",
                  {"worker_id": "w", "executors": ["swebench_generate", "swebench_judge"]},
                  "capability 两个执行器")
    ok &= _accept("capability.schema.json",
                  {"worker_id": "w", "executors": ["swebench_generate"], "wait_seconds": 0},
                  "capability wait_seconds=0")

    for mutate, label in (
        (lambda d: d.pop("result"), "缺 result"),
        (lambda d: d.update(result="text"), "result 不是对象"),
        (lambda d: d.update(result=None), "result 为 null"),
        (lambda d: d.update(status="done"), "status 非法"),
        (lambda d: d.pop("worker_id"), "缺 worker_id"),
        (lambda d: d.pop("attempt"), "缺 attempt"),
        (lambda d: d.update(attempt=0), "attempt 为 0"),
        (lambda d: d.update(attempt="1"), "attempt 是字符串"),
        (lambda d: d.update(attempt=1.5), "attempt 是小数"),
        (lambda d: d.update(instance_id="astropy__astropy-12907"), "顶层出现旧的执行器字段"),
        (lambda d: d.update(model_patch="diff"), "顶层出现旧的 model_patch"),
    ):
        doc = json.loads(json.dumps(ok_result))
        mutate(doc)
        ok &= _reject("task-result.schema.json", doc, label)

    ok &= _reject("task-result.schema.json",
                  {"worker_id": "", "attempt": 1, "status": "ok", "result": {}}, "worker_id 为空串")
    ok &= _reject("task-result.schema.json",
                  {"worker_id": "x" * 129, "attempt": 1, "status": "ok", "result": {}}, "worker_id 超长")

    for mutate, label in (
        (lambda d: d.update(wait_seconds=120), "wait_seconds 超上限"),
        (lambda d: d.update(executors=[]), "executors 为空"),
        (lambda d: d.update(executors=["swebench_unknown"]), "未知 executor"),
    ):
        doc = json.loads(json.dumps(capability))
        mutate(doc)
        ok &= _reject("capability.schema.json", doc, label)

    for mutate, label in (
        (lambda d: d["payload"].update(patch="diff --git ..."), "payload 含 gold patch"),
        (lambda d: d["payload"].update(test_files=[]), "payload 含已删除的 test_files"),
        (lambda d: d["payload"].pop("repo"), "payload 缺 repo"),
        (lambda d: d["payload"].pop("version"), "payload 缺 version"),
        (lambda d: d["payload"].pop("log_parser"), "payload 缺 log_parser"),
        (lambda d: d["payload"].pop("eval_type"), "payload 缺 eval_type"),
        (lambda d: d.pop("lease_seconds"), "envelope 缺 lease_seconds"),
        (lambda d: d.pop("attempt"), "envelope 缺 attempt"),
        (lambda d: d.update(attempt=0), "envelope 的 attempt 为 0"),
        (lambda d: d["payload"].update(model_patch="diff --git ..."), "生成载荷混入 model_patch"),
        (lambda d: d.update(source_task_id="8f3c2d1e-5a4b-4c7d-9e0f-1a2b3c4d5e6f"), "信封出现 source_task_id"),
    ):
        doc = json.loads(json.dumps(envelope))
        mutate(doc)
        ok &= _reject("task-envelope.schema.json", doc, label)

    # 判分信封：agent_config_id 必填但可为 null，载荷为 16 字段 + model_patch
    for mutate, label in (
        (lambda d: d["payload"].pop("model_patch"), "判分载荷缺 model_patch"),
        (lambda d: d["payload"].update(model_patch=7), "判分载荷 model_patch 不是字符串"),
        (lambda d: d["payload"].update(test_files=[]), "判分载荷含已删除的 test_files"),
        (lambda d: d.pop("agent_config_id"), "判分信封缺 agent_config_id 键"),
        (lambda d: d["payload"].update(patch="diff --git ..."), "判分载荷含 gold patch"),
        (lambda d: d.update(source_task_id="8f3c2d1e-5a4b-4c7d-9e0f-1a2b3c4d5e6f"), "判分信封出现 source_task_id"),
    ):
        doc = json.loads(json.dumps(judge_envelope))
        mutate(doc)
        ok &= _reject("task-envelope.schema.json", doc, label)

    ok &= _accept("task-envelope.schema.json",
                  {**json.loads(json.dumps(judge_envelope)), "payload": {
                      **judge_envelope["payload"], "model_patch": ""}},
                  "判分载荷 model_patch 允许空串")
    ok &= _accept("task-envelope.schema.json",
                  {**json.loads(json.dumps(envelope)), "payload": {
                      **envelope["payload"], "test_patch": "", "hints_text": "", "difficulty": "",
                      "FAIL_TO_PASS": [], "PASS_TO_PASS": []}},
                  "生成载荷空串与空数组可接受")

    for mutate, label in (
        (lambda d: d.pop("judge_task_id"), "complete 响应缺 judge_task_id"),
        (lambda d: d.update(judge_task_id=7), "complete 响应的 judge_task_id 不是字符串或 null"),
    ):
        doc = {"accepted": True, "judge_task_id": "b7d2e5f1-3c4a-4f8b-9d21-6e5a7c8b9d0e"}
        mutate(doc)
        ok &= _reject("complete-response.schema.json", doc, label)

    print("ALL PASS" if ok else "SOME FAILED")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
