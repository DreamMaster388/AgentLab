#!/usr/bin/env python3
"""Mock worker：仿 MyCode worker 的主循环，对 AgentLab 干活中间全用 sleep 代替。

用途：本地/端到端验证 claim → heartbeat → complete 的整套协议交互，不需要 Docker、
不需要真实生成与判分。可同时启动多个实例（各自 `worker_id`，缺省按进程自动唯一）。

用法（系统 `python3` 即可，只需已装的 requests）：

    python3 scripts/mock_worker.py \
        --base-url http://127.0.0.1:8080 \
        [--worker-id mock-1] \
        [--executors swebench_generate,swebench_judge] \
        [--work-seconds 3] \
        [--heartbeat-interval 10] \
        [--fail] [--empty-patch] [--count 1]

主循环与 MyCode 的 worker 一致：
  claim（长轮询）→ 领取到任务后起心跳线程定期续租 → sleep 代替生成/判分 → complete 回传。

默认成功结果：生成任务回 `ok` + 具体字符串 `model_patch`；判分任务回 `ok` + 布尔
`resolved`。`--fail` 全部回 `error`；`--empty-patch` 生成回 `ok` 但 `model_patch` 为空串。
`attempt` 与 `worker_id` 用领取时授予的值原样回传。
"""

from __future__ import annotations

import argparse
import json
import os
import socket
import sys
import threading
import time
import uuid
from typing import Any, Sequence

try:
    import requests
except ImportError as exc:  # pragma: no cover
    raise SystemExit(f"缺少 requests: {exc}")

DEFAULT_BASE_URL = "http://127.0.0.1:8080"
DEFAULT_EXECUTORS = ("swebench_generate", "swebench_judge")
CLAIM_POLL_TIMEOUT = 30.0
REQUEST_TIMEOUT = 40.0
CLAIM_HTTP_TIMEOUT = 35.0
COMPLETE_ATTEMPTS = 3
COMPLETE_RETRY_DELAY = 1.0

# 生成任务成功时的示例补丁（真实字符串，不是空串）
SAMPLE_MODEL_PATCH = (
    "diff --git a/astropy/modeling/separable.py b/astropy/modeling/separable.py\n"
    "--- a/astropy/modeling/separable.py\n"
    "+++ b/astropy/modeling/separable.py\n"
    "@@ -1,1 +1,1 @@\n"
    "-old\n"
    "+new\n"
)


class LeaseLost(Exception):
    """平台回 410：租约失效，停止该任务。"""


class Unavailable(Exception):
    """平台暂不可用（网络错误或 5xx）：退避重试。"""


class Rejected(Exception):
    """平台回 4xx（非 410）：请求被拒，不重试。"""


class MockClient:
    def __init__(self, base_url: str) -> None:
        self.base_url = base_url.rstrip("/")

    def claim(self, worker_id: str, executors: Sequence[str]) -> dict[str, Any] | None:
        url = f"{self.base_url}/api/tasks/claim"
        payload = {
            "worker_id": worker_id,
            "executors": list(executors),
            "wait_seconds": 0,
        }
        try:
            response = requests.post(url, json=payload, timeout=CLAIM_HTTP_TIMEOUT)
        except requests.RequestException as exc:
            raise Unavailable(f"claim 请求失败: {exc}") from exc
        if response.status_code == 204:
            return None
        self._raise_for_status(response)
        try:
            return response.json()
        except ValueError as exc:
            raise Rejected(f"claim 响应不是 JSON: {exc}") from exc

    def heartbeat(self, task_id: str, worker_id: str, attempt: int) -> dict[str, Any]:
        url = f"{self.base_url}/api/tasks/{task_id}/heartbeat"
        try:
            response = requests.post(
                url,
                json={"worker_id": worker_id, "attempt": attempt},
                timeout=REQUEST_TIMEOUT,
            )
        except requests.RequestException as exc:
            raise Unavailable(f"heartbeat 请求失败: {exc}") from exc
        self._raise_for_status(response)
        return response.json()

    def complete(
        self,
        task_id: str,
        worker_id: str,
        attempt: int,
        status: str,
        result: dict[str, Any],
    ) -> dict[str, Any]:
        url = f"{self.base_url}/api/tasks/{task_id}/complete"
        try:
            response = requests.post(
                url,
                json={
                    "worker_id": worker_id,
                    "attempt": attempt,
                    "status": status,
                    "result": result,
                },
                timeout=REQUEST_TIMEOUT,
            )
        except requests.RequestException as exc:
            raise Unavailable(f"complete 请求失败: {exc}") from exc
        self._raise_for_status(response)
        return response.json()

    @staticmethod
    def _raise_for_status(response: "requests.Response") -> None:
        if 200 <= response.status_code < 300:
            return
        detail = ""
        try:
            data = response.json()
            if isinstance(data, dict):
                detail = str(data.get("detail") or data.get("error") or "")
        except ValueError:
            detail = (response.text or "").strip()[:200]
        if response.status_code == 410:
            raise LeaseLost(detail or "租约已失效")
        if response.status_code >= 500:
            raise Unavailable(detail or f"HTTP {response.status_code}")
        raise Rejected(f"HTTP {response.status_code}: {detail}")


class Heartbeat:
    """任务执行期间按间隔续租；收到 410 等终态错误就停。"""

    def __init__(self, client: MockClient, worker_id: str, task_id: str, attempt: int, interval: float) -> None:
        self._client = client
        self._worker_id = worker_id
        self._task_id = task_id
        self._attempt = attempt
        self._interval = interval
        self._stop = threading.Event()
        self.lost = threading.Event()
        self._thread: threading.Thread | None = None

    def start(self) -> None:
        self._thread = threading.Thread(target=self._loop, daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=5)

    def _loop(self) -> None:
        while not self._stop.is_set():
            try:
                self._client.heartbeat(self._task_id, self._worker_id, self._attempt)
            except LeaseLost:
                self.lost.set()
                return
            except Unavailable:
                pass
            except Rejected:
                self.lost.set()
                return
            if self._stop.wait(self._interval):
                return


