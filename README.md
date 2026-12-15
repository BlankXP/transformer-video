# BiliTranslator — B站/YouTube 视频翻译字幕生成器

输入 B站或 YouTube 视频链接，自动完成下载、语音识别、翻译、字幕生成与烧录的 Web 应用。

## 功能特性

- **视频下载**：支持 B站 URL / BV 号、YouTube 链接输入（yt-dlp）
- **语音识别**：阿里云百炼 Paraformer，带时间戳
- **多语言翻译**：阿里云百炼 Qwen（默认 `qwen-plus`），可选 OpenRouter 渠道
- **字幕生成**：输出 SRT 双语字幕（原文 + 译文）
- **字幕烧录**：ffmpeg 烧录硬字幕到视频，内置 Noto CJK 字体
- **实时进度**：WebSocket 推送各阶段处理进度
- **在线编辑**：字幕预览、修正后可重新烧录
- **任务管理**：历史任务列表、查询去重、重试、删除
- **用户认证**：JWT 登录认证
- **单容器部署**：前端构建产物打进后端 jar，一个进程同时提供页面、API 与 WebSocket

## 处理流水线

```
用户输入 URL + 目标语言
  → yt-dlp 下载视频
  → ffmpeg 提取音频(16kHz 单声道)
  → Paraformer 语音识别(带时间戳)
  → Qwen 翻译字幕
  → 生成 SRT 字幕文件
  → ffmpeg 烧录硬字幕
  → 前端预览 / 下载(SRT + 视频)
```

各阶段进度通过 `WS /ws/{taskId}` 实时推送。

## 技术栈

| 层 | 技术 |
|----|------|
| 前端 | React 19 + TypeScript + Vite 8 + TailwindCSS 4 |
| 后端 | Java 17 + Spring Boot 3.2.5（Spring Web + WebSocket） |
| AI 服务 | 阿里云百炼 DashScope SDK（Paraformer ASR + Qwen）、OpenRouter（可选） |
| 认证 | JJWT（JSON Web Token） |
| 工具链 | yt-dlp（下载）、ffmpeg（音频提取 / 字幕烧录） |
| 部署 | Docker + docker-compose，单容器由 Spring Boot 托管前端静态资源 |

## 项目结构

```
├── backend/                  # Spring Boot 后端（同时托管前端页面）
│   ├── src/main/java/com/bili/translator/
│   │   ├── controller/       # Auth / Video / Subtitle 控制器
│   │   ├── service/          # 下载、音频提取、ASR、翻译、字幕生成、烧录
│   │   ├── pipeline/         # 流水线处理器
│   │   ├── websocket/        # WebSocket 进度推送
│   │   ├── config/           # JWT 过滤器、静态资源、异步线程池、WebSocket
│   │   └── util/             # 子进程执行器、URL 校验、Range 解析
│   ├── src/main/resources/
│   │   ├── application.yml
│   │   └── static/           # 前端构建产物（本地打包时生成，已 gitignore）
│   └── Dockerfile            # 多阶段：node 构建前端 → maven 打包 → JRE 运行
├── frontend/                 # React 源码（日常开发用 vite dev）
├── docker-compose.yml        # 单容器，本机回环端口
└── .dockerignore
```

## API 一览

| 方法 | 路径 | 说明 |
|------|------|------|
| POST | `/api/auth/login` | 登录，返回 JWT |
| POST | `/api/video/process` | 提交处理任务（URL + 目标语言） |
| GET | `/api/video/tasks` | 兼容旧客户端的历史摘要数组，最多返回最新 100 项 |
| GET | `/api/video/tasks/page?limit=20&cursor=` | 历史摘要分页，返回 `items` 和 `next_cursor`，每页 1 至 100 项。首请求省略 `cursor` |
| GET | `/api/video/find?url=` | 查询 URL 是否已处理过 |
| GET | `/api/video/{taskId}/status` | 查询任务状态 |
| POST | `/api/video/{taskId}/retry` | 重试失败或部分完成的任务，复用已提交的阶段和识别片段 |
| DELETE | `/api/video/{taskId}` | 删除任务 |
| GET | `/api/video/{taskId}/stream` | 视频预览（支持 Range）。**免登录**：`<video>` 标签无法附加请求头，靠 122 bit UUID 不可枚举兜底 |
| POST | `/api/download-ticket` | 申请一次性下载票据（需登录），body：`{"task_id","kind"}`，kind 取 `video/burned/srt/txt` |
| GET | `/api/download/{ticket}` | 凭票据下载。**免登录**：票据 120 秒有效、用一次即失效，浏览器直链流式下载 |
| GET | `/api/video/{taskId}/download` | 下载原始视频（未烧录），需登录 |
| GET | `/api/video/{taskId}/burned` | 下载烧录字幕后的视频 |
| GET | `/api/subtitle/{taskId}/srt` | 下载 SRT 字幕 |
| GET | `/api/subtitle/{taskId}/txt` | 下载识别文本 |
| PUT | `/api/subtitle/{taskId}` | 保存编辑后的字幕 |
| WS | `/ws/{taskId}?token=` | 实时进度推送（浏览器 WebSocket 无法带头，令牌走查询参数） |

