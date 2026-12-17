#!/usr/bin/env python3
"""导入 SWE-bench Lite 全部 300 条实例到 dataset / dataset_instance 两张表。

用法（需要 agent_env，含 datasets / pyarrow）：

    ~/anaconda3/envs/agent_env/bin/python scripts/import_swebench_lite.py \
        [--arrow <swe-bench_lite-test.arrow>] [--dry-run] [--mysql "mysql -h127.0.0.1 -uroot -proot agentlab"]

数据来源：本机 Hugging Face 缓存快照的 SWE-bench Lite test split（arrow 文件），不联网；
缺省在常见缓存位置里查找，也可以用 `--arrow` 显式指定。

导入内容：
- dataset 一行：id = swebenchlite、name = SWE-bench Lite、
  revision = b0dde1093fe417d83b7184254edf8199c1f0dff5、instance_count = 300
- dataset_instance 300 行：id = swebenchlite:<instance_id>，
  data = 原始样本剔除 gold `patch` 后的 16 个字段

写库走本机 mysql 命令行客户端（不引入 Python 数据库驱动依赖），只发 SQL 不读回校验。
重复执行幂等：数据集行按主键 upsert，实例行先清空该数据集已有行再整批写入。
"""

from __future__ import annotations

import argparse
import json
import shutil
import subprocess
import sys
from pathlib import Path

DATASET_ID = "swebenchlite"
DATASET_NAME = "SWE-bench Lite"
DATASET_REVISION = "b0dde1093fe417d83b7184254edf8199c1f0dff5"
EXPECTED_INSTANCES = 300

# 原始样本剔除 gold patch 后的 16 个字段，与两份载荷校验器同形。
DATA_KEYS = (
    "instance_id",
    "image",
    "problem_statement",
    "eval_script",
    "test_patch",
    "FAIL_TO_PASS",
    "PASS_TO_PASS",
    "repo",
    "version",
    "log_parser",
    "eval_type",
    "base_commit",
    "environment_setup_commit",
    "created_at",
    "difficulty",
    "hints_text",
)

BLANKABLE_KEYS = ("test_patch", "hints_text", "difficulty")
STRING_ARRAY_KEYS = ("FAIL_TO_PASS", "PASS_TO_PASS")

DEFAULT_ARROW_PATHS = (
    "~/.cache/huggingface/datasets/SWE-bench___swe-bench_lite/default/0.0.0/"
    + DATASET_REVISION + "/swe-bench_lite-test.arrow",
    "/mnt/data/lyd/hf/datasets/SWE-bench___swe-bench_lite/default/0.0.0/"
    + DATASET_REVISION + "/swe-bench_lite-test.arrow",
)

DEFAULT_MYSQL = "mysql -h127.0.0.1 -uroot -proot agentlab"


def find_arrow(explicit: str | None) -> Path:
    if explicit:
        path = Path(explicit).expanduser()
        if not path.is_file():
            raise SystemExit(f"找不到 arrow 文件: {path}")
        return path
    for candidate in DEFAULT_ARROW_PATHS:
        path = Path(candidate).expanduser()
        if path.is_file():
            return path
    raise SystemExit(
        "找不到 SWE-bench Lite 的本机缓存 arrow 文件；请用 --arrow 显式指定。已找过:\n  "
        + "\n  ".join(DEFAULT_ARROW_PATHS)
    )


def load_rows(arrow_path: Path) -> list[dict]:
    """用 agent_env 的 datasets 从 arrow 文件读出全部原始样本行。"""
    try:
        from datasets import Dataset
    except ImportError as exc:  # 解释器选错时给一句能照做的提示
        raise SystemExit("缺少 datasets（请用 agent_env 运行本脚本）: " + str(exc)) from exc

    dataset = Dataset.from_file(str(arrow_path))
    return [{key: row[key] for key in row} for row in dataset]


