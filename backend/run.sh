#!/usr/bin/env bash
# 后端构建/测试入口。
#
# 为什么需要这个脚本：本机家目录（~/.m2）不可写时，Maven 无法在默认位置建本地仓库，
# 因此把本地仓库与 wrapper 缓存都放在项目内的 .m2repo / .mvnuser（已在 .gitignore 中）。
# 这两个目录只是构建缓存，可随时删除；删掉后首次构建会重新下载依赖。
#
# 用法：
#   ./run.sh              # 跑全部测试（等价于 mvn test）
#   ./run.sh verify       # 编译 + 测试 + 打包
#   ./run.sh -Dtest=AdminAgentConfigListIntegrationTest test
#
# 家目录可写（例如 CI 与 Docker 构建）时无需此脚本，直接 ./mvnw 即可。
set -euo pipefail

cd "$(dirname "$0")"

# 项目内缓存位置；可用环境变量覆盖
export MAVEN_USER_HOME="${MAVEN_USER_HOME:-$PWD/../.mvnuser}"
export TESTCONTAINERS_RYUK_DISABLED="${TESTCONTAINERS_RYUK_DISABLED:-true}"

exec ./mvnw -B -ntp "-Dmaven.repo.local=${MAVEN_REPO_LOCAL:-$PWD/../.m2repo}" "$@"