除 `/api/auth/**`、`/api/video/{taskId}/stream` 与 `/api/download/{ticket}` 外，所有 `/api` 接口都需要 `Authorization: Bearer <token>`。
后两者免登录的原因不同：`<video>` 标签和 `<a href>` 直链都无法附加请求头，前者靠不可枚举的 UUID 兜底，后者靠短时一次性票据兜底。

## 本地开发

### 前后端分开跑（日常开发）

```bash
cd backend
cp .env.example .env          # 填入 DASHSCOPE_API_KEY、AUTH_PASSWORD、JWT_SECRET
set -a
. ./.env
set +a
mvn spring-boot:run           # 默认端口 8000

cd frontend
npm ci
npm run dev                   # 默认代理 /api、/ws 到 http://localhost:8000
```

代理目标在 `frontend/vite.config.ts` 中修改；也可通过 `VITE_API_BASE_URL` 环境变量直连后端地址。

### 本地验证单 jar（模拟线上形态）

```bash
cd frontend
npm ci
npm run package:standalone

cd ../backend
java -jar target/bili-translator-0.0.1-SNAPSHOT.jar   # 访问 http://localhost:8000
```

启动前按上节导出 `backend/.env` 中的变量。在 `frontend/` 执行 `npm run start:standalone` 可以构建前端并直接启动同源应用。两个命令都从当前源码生成前端资源。

## Docker 部署

```bash
# 1. 准备环境变量
cp backend/.env.example backend/.env
# 编辑 backend/.env，至少填入 DASHSCOPE_API_KEY、AUTH_PASSWORD、JWT_SECRET

# 2. 用有权读写任务目录的普通用户启动（仅绑定宿主机 127.0.0.1:8000）
mkdir -p backend/temp
APP_UID="$(id -u)" APP_GID="$(id -g)" docker compose up -d --build
```

本机可访问 `http://127.0.0.1:8000/`，默认用户名 `admin`。公网部署时，在同主机运行 HTTPS
反向代理，将 HTTPS 和 WebSocket 升级请求转发到 `http://127.0.0.1:8000`。
代理须覆盖客户端提供的转发头，并传递原始主机和 HTTPS 协议。此时在 `backend/.env` 设置
`FORWARD_HEADERS_STRATEGY=framework`，让应用按外部 HTTPS 来源校验请求。
代理访问日志应省略媒体和 WebSocket 请求的查询参数，避免记录短时票据。

> **凭据是必填项**：`AUTH_PASSWORD`（≥ 12 位）与 `JWT_SECRET`（≥ 32 字节）**没有默认值**，
> 缺失或强度不足时 `StartupConfigValidator` 会直接**拒绝启动**并打印原因，
> 不会再"生成随机密码"。请务必在 `backend/.env` 中配置。

> **镜像构建**：Dockerfile 是多阶段的——先用 Node 构建前端、再用 Maven 把产物打进 jar，
> 因此构建上下文必须是仓库根目录（已在 `docker-compose.yml` 中配好），
> 不要单独在 `backend/` 下 `docker build`。

GitHub Actions 分别运行后端测试、前端锁文件安装、前端 lint 和回归测试、前端生产构建。镜像构建和扫描依赖这些门禁，直接构建 Dockerfile 时也会运行测试和 lint。

| 构建参数 | 默认值 |
|-----------|--------|
| `NPM_REGISTRY` | `https://registry.npmjs.org/` |
| `MAVEN_MIRROR_URL` | GitHub Actions 使用 `https://maven-central.storage-download.googleapis.com/maven2`，Docker 和 Compose 本地构建使用 `https://repo.maven.apache.org/maven2` |
| `UBUNTU_APT_MIRROR` | `https://azure.archive.ubuntu.com/ubuntu`（Ubuntu amd64 软件包源） |