def build_data(row: dict) -> dict:
    """按 16 字段白名单从原始样本取 data，并跑一遍与载荷校验器同口径的检查。"""
    instance_id = row.get("instance_id")
    if "patch" not in row or not isinstance(row["patch"], str):
        raise SystemExit(f"样本含金标 patch 取不到: {instance_id}")

    missing = [key for key in DATA_KEYS if key not in row]
    if missing:
        raise SystemExit(f"样本缺字段 {missing}: {instance_id}")

    data = {key: row[key] for key in DATA_KEYS}
    for key in DATA_KEYS:
        value = data[key]
        if key in STRING_ARRAY_KEYS:
            if not isinstance(value, list) or not all(
                isinstance(item, str) and item.strip() for item in value
            ):
                raise SystemExit(f"样本 {instance_id} 的 {key} 必须是非空字符串数组")
            continue
        if not isinstance(value, str):
            raise SystemExit(f"样本 {instance_id} 的 {key} 必须是字符串")
        if key in BLANKABLE_KEYS:
            continue
        if not value.strip():
            raise SystemExit(f"样本 {instance_id} 的 {key} 不能为空串")
    return data


def sql_text(text: str) -> str:
    """MySQL utf8mb4 字符串字面量：走 hex + CONVERT，避免多字节与控制字符被转义规则破坏。

    ``USING utf8mb4`` 取连接默认排序规则，与表的 ``utf8mb4_general_ci`` 做等值比较时要么显式
    声明排序规则、要么让连接排序规则与表一致——脚本开头 ``SET NAMES ... COLLATE`` 已定为后者。
    """
    return "CONVERT(X'" + text.encode("utf-8").hex() + "' USING utf8mb4) COLLATE utf8mb4_general_ci"


def build_sql(rows: list[dict]) -> str:
    lines = [
        "SET NAMES utf8mb4;",
        "START TRANSACTION;",
        # REPLACE 会先删行再插，撞上 dataset_instance 的 RESTRICT 外键；改成 upsert
        "INSERT INTO dataset (id, name, revision, instance_count) VALUES ("
        f"{sql_text(DATASET_ID)}, {sql_text(DATASET_NAME)}, "
        f"{sql_text(DATASET_REVISION)}, {EXPECTED_INSTANCES}) "
        "ON DUPLICATE KEY UPDATE name = VALUES(name), revision = VALUES(revision), "
        "instance_count = VALUES(instance_count);",
        # 先清掉本数据集已有实例再整批写入：实例行没有下层引用，且能吸收数量变化
        f"DELETE FROM dataset_instance WHERE dataset_id = {sql_text(DATASET_ID)};",
    ]
    for row in rows:
        data = build_data(row)
        instance_id = data["instance_id"]
        lines.append(
            "INSERT INTO dataset_instance (id, dataset_id, instance_id, data) VALUES ("
            f"{sql_text(DATASET_ID + ':' + instance_id)}, {sql_text(DATASET_ID)}, "
            f"{sql_text(instance_id)}, {sql_text(json.dumps(data, ensure_ascii=False))});"
        )
    lines.append("COMMIT;")
    return "\n".join(lines) + "\n"


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="导入 SWE-bench Lite 到 AgentLab 数据集表")
    parser.add_argument("--arrow", help="SWE-bench Lite test split 的 arrow 文件路径")
    parser.add_argument("--mysql", default=DEFAULT_MYSQL, help="mysql 客户端命令（含连接与库名）")
    parser.add_argument("--dry-run", action="store_true", help="只打印生成的 SQL，不写库")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    rows = load_rows(find_arrow(args.arrow))
    if len(rows) != EXPECTED_INSTANCES:
        raise SystemExit(f"预期 {EXPECTED_INSTANCES} 条样本，实际 {len(rows)} 条")

    # 先全量构造并校验：任何一条不合规都在发 SQL 前失败，不写半份数据
    sql = build_sql(rows)
    if args.dry_run:
        sys.stdout.write(sql)
        return 0

    client = args.mysql.split()[0]
    if shutil.which(client) is None:
        raise SystemExit(f"找不到 mysql 客户端: {client}")
    subprocess.run(
        args.mysql.split() + ["--default-character-set=utf8mb4"],
        input=sql,
        text=True,
        check=True,
    )
    print(f"导入完成：{DATASET_ID} {len(rows)} 条实例（revision {DATASET_REVISION}）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
