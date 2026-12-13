# AgentLab

前后端分离项目：`backend`（Spring Boot 3.3 + MyBatis-Plus + MySQL）、`frontend`（待搭建）。

## 环境要求

| 组件 | 版本 |
| --- | --- |
| JDK | 21 |
| Maven | 3.9+ |
| MySQL | 8.0 |
| Docker / Compose | 25+ / v2+（容器化与测试均需） |

## 快速开始（Docker Compose）

一条命令同时拉起 MySQL 与应用，数据持久化在 `agentlab-mysql-data` 卷中：

```bash
cp .env.example .env          # 可选，按需修改端口/密码
docker compose up -d --build
docker compose ps             # 等两个服务都变成 healthy
curl http://127.0.0.1:8080/api/db-check
```

常用命令：

```bash
docker compose logs -f backend     # 查看后端日志
docker compose restart backend     # 只重启后端
docker compose down                # 停止并删除容器（保留数据卷）
docker compose down -v             # 连同数据卷一起删除（清空数据库）
```

端口默认：应用 `8080`、MySQL `3307`（避免与本机已有 MySQL 的 3306 冲突）。改端口只需在 `.env` 里调整 `APP_PORT` / `MYSQL_PORT`。

容器内应用通过服务名 `mysql:3306` 连库，不会走宿主机的 3307。

可调变量（`.env`）：`APP_PORT`、`MYSQL_PORT`、`DB_NAME`、`DB_USER`、`DB_PASSWORD`、`JAVA_OPTS`、`MAVEN_MIRROR_URL`（构建时 Maven 镜像，留空则用中央仓库）。

## 后端

### 目录结构

```
backend/src/main/java/com/agentlab
├── AgentLabApplication.java      # 启动类
├── common/ApiResponse.java       # 统一响应体
├── controller/                   # HealthController / DemoUserController
├── entity/DemoUser.java
└── mapper/DemoUserMapper.java
backend/src/main/resources
├── application.yaml              # 数据源、Flyway、MyBatis-Plus、Actuator 配置
└── db/migration                  # Flyway 迁移脚本（版本化，启动时自动执行）
    ├── V1__create_demo_user.sql
    └── V2__seed_demo_user.sql
```

### 数据库与版本管理（Flyway）

默认连接 `127.0.0.1:3306/agentlab`，用户 `root/root`。首次启动会自动建库（`createDatabaseIfNotExist=true`）。

可通过环境变量覆盖：`DB_HOST`、`DB_PORT`、`DB_NAME`、`DB_USER`、`DB_PASSWORD`。

表结构与初始化数据全部由 **Flyway** 管理，`spring.sql.init.mode=never`：

- 脚本位置：`backend/src/main/resources/db/migration`
- 命名规范：`V{版本}__{描述}.sql`（如 `V3__add_user_status.sql`）
- 已执行记录存于 `flyway_schema_history` 表

关键配置（`application.yaml`）：

| 配置 | 值 | 说明 |
| --- | --- | --- |
| `spring.flyway.baseline-on-migrate` | `true` | 库中已有表但无历史表时自动基线化 |
| `spring.flyway.baseline-version` | `0` | 基线设为 0，保证已有脚本仍会执行 |
| `spring.flyway.validate-on-migrate` | `true` | 校验历史与脚本是否一致 |
| `spring.flyway.clean-disabled` | `true` | 禁止 `clean`，防止误删生产数据 |

新增一次表结构变更：

```bash
# 1. 新建脚本，版本号递增
cat > backend/src/main/resources/db/migration/V3__add_user_status.sql <<'SQL'
ALTER TABLE demo_user ADD COLUMN status TINYINT NOT NULL DEFAULT 1 COMMENT '状态' AFTER email;
SQL
# 2. 重启应用即自动执行
```

已经执行过的脚本不要修改内容（`validate-on-migrate` 会报 checksum 不一致）；需要修复时请新增一个版本脚本。

手动建库（仅当不想用自动建库时）：

```bash
mysql -uroot -proot -e "CREATE DATABASE IF NOT EXISTS agentlab DEFAULT CHARACTER SET utf8mb4;"
```

### 构建 / 运行（本地）

```bash
cd backend
mvn clean package -DskipTests
java -jar target/agentlab-backend-0.0.1-SNAPSHOT.jar
# 或
mvn spring-boot:run
```

### 测试（Testcontainers）

集成测试不再依赖本地 MySQL，测试启动时用 **Testcontainers** 拉起一次性的 `mysql:8.0` 容器，跑完自动销毁。

```
backend/src/test/java/com/agentlab
├── TestcontainersConfiguration.java   # MySQL 容器定义 + @ServiceConnection
├── AgentLabApplicationTests.java      # 上下文加载冒烟测试
└── DemoUserIntegrationTest.java       # Flyway 迁移 / 种子数据 / HTTP 接口
```