直接构建时用 `--build-arg` 覆盖，Compose 从构建环境读取同名变量，GitHub Actions 从仓库变量读取。npm 安装继续使用锁文件校验依赖完整性。

已有部署升级前，确认容器用户对现有 `backend/temp` 及任务文件有读写权限。Compose 保留原挂载位置，默认容器 UID/GID 为 `10001:10001`。运行中的就绪状态由 `/actuator/health/readiness` 检查。

公网部署可配置 `MEDIA_DOWNLOAD_PROXY`，将下载交给受信任的出口代理。部署侧同时限制下载进程的直接外连，并由出口代理限制解析后地址、私网、链路本地与保留地址。磁盘监控有采样间隔，要求严格硬限制时使用卷配额。

## 任务恢复与历史分页

任务失败时保留已发布的文件。仍有可用结果的任务会列出缺失的识别时段、待补的翻译或烧录阶段，并可重试剩余工作。所有识别片段失败时可重试识别。识别结果为空且没有异常时显示“无可用语音”，原视频仍可下载。字幕保存需要当前版本，修改后可重试烧录新版本。

历史接口本地测量使用同一批 5,000 条合成任务（含相同创建时间），以 Java 17 将后端查询结果序列化为未压缩 JSON。预热 100 次后取 200 次的中位耗时，测量范围包含列表生成和序列化。

| 响应 | JSON 大小 | 中位耗时 |
|------|----------:|---------:|
| 旧版全量查询 | 1,830,001 字节 | 3.575 毫秒 |
| 游标分页（20 项） | 7,398 字节 | 0.066 毫秒 |

## 环境变量

| 变量 | 默认值 | 说明 |
|------|--------|------|
| `DASHSCOPE_API_KEY` | （必填） | 阿里云百炼 API Key |
| `DASHSCOPE_HTTP_BASE_URL` | `https://dashscope.aliyuncs.com/api/v1` | 翻译使用的 DashScope 区域 HTTP 地址 |
| `OPENROUTER_API_KEY` | （可选） | OpenRouter API Key，配置后可作为翻译回退 |
| `OPENROUTER_MODEL` | `nvidia/nemotron-3-ultra-550b-a55b:free` | OpenRouter 翻译模型 |
| `TEMP_DIR` | `./temp` | 临时文件目录 |
| `MAX_VIDEO_DURATION` | `3600` | 视频最大时长（秒） |
| `MAX_VIDEO_BYTES` | `1073741824` | 验证后视频大小上限（字节） |
| `MAX_TASK_BYTES` | `3221225472` | 单任务工作目录上限（字节） |
| `MAX_TEMP_BYTES` | `21474836480` | 所有应用任务目录总上限（字节） |
| `MIN_FREE_BYTES` | `536870912` | 临时存储所在卷须保留的最小可用空间（字节） |
| `MEDIA_DOWNLOAD_PROXY` | （空） | yt-dlp 专用出口代理 URL |
| `AUDIO_SEGMENT_DURATION` | `300` | 每次识别的最长音频片段（秒，可在 10 至 300 之间设置） |
| `ASR_MODEL` | `paraformer-realtime-v2` | 语音识别模型 |
| `ASR_PUSH_INTERVAL_MS` | `20` | ASR 音频推送间隔（毫秒）。`100` = 1:1 实时（长视频最大瓶颈），`20` ≈ 5 倍速，`0` = 尽快推完；推太快若报错可调回 50~100 |
| `TRANSLATION_MODEL` | `qwen-plus` | 翻译模型 |
| `AUTH_USERNAME` | `admin` | 登录用户名 |
| `AUTH_PASSWORD` | （必填，≥ 12 位） | 登录密码，缺失或过短时拒绝启动 |
| `JWT_SECRET` | （必填，≥ 32 字节） | JWT 签名密钥，缺失或含示例特征时拒绝启动 |
| `JWT_EXPIRATION` | `86400000` | Token 有效期（毫秒，上限 7 天） |
| `TASK_RETENTION_HOURS` | `24` | 任务与文件保留时长，超期由定时任务清理 |
| `TRUST_PROXY_HEADERS` | `false` | 仅当应用前有可信反向代理覆盖写入 `X-Real-IP` 时开启，否则登录限流键可被伪造 |
| `FORWARD_HEADERS_STRATEGY` | `none` | 仅在应用端口仅由可信代理访问且代理会覆盖转发头时，设置为 `framework` |
| `ALLOWED_ORIGINS` | （空） | 前后端分离部署时允许的跨域来源（逗号分隔）。同源单容器保持为空，不产生任何 CORS 头 |