def build_result(executor: str, payload: dict[str, Any], *, fail: bool, empty_patch: bool) -> tuple[str, dict[str, Any]]:
    instance_id = str(payload.get("instance_id") or "")
    if fail:
        return "error", {"instance_id": instance_id, "error": "mock worker forced failure"}
    if executor == "swebench_judge":
        return "ok", {"instance_id": instance_id, "resolved": True}
    model_patch = "" if empty_patch else SAMPLE_MODEL_PATCH
    return "ok", {"instance_id": instance_id, "model_patch": model_patch}


def run_once(
    client: MockClient,
    *,
    worker_id: str,
    executors: Sequence[str],
    work_seconds: float,
    heartbeat_interval: float,
    fail: bool,
    empty_patch: bool,
) -> bool:
    task = client.claim(worker_id, executors)
    if task is None:
        return False

    task_id = str(task["task_id"])
    executor = str(task["executor"])
    attempt = int(task["attempt"])
    payload = dict(task.get("payload") or {})

    heartbeat = Heartbeat(client, worker_id, task_id, attempt, heartbeat_interval)
    heartbeat.start()
    try:
        # sleep 代替真实生成/判分工作；期间心跳线程续租
        deadline = time.monotonic() + work_seconds
        while time.monotonic() < deadline and not heartbeat.lost.is_set():
            time.sleep(min(0.2, max(0.0, deadline - time.monotonic())))
    finally:
        heartbeat.stop()

    if heartbeat.lost.is_set():
        print(f"[mock-worker {worker_id}] 任务 {task_id} 租约失效，放弃提交", file=sys.stderr)
        return True

    status, result = build_result(executor, payload, fail=fail, empty_patch=empty_patch)
    complete_with_retry(client, task_id, worker_id, attempt, status, result)
    return True


def complete_with_retry(
    client: MockClient,
    task_id: str,
    worker_id: str,
    attempt: int,
    status: str,
    result: dict[str, Any],
) -> None:
    for i in range(1, COMPLETE_ATTEMPTS + 1):
        try:
            response = client.complete(task_id, worker_id, attempt, status, result)
            print(
                f"[mock-worker {worker_id}] 任务 {task_id} 提交成功: {json.dumps(response, ensure_ascii=False)}",
                flush=True,
            )
            return
        except Unavailable as exc:
            if i >= COMPLETE_ATTEMPTS:
                print(f"[mock-worker {worker_id}] 任务 {task_id} 提交失败放弃: {exc}", file=sys.stderr)
                return
            time.sleep(COMPLETE_RETRY_DELAY * (2 ** (i - 1)))
        except (LeaseLost, Rejected) as exc:
            print(f"[mock-worker {worker_id}] 任务 {task_id} 提交被拒: {exc}", file=sys.stderr)
            return


def default_worker_id() -> str:
    return f"mock-{socket.gethostname()}-{os.getpid()}-{uuid.uuid4().hex[:6]}"


def parse_args(argv: Sequence[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="AgentLab mock worker（sleep 代替真实工作）")
    parser.add_argument("--base-url", default=os.environ.get("AGENTLAB_BASE_URL", DEFAULT_BASE_URL))
    parser.add_argument("--worker-id", default=None, help="缺省按 hostname-pid-短UUID 自动唯一")
    parser.add_argument(
        "--executors",
        default=",".join(DEFAULT_EXECUTORS),
        help="逗号分隔的声明能力集，缺省两种执行器都报",
    )
    parser.add_argument("--work-seconds", type=float, default=3.0, help="sleep 代替工作的秒数")
    parser.add_argument("--heartbeat-interval", type=float, default=10.0, help="心跳续租间隔秒数")
    parser.add_argument("--fail", action="store_true", help="所有任务回 error")
    parser.add_argument("--empty-patch", action="store_true", help="生成 ok 但 model_patch 为空串")
    parser.add_argument("--count", type=int, default=0, help="处理 N 条任务后退出；0 表示一直跑")
    parser.add_argument("--poll-interval", type=float, default=1.0, help="无任务时轮询等待秒数")
    return parser.parse_args(argv)


def main(argv: Sequence[str] | None = None) -> int:
    args = parse_args(argv)
    worker_id = args.worker_id or default_worker_id()
    executors = [e.strip() for e in args.executors.split(",") if e.strip()]
    if not executors:
        raise SystemExit("--executors 不能为空")
    client = MockClient(args.base_url)
    print(
        f"[mock-worker {worker_id}] 启动: base_url={args.base_url} executors={executors} "
        f"work_seconds={args.work_seconds} heartbeat={args.heartbeat_interval}",
        flush=True,
    )
    processed = 0
    while True:
        try:
            handled = run_once(
                client,
                worker_id=worker_id,
                executors=executors,
                work_seconds=args.work_seconds,
                heartbeat_interval=args.heartbeat_interval,
                fail=args.fail,
                empty_patch=args.empty_patch,
            )
        except Unavailable as exc:
            print(f"[mock-worker {worker_id}] 平台不可用，稍后再试: {exc}", flush=True)
            time.sleep(args.poll_interval)
            continue
        except Rejected as exc:
            print(f"[mock-worker {worker_id}] 平台拒绝: {exc}", file=sys.stderr)
            return 1
        if handled:
            processed += 1
            if args.count and processed >= args.count:
                return 0
        else:
            time.sleep(args.poll_interval)


if __name__ == "__main__":
    sys.exit(main())