```bash
cd backend
mvn test                            # 需要可用的 Docker 守护进程
mvn test -Dtest=DemoUserIntegrationTest
```

实现要点：

- `@ServiceConnection` 由 `spring-boot-testcontainers` 自动把容器连接信息注入 `DataSource`，无需 `@DynamicPropertySource` 手写属性。
- 容器数据库名固定为 `agentlab`，与生产一致，因此 Flyway 迁移脚本是在真实 schema 下被验证的。
- 通过 `@Import(TestcontainersConfiguration.class)` 共享配置；各测试类统一使用 `webEnvironment = RANDOM_PORT`，这样两个测试类复用同一个 Spring 上下文，只启动一个容器。
- 容器启动超时放宽到 240s（`withStartupTimeoutSeconds`），避免冷镜像初始化数据目录较慢时误判失败。
- `testcontainers.version` 在 `pom.xml` 中覆盖为 `1.21.4`：Boot 3.3.5 BOM 默认的 1.19.8 内嵌 docker-java 使用 Docker API `1.32`，会被 Docker 25+（最低 API `1.44`）拒绝。

> 若 CI 环境用 rootless Docker 或远程 Docker，可通过 `DOCKER_HOST` / `TESTCONTAINERS_RYUK_DISABLED` 等标准环境变量调整。

### 容器化

- `backend/Dockerfile`：多阶段构建（`maven:3.9-eclipse-temurin-21` 编译 → `eclipse-temurin:21-jre` 运行），非 root 用户 `app` 启动，内置 `/actuator/health` 探针。
- `docker-compose.yml`：`mysql` + `backend` 两个服务，MySQL 健康检查通过后才启动后端。
- `.env.example`：环境变量模板。

### 后端目录树补充：

```
backend
├── Dockerfile                # 多阶段构建镜像
├── .dockerignore
├── .mvn/wrapper/             # Maven Wrapper 配置（CI 用 ./mvnw）
├── mvnw / mvnw.cmd
├── pom.xml
└── src/...
```

### 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/ping` | 连通性探测 |
| GET | `/api/db-check` | 数据库连接信息校验 |
| GET | `/api/users` | 用户列表 |
| GET | `/api/users/{id}` | 用户详情 |
| GET | `/actuator/health` | 健康检查 |

### 验证

```bash
curl http://127.0.0.1:8080/api/ping
curl http://127.0.0.1:8080/api/db-check
curl http://127.0.0.1:8080/actuator/health
```

## CI（GitHub Actions）

工作流：`.github/workflows/ci.yml`，在 `develop` / `master` / `main` 的 push 与 PR 上触发，也可手动 `workflow_dispatch`。

| Job | 内容 | 说明 |
| --- | --- | --- |
| `Backend Test` | `./mvnw verify` | 编译 + 5 个测试（含 Testcontainers 真实 MySQL 集成测试） |
| `Compose Smoke Test` | `docker compose build/up --wait` + 接口断言 | 校验 Dockerfile、compose 编排、MySQL 联调、4 个接口 |
| `Frontend Check` | 检测到 `frontend/package.json` 才执行 | 目前目录为空，自动跳过 |

设计要点：

- **Maven Wrapper**：用 `./mvnw` 而非 `mvn`，CI 与本地使用完全一致的 Maven 3.9.16。
- **依赖缓存**：`actions/setup-java` 的 `cache: maven` 缓存 `~/.m2`，`cache-dependency-path` 指向 `backend/pom.xml`。
- **不重复构建镜像**：镜像构建与冒烟合并到 `compose-smoke`，用一次 `docker compose build` 同时验证 Dockerfile 可构建性与编排正确性。
- **镜像卫生检查**：断言运行用户为 `app`（非 root）、`/app/app.jar` 存在。
- **冒烟断言**：不只比 HTTP 200，还校验响应体内容（`pong`、`database=agentlab`、`userCount=2`、`admin`/`guest`、`status=UP`），能发现「服务起来了但数据没迁移」这类问题。
- **失败留痕**：测试报告与 jar 作为 artifact 上传（保留 7 天）；冒烟失败时自动 dump `docker compose logs`。
- **并发控制**：`concurrency` + `cancel-in-progress`，同一分支新提交会取消旧流水线。
- **最小权限**：`permissions: contents: read`。

本地模拟 CI 步骤：

```bash
# 后端
cd backend && ./mvnw -B -ntp verify

# 镜像与冒烟
docker compose build
docker compose up -d --wait
curl -fsS http://127.0.0.1:8080/api/db-check
docker compose down -v
```

> 本机若有 MySQL 占用 8080/3306，先用 `.env` 改 `APP_PORT`，或使用 `APP_PORT=18080 docker compose up -d --wait`。

