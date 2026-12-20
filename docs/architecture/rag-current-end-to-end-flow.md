# 企业 RAG 当前端到端流程

> 目的：把当前仓库中“上传文档 → 解析与入库 → 对话检索 → 基于证据回答”的真实实现整理成一份可供开发、排错和后续评审使用的流程说明。
>
> 代码核对日期：2026-11-24。方法名与文件路径按当前工作区代码记录。
>
> 范围：同步文档入库、文档预览、摘要与 Metadata、Embedding、ES 代次切换、对话路由、Redis 历史、候选筛选、Chunk 证据、答案生成和 SSE。
>
> 阅读提示：本文描述代码流程，不把一次日志耗时推广成系统固定性能，也不把模拟测试当成真实模型、数据库或页面联调。

## 1. 一页理解系统

这个项目把“找文档”和“证明事实”分成两步：

1. 文档摘要和文档级 Metadata 在 Elasticsearch Profile 中帮助找到候选文档；它们是定位线索。
2. 系统在候选文档对应的有效版本内检索原始 Chunk，并运行证据评估。
3. 只有被评估接受的原文 Chunk 才能成为文档回答来源。摘要和 Metadata 不替代原文证据。

对话历史是一条独立来源。被历史相关性筛选接受的用户对话可以作为 HISTORY 证据，不需要文档 Chunk 支持。显式要求只依据文档时，历史不能补充为文档事实。

```mermaid
flowchart LR
  U[上传页面] --> UP[同步文档入库]
  UP --> P[解析正文与来源位置]
  P --> C[稳定切分 Chunk]
  C --> M[Metadata 提取]
  C --> S[全文摘要]
  M --> E[按 retrieval_text 生成向量]
  S --> E
  E --> ES[ES 写入新 generation]
  ES --> DB[MySQL 标记 generation 完成]

  Q[用户问题] --> H[读取并筛选 Redis 历史]
  H --> R[路由与独立检索问题]
  R -->|需要文档| PR[摘要 Profile 与 Metadata 候选召回]
  PR --> DS[候选文档相关性筛选]
  DS --> CS[候选 documentId / version 内检索 Chunk]
  CS --> EV[原文证据评估]
  EV --> A[答案模型 / 澄清 / 缺证据响应]
  H -->|HISTORY 且历史已接受| A
  A --> SAVE[保存回答历史与 Trace]
```

## 2. 主要模块和职责

| 层 | 当前实现 | 职责 |
|---|---|---|
| HTTP 上传入口 | `api/DocumentIndexController.java`、`api/DocumentIndexJobController.java` | `/index` 保持同步并返回 201；`/index/async` 在文件校验、Hash、解析和切分及 MySQL `PROCESSING` 记录创建后返回 202 与任务 ID，模型分析、向量写入及完成状态在后台执行。 |
| 预览入口 | `api/DocumentProcessingController.java` | `POST /api/documents/preview`，只解析、切分并返回预览，不执行 Metadata、摘要、向量或持久化。 |
| 文档解析 | `infrastructure/document/DocumentParserRouter.java` 与各格式 Parser | 根据安全化文件名扩展名选择 TXT、MD、PDF、DOCX、PPTX、XLSX 或 HTML Parser；返回标准化正文、格式和可用 SourceSegment。 |
| 解析与 Chunk | `application/DocumentProcessingService.java`、`StableTextChunker.java` | 生成稳定 Chunk、偏移和可用来源引用。预览与上传共用处理服务。 |
| 入库编排 | `application/DocumentIndexingService.java` | Hash、文档锁、generation、Metadata/摘要任务、Embedding、ES 与 MySQL 状态协调。 |
| 内容 Metadata | `application/DocumentMetadataExtractor.java`、`DocumentMetadata.java` | 结构化字段提取、原文校验、字段归一化、实体引用、窗口合并和失败状态。 |
| 文档摘要 | `application/DocumentSummaryGenerator.java` | 生成文档级检索摘要，并保留状态与覆盖情况。 |
| 模型选择 | `application/ModelSelectionResolver.java` | 根据 ModelPurpose 读取启用的用途绑定、连接和凭据，得到 `ResolvedModel`。 |
| 模型调用 | `application/ChatCompletionClient.java` | 路由、历史/候选/原文证据评估、摘要、Metadata 相关 Chat Completion 调用。 |
| Embedding | `application/EmbeddingService.java` | 查询与入库向量生成；入库 session 在单个 generation 内复用已解析配置。 |
| ES Chunk/Profile | `infrastructure/elasticsearch/ElasticsearchChunkStore.java`、`ElasticsearchChunkSearch.java` | 同一索引代次保存 Chunk 与 Profile，提供候选搜索、Chunk 检索及新旧代次替换。 |
| MySQL 文档状态 | `infrastructure/jdbc/JdbcDocumentMetadataStore.java` | 文档、generation、摘要、Metadata 和状态。 |
| 对话历史 | `application/ConversationHistoryService.java` | Redis 近期历史、归档、轮数、会话信息。 |
| 对话编排 | `application/ChatService.java` | 历史、路由、候选文档、Chunk、证据、来源门禁、答案上下文及历史保存。 |
| 对话 HTTP / SSE | `api/ChatController.java` | 同步 `/ask`、SSE `/ask/stream`、会话/历史/Trace API 和 SSE 终止事件。 |
| Trace | `application/ChatTraceService.java` 与 `ChatService.TraceRun` | 保存阶段进度、请求关联和最终状态，供页面显示与诊断。 |

## 3. 标识、版本和数据去向

### 3.1 文档标识

- `documentId`：逻辑文档标识。调用方可以传入已有 ID；否则由 `DocumentIdentifierGenerator` 生成。
- `ingestionId`：每次新入库 generation 的标识。它用于隔离新旧内容版本。
- 文档 Hash：上传文件基于字节计算；已解析内容入口可按其入口规则传入 Hash。Hash 用于识别内容，不替代 generation。
- 每个 Chunk 和 Profile 都携带 `documentId`、`ingestionId`。Profile 使用特殊的 profile 记录，Chunk 使用各自的 `chunkIndex`。

### 3.2 当前存储

| 数据 | 存储 | 说明 |
|---|---|---|
| 文档状态、当前 ingestion、摘要、Metadata JSON、系统 Metadata | MySQL `rag_documents` / `rag_ingestions` | JDBC 由 `JdbcDocumentMetadataStore` 管理。 |
| 原文 Chunk、Embedding、Profile 摘要、文档 Metadata、检索过滤投影 | Elasticsearch `rag_chunks` alias 下的 generation 索引 | Chunk 和 Profile 共用文档索引结构；每一代有 ingestionId。 |
| 最近对话和历史归档 | Redis | 键按 userId 与可选 conversationId 区分。 |
| Chat Trace | Redis | 与会话相关的执行步骤和结果摘要。 |
| 模型用途绑定、连接配置、密钥 | MySQL 配置存储 | Resolver 按用途读取，凭据通过现有加密组件解密。 |

文档内容 Metadata 与系统 Metadata 在语义上分开：标题、主题、实体、适用范围等来自文档分析；文档 ID、generation、来源类型、文件属性、Hash 和入库时间来自系统可信输入。权限/租户条件应由系统侧控制，模型输出不能提供授权。

## 4. 文档上传与索引流程

### 4.1 正式上传入口

```text
POST /api/documents/index (multipart/form-data)
  file: 必填
  documentId: 可选
  maxCharacters: 默认 ChunkingOptions.DEFAULT_MAX_CHARACTERS
  overlapCharacters: 默认 ChunkingOptions.DEFAULT_OVERLAP_CHARACTERS
```

`DocumentIndexController.index()` 在当前请求线程同步调用 `DocumentIndexingService.index()`。只有整条处理完成后才返回 201；失败由现有异常处理转换成错误 HTTP 响应。页面请求需要等待解析、分析模型、Embedding、ES 写入和状态提交。

### 4.2 上传处理 DAG 与串并行边界

```mermaid
flowchart TD
  A[HTTP 接收 MultipartFile] --> B[文件字节 Hash]
  B --> C[按格式解析]
  C --> D[Chunk 切分与 SourceReference 关联]
  D --> L[取得 documentId 锁并分配 ingestionId]
  L --> M[提交 Metadata 任务]
  L --> S[提交 Summary 任务]
  M --> WM[等待 Metadata Future]
  WM --> DB1[MySQL begin: PROCESSING]
  DB1 --> EC[解析本 generation Embedding 配置]
  EC --> E[有限并发逐 Chunk Embedding]
  S --> SW[等待 Summary Future]
  E --> EW[收集所有 Chunk 结果并按原索引排序]
  SW --> JOIN[汇合 Embedding 与 Summary]
  EW --> JOIN
  JOIN --> BULK[ES Bulk 写 Chunk + Profile]
  BULK --> DB2[MySQL complete 并切换当前 ingestion]
  DB2 --> OLD[延迟清理旧 ingestion]
  DB2 --> DONE[返回同步上传结果]
```

当前并行段有两层：Metadata 与摘要同时启动；Metadata 完成并建立 PROCESSING 后，Chunk Embedding 开始与仍在运行的摘要重叠。Profile 和 ES Bulk 需要摘要及所有 Chunk 结果，因此仍在两者汇合后执行。Hash → 解析/切分、Metadata → PROCESSING → Embedding、完整结果 → Bulk → MySQL complete → 延迟旧代清理按依赖串行。

### 4.3 Hash、解析、文本与 Chunk

1. 入库先由 Hash 服务读取上传文件内容，得到内容 Hash。
2. `DocumentProcessingService.preview(file, ...)` 再调用 Parser Router 解析。Hash 与解析是顺序执行，上传内容可能因此读两次。
3. Parser 把换行规范化；Office/PDF 等格式通过对应 Parser 输出统一 `ParsedDocument`，可带 `SourceSegment`，如页码、章节、工作表、表格/单元格或网页来源。
4. `StableTextChunker` 按段落、行、句子、空白优先选择边界；偏移单位是 Java `String` 的 UTF-16 code unit。
5. 默认 Chunk 参数来自 `ChunkingOptions`：chunkSize=800，overlap=100。参数范围由领域对象校验；overlap 必须小于 chunkSize。
6. Chunk 内容是切分后的原文片段，带 `index`、`startOffset`、`endOffset` 和字符数。末尾空白处理使用实际切分边界保证短文本不会重复产出大量 Chunk。
7. `DocumentProcessingService.withSourceReferences()` 根据偏移交集把 Parser 提供的 SourceSegment 映射到每个 Chunk。没有可靠来源信息时字段留空，不伪造页码或章节。

预览接口使用同一 parser、chunker 和来源映射，但没有入库后续步骤。用户在页面调整 Chunk 参数时，预览和实际上传以请求参数为准。

### 4.4 Metadata 与摘要的并行处理

`DocumentIndexingService.indexWhileLocked()` 创建一次 ingestionId，将 Metadata 和摘要任务提交到同一个 3 线程有界 `ingestionExecutor`。队列容量由 `rag.indexing.executor-queue-capacity` / `RAG_INGESTION_QUEUE_CAPACITY` 控制，默认 64。Metadata 与摘要不互相依赖；Metadata 会生成 Chunk retrievalText 所需的上下文前缀。上传线程先等待 Metadata，再建立 PROCESSING 并启动 Embedding；摘要可以继续运行，Profile 与 Bulk 前再等待摘要。满队列时 Metadata/摘要必需任务在调用线程执行，避免静默丢弃。

#### Metadata

- `DocumentMetadataExtractor.extract()` 按用途优先级选择 INFORMATION_EXTRACTION；没有专用绑定时按当前 resolver 约定回退到 DOCUMENT_SUMMARY、ANSWER、CHAT 中的可用模型。
- 输入由解析后的 Chunk 样本组成，窗口按顺序逐个处理；多窗口时不是窗口并行。
- overlap 去重由 `rag.metadata.input.deduplicate-overlap` 控制，环境变量映射为 `RAG_METADATA_INPUT_DEDUPLICATE_OVERLAP`，默认 `false`。关闭时沿用旧样本构造；开启时根据 Chunk 原始偏移恢复唯一文本，校验不一致时回退，避免静默丢正文。该开关只影响 Metadata 送模样本，不改 Chunk、摘要或 Embedding。
- 调用结束后先解析模型 JSON，再做字段结构/枚举/长度清洗、原文证据校验、实体/主体引用匹配、窗口合并和去重。
- 实体名称需有原文证据；角色独立核验，角色不能核实时可只舍弃角色而保留有证据的实体。主体引用匹配依赖最终接受实体，按项目已实现的名称比较逻辑；歧义时主体留空。
- 输出缺失可选字段不必导致整个任务失败。覆盖状态表示提取覆盖情况，不是每个可选字段非空的保证。
- 模型解析/校验失败时，保留可用的系统 Metadata 和文件名回退标题，记录 PARTIAL 等实际状态；单任务失败不应让已成功摘要或原文解析结果消失。

#### 文档摘要

- `DocumentSummaryGenerator.generate()` 根据配置的输入窗口（当前默认 10,000 字符）将文档组成窗口。
- 窗口按顺序调用摘要模型；多窗口时将中间摘要再次汇总。单窗口不需要额外合成调用。
- 摘要 Prompt 面向文档定位：概括对象/目的、内容范围、关键规则/事实、影响理解的条件，并要求保留事实归属、职责范围、量化口径、否定与不确定性。
- 输出是独立的 `document_summary`，不是 Metadata 的拼接，也不是某个用户问题的答案。
- 成功/覆盖状态写入 Profile 和 MySQL；部分窗口失败或回退时状态应表达 PARTIAL。摘要用于候选召回，不直接证明最终答案。

### 4.5 MySQL PROCESSING 与代次状态

同步上传的 MySQL `begin()` 在 Metadata 完成后、Embedding 与摘要汇合之前执行；异步上传则在返回 `202` 前执行，因此手动刷新 `GET /api/documents` 即可看到 `PROCESSING`：

1. 插入或更新 `rag_documents` 的处理中状态。
2. 插入对应 `rag_ingestions` 记录，状态 PROCESSING。
3. 后续 Embedding 和 ES 失败时，将本 ingestion 标为 FAILED。若已经存在已完成的当前 ingestion，文档级状态仍恢复为 COMPLETED；否则文档状态为 FAILED。
4. ES 与新代次写入完成后，`complete()` 同时写 ingestion 完成状态、current_ingestion_id、摘要/Metadata 与文档状态。

同步上传在长时间 Metadata 阶段期间仍不会提前创建 PROCESSING。异步上传从任务被接受到后台完成期间显示 PROCESSING；列表状态通过用户手动刷新获取，无须轮询。已完成旧 ingestion 仍由 `current_ingestion_id` 标识。

### 4.6 Embedding 与 Chunk/Profile 构造

- Metadata 与 PROCESSING 建立后，调用 `EmbeddingService.openIndexingSession()`，在该文档 generation 内解析并复用一次 Embedding 模型配置快照；不跨上传缓存密钥或绑定。Embedding 不依赖摘要，故与摘要剩余工作重叠。
- 配置存在时，对每个 Chunk 单独请求 Embedding。当前不是批量 Embedding API；最大在途并发为 3，任务完成后再提交下一项。
- `retrievalText` 由尽可能短的文档上下文前缀加原始 Chunk 构成。前缀根据已确认标题/主体/章节等项目规则生成；原文 Chunk 单独保存。文档完整摘要不会重复拼到每个 Chunk。
- 每个 ES Chunk 同时保存原文 content、偏移/来源、embedding、embedding model key、系统 metadata、文档继承 Metadata、Chunk 局部 Metadata、过滤投影和 retrievalText。
- 某些部署未配置 Embedding 时向量留空，后续答案检索仍能执行关键词搜索。
- 入库 Embedding 对特定临时网络异常有界重试；成功 Chunk 的结果被保留，失败会尽早触发取消尚未完成的在途任务。线程中断不保证底层 HTTP 立即停止。
- 结果按原 Chunk index 放回原顺序。任何 Chunk 失败都不能跳过后继续发布半份索引。

### 4.7 Elasticsearch 写入与旧代次保护

1. 所有 Chunk 处理完成后，附加一条 Profile 记录：摘要、Metadata 和摘要检索说明都在 Profile 中。
2. `ElasticsearchChunkStore.replaceDocumentChunks()` 将本 generation 的 Chunk 与 Profile 作为一次 Bulk 请求写入 alias，使用当前 `refresh=wait_for` 可见性语义。
3. Bulk 有错误或发生 I/O 异常时清理失败的新 generation，然后抛出错误；旧 generation 尚未删除。
4. Bulk 成功后 MySQL `complete()` 在一个事务内更新 `current_ingestion_id`、状态、摘要/Metadata，并写入持久化清理任务。完成后上传接口才返回。
5. 清理任务等待 60 秒，在文档锁下核对当前版本，再删除旧 ingestion generation；失败会重试。

MySQL 切换前旧 generation 始终保留；查询接口使用 `current_ingestion_id` 过滤 Chunk，候选 Profile 在对话层按当前版本校验。新 generation 在 ES 暂存期间对这些查询不可见。MySQL 切换失败时尝试删除未发布的新 generation；若删除失败，留下的孤儿记录不成为当前版本，后续成功切换的清理任务会回收它。

Bulk 前的等待避免向量未齐时写入新 generation；Bulk 失败路径清理失败的新 generation。MySQL 与 ES 仍没有共享事务，恢复依赖当前版本指针和可重试的清理任务。

### 4.8 上传失败矩阵

| 失败位置 | 预期处理 |
|---|---|
| 空文件/不支持扩展名/解析错误/切分参数非法 | 上传在正式索引前失败，不写入完整 ES generation。 |
| Metadata 解析或字段校验失败 | Metadata 按现有文件名回退/部分状态继续；若摘要和原文准备成功，流程可继续。 |
| 摘要任务失败 | 按摘要生成器的降级/部分覆盖路径继续；不会把错误文本当作正常模型摘要。 |
| Embedding 配置或请求失败，有限恢复仍失败 | 当前 generation 不进入 ES 完整 Bulk；记录 FAILED，保留旧的可用 generation。 |
| ES Bulk 部分失败 | 清理本次失败 generation，不删除旧代次，上传失败。 |
| ES 成功但 MySQL complete 失败 | 调用链报告失败；旧 generation 仍在 ES 且仍为 MySQL 当前版本，尝试清理未发布的新 generation。 |
| 新 generation 成功 | MySQL 指向新 ingestion，状态 COMPLETED；旧 ES 代次由持久化任务延迟清理。 |

## 5. 文档 Metadata 与摘要在查询中的用途

Profile 中可用信息包括：

- `document_summary`：全文连贯摘要。
- `document_metadata`：结构化 Metadata，如 title/titleSource、documentType、languages、topics、keywords、entities、documentSubjects、timeReferences、applicability、attributes、coverageStatus。
- `metadataFilter`：从登记为可过滤的字段建立的过滤投影。
- `metadataDescription`：供文档候选全文/语义文字匹配的 Metadata 描述。
- `systemMetadata`：文档/ingestion、来源、时间与摘要状态等系统字段。

Chunk 记录有文档级继承信息及局部 `chunkMetadata`。局部关键词和实体只描述当前片段；文档摘要不下发成每个 Chunk 的重复原文。

检索时文档级摘要和 Metadata 负责回答“先去哪些文档里找”，Chunk 原文负责回答“原文到底说了什么”。Metadata 缺失的旧文档仍可从摘要路径成为候选。

## 6. 对话请求入口与模式

### 6.1 HTTP 入口

- `POST /api/chat/ask`：同步问答，返回 `ChatResponse`（答案和来源）。
- `POST /api/chat/ask/stream`：SSE 流式回答。控制器创建 `SseEmitter` 并使用可配置的容器期限、应用总期限、单次模型调用期限和注释心跳；在异步任务中执行 `ChatService.stream()`。默认值分别为330秒、300秒、120秒和15秒。失败Trace在独立的有界执行器中保存。
- 会话相关 API 包括创建/列出会话、读取当前历史、分页历史、分页 Trace 和删除会话。

### 6.2 ChatMode 与 ChatRoute

显式模式 `ChatMode`：`CHAT`、`GENERAL`、`DOCUMENT`、`HYBRID`、`UNCERTAIN`；缺省按 AUTO 由请求 mode 为空表示。来源路由 `ChatRoute`：`GENERAL`、`HISTORY`、`DOCUMENT`、`BOTH`、`UNCERTAIN`。二者不是同一概念：mode 是调用方限制，route 是本轮证据来源选择。

| 情形 | 主要语义 |
|---|---|
| 显式 CHAT | 跳过文档候选流程，普通多轮聊天仍可用。 |
| GENERAL | 可回答可靠通用知识；不以文档未命中作为拒答理由。 |
| HISTORY | 使用被历史筛选接受的对话内容；不需要 Chunk 作为支持。 |
| DOCUMENT | 仅使用检索通过评估的文档原文；没有文档证据时不回答文档事实。 |
| BOTH | 历史与文档来源都进入上下文；来源冲突须明示归属。 |
| HYBRID mode | 需按模式明确分开文档支持事实与一般分析；不会把一般分析说成文件事实。 |
| UNCERTAIN | 根据现有策略澄清或保守处理，不把不完整路由数据自动当作无证据许可。 |

### 6.3 代码中的关键默认值

| 配置/默认值 | 位置 | 作用 |
|---|---|---|
| Chunk size 800、overlap 100 | `ChunkingOptions` | 上传与预览默认切分参数；上传请求可传入覆盖值。 |
| Metadata 窗口 12,000 字符 | `DocumentMetadataExtractor` | Metadata 样本窗口大小；多窗口模型调用仍顺序执行。 |
| Metadata overlap 去重默认关闭 | `application.yml` 的 `rag.metadata.input.deduplicate-overlap` | `RAG_METADATA_INPUT_DEDUPLICATE_OVERLAP` 可覆盖；开启只改变 Metadata 送模样本。 |
| 摘要窗口 10,000 字符 | `DocumentSummaryGenerator` | 文档摘要输入窗口大小；摘要输出策略另有配置。 |
| Profile 候选默认 5 | `ChatService` | 首轮文档候选召回规模。 |
| 文档筛选默认最多 3 份 | `ChatService` | 通过候选相关性判断后进入 Chunk 搜索的文档数上限。 |
| 有界检索扩展默认开启，最大 1 轮 | `ChatService` | 证据不足时允许扩展 Profile/Chunk 检索；扩展仍受文档范围约束。 |
| SSE emitter 超时 120 秒 | `ChatController` | 页面流连接的应用级等待上限；上游 HTTP 与代理超时另行配置。 |

部署配置可以通过环境变量覆盖。应以运行实例实际绑定的配置为准，不能把仓库默认值当作生产有效值。

近期修复的 history-only 规则：AUTO 请求中，只有结构化 route 为 HISTORY、存在至少一段已接受历史、`documentEvidenceRequired=false`，且没有显式 DOCUMENT/HYBRID、明确文档范围或文件 hint 时，才跳过摘要与 Metadata 候选检索。这样路由中的 REQUIRED 搜索意图不会覆盖一条已确认的 HISTORY-only 回答。显式文档要求优先，不能被这条规则绕过。

## 7. 对话全链路：阶段、输入和分支

### 7.1 调用序列

```mermaid
sequenceDiagram
  participant UI as 页面
  participant API as ChatController
  participant CS as ChatService
  participant R as Redis History
  participant MC as ChatCompletionClient
  participant ES as Elasticsearch

  UI->>API: /api/chat/ask 或 /ask/stream
  API->>CS: ask/stream(request, userId)
  CS->>MC: 解析回答模型与路由模型用途
  CS->>R: 读取 recent turns / totalTurns
  CS->>MC: route(question, recent turns)
  MC-->>CS: route + query + filters + evidence/search intent
  opt 有历史消息
    CS->>MC: assessHistory(独立问题, 全部候选历史)
    MC-->>CS: accepted/rejected history turns
  end
  alt HISTORY-only 且历史已接受、无文档硬要求
    CS->>CS: 跳过 Profile、Metadata 和 Chunk 检索
  else 需要文档候选
    CS->>ES: 摘要/Profile 查询
    CS->>ES: 精确 Metadata 查询（有条件时）
    CS->>ES: 原问题 Metadata 词项查询（有线索时）
    CS->>MC: assessDocuments(候选是否可能含答案)
    CS->>ES: 选中文档+版本范围内 Chunk 检索
    CS->>MC: assessSources(原文证据 + 必要的跨文档身份判断)
    opt 证据不足且扩展次数允许
      CS->>ES: 有界扩展 Profile/Chunk
      CS->>MC: 同类原文证据复核
    end
  end
  CS->>CS: 最终来源和文档证据门禁
  alt 有澄清 / 必须文档但无证据
    CS-->>API: 澄清或明确无证据结果
  else 可以回答
    CS->>MC: complete 或 stream(answer model, context)
    MC-->>API: 答案正文/Token
  end
  CS->>R: 保存本轮 user question + assistant answer
  CS->>R: 保存 Chat Trace
  API-->>UI: ChatResponse 或 sources/token/status/done/error SSE
```

### 7.2 历史加载与记忆保存

1. `ChatService.prepare()` 在有 userId 时读取 `history.recent(userId, conversationId)`，并读取轮数统计；无登录用户上下文时不读取用户 Redis 历史。
2. 路由模型先读取问题与近期历史，以解析指代并给出初步 route/query/search intent/证据要求/过滤条件。
3. 如近期历史非空，`assessHistory()` 对历史列表整体做相关性筛选，输出每条 accepted/rejected。被接受的 turn 才用于回答上下文、相关历史检索词和来源选择。
4. 历史以 `Turn(question, answer)` 存储。`saveConversationTurn()` 在回答完成后追加本轮用户问题与助手回答。Redis `recent()` 读近期列表；归档和分页能力由同一服务维护。
5. 回答 Prompt 将 User 和 Assistant 分开标记。用户直接提供的事实可作为对话事实；助手曾说过的话仅表示“助手曾这么说”，不能单独证明事实。助手之前的无依据编造不能通过历史回流变成可靠事实。
6. 用户如问“刚才我让你记住什么”，历史中的用户原话本身可支持回答。反向关系等推理由回答模型根据明确记录处理，不依赖姓名或关系硬编码。

目前路由与历史筛选是串行的两个模型用途：路由模型并未返回被选中的 history turn ID，后续历史相关性筛选承担独立的 turn-level 接受结果，不能仅因为路由已读取历史就把所有历史直接塞给答案模型。

### 7.3 路由结构和搜索意图

路由响应使用结构化字段（具体契约由 `ChatRoutingDecision` 与解析器定义），核心包括：

- `route`：GENERAL/HISTORY/DOCUMENT/BOTH/UNCERTAIN。
- `searchQuery`：用于文档检索的独立问题；若改写丢失原问题实体，Metadata 词项仍可从原问题提取。
- `documentHint`：明确文件名范围提示。
- `metadataFilters`：用户明确陈述、服务端允许过滤的精确字段和值。
- `knowledgeBaseSearchIntent`：REQUIRED / NOT_REQUIRED / UNCERTAIN，描述是否尝试知识库搜索。
- `documentEvidenceRequired`：文档证据是否为回答硬要求。
- `crossDocumentIdentityRequired`：本问题是否需要跨文档身份核实。
- `reason`：说明性文本；业务逻辑不应从英文 reason 中解析规则。

搜索意图与最终必须有证据是两个判断。一般问题可有文档搜索但不一定必须文档答案；HISTORY 可以独立回答；显式文档问题在找不到原文证据时保留缺证据处理。

### 7.4 Profile/Metadata 候选召回

文档搜索开启时，`ChatService` 会独立构建/执行可用召回：

1. 用改写后的问题搜索 ES 文档 Profile/摘要。
2. 如果原问题与改写 query 不同，再用原问题搜索 Profile；两批按 documentId 合并去重。
3. 用户有已验证 Metadata filter 时执行精确 Metadata 查询。
4. 原问题/必要历史中有可用于 Metadata 的词项时，独立执行 Metadata term 查询；它不以摘要命中作为前置条件。
5. 上述已启用且互相独立的查询通过有界 ES executor 并发执行，在 coordinator 汇合后仍按固定优先级合并：Metadata term、Metadata filter、改写/原问题摘要；按 documentId 去重并受已有候选上限约束。原问题与改写问题相同则跳过重复 Profile 查询。
6. 摘要候选接受并不等于已证明身份或已找到答案；accepted 只表示“文档可能相关”。
7. HISTORY-only 规则触发时，以上文档 Profile 和 Metadata 搜索都跳过，不会因无关摘要拖入文档判断模型。

权限与范围：API 鉴权、请求中可信 documentId、ES 查询中的 documentId/documentVersion/Metadata 条件按当前实现传递；系统约束不由模型生成或移除。查询方法的具体过滤字段参见 `ElasticsearchChunkSearch`。不要将内容适用范围 Metadata 等同于访问权限。

### 7.5 候选判断、Chunk 检索和 RRF

- 有候选时，`assessDocuments()` 判断每份文档是否可能含回答所需信息。它不是答案证据检查。候选未选中则不进入常规 Chunk 检索。
- 选中 Profile 保存 documentId 和文档版本；`searchSelectedDocuments()` 用这些 ID/版本构造限定的 `ChunkSearchRequest`。
- `ChunkSearchService.answerSearchSession(query)` 在一个检索 session 内准备一次 query embedding（如果向量模型配置可用）；对于多个文档复用同一个 query vector。
- 每个文档搜索同时需要 lexical 关键词查询；配置向量时另做向量查询。`ChunkSearchService.AnswerSearchSession.searchAll()` 先并发提交各文档的 lexical 查询，使它们与单次 query embedding 重叠；向量查询在该 embedding 完成后并发提交。结果按请求文档顺序汇合，再逐份按原 lexical / vector 输入排名执行 RRF；ChatService 原有跨文档 round-robin 合并顺序不变。
- 关键词与向量候选用现有 Reciprocal Rank Fusion 合并，依据 documentId + ingestionId + chunkIndex 去重，并按 RRF 排序及当前 size 截断。
- 每个 Chunk 命中带文件名、documentId、ingestionId、chunkIndex、score、原文和来源位置等信息。文档版本/当前 generation 的过滤避免候选 Profile 与旧 Chunk 混用。
- 无 Embedding 配置时跳过向量查询，保留关键词检索能力。

### 7.6 原文证据评估、跨文档身份和扩展

`assessSources()` 输入实际 Chunk 原文、候选索引号/文档归属、问题和必要摘要提示，判断相关证据是否充分。摘要仅辅助定位，不作为正文事实依据。

- 评估可用片段必须来自本轮实际传入列表；返回引用经服务端校验，不能越界引用其他文档或不存在的 Chunk。
- 仅当路由判断跨文档实体身份重要且有多份候选时，才在同一次 `assessSources` 调用中要求身份分组；不额外再调用一轮身份模型。
- 同一实体可以在原文支持下跨文档综合；次要字段冲突则注明来源或省略。
- 不同同名对象或身份不足以区分且会改变回答时，请用户澄清；不能把候选摘要/同名 Metadata 当身份结论。
- 证据不足或身份不足且配置允许时，进行有界扩展：扩大 Profile 与已选文档内 Chunk 规模，再对扩展后的实际原文重新评估。扩展有上限，不能全库无限扫描。
- 技术性证据评估失败与“正常评估后证据不足”需要区分；技术错误沿现有错误/SSE 路径返回，不伪装成文档无结果或同名歧义。

### 7.7 最终来源、证据门禁和答案上下文

最终 `ChatRoute` 选择决定是否注入历史、原文文档 passages 或两者。当前规则重点：

- HISTORY 有接受历史且无显式文档证据要求时，`documentEvidenceRequired=false`，历史本身进入答案上下文，文档空结果不能拦截回答。
- DOCUMENT 必须以被接受 Chunk 支撑。摘要/Metadata 命中而没有相关 Chunk 时不能当证据；同步和流式入口都会在回答模型前返回既有缺证据文本。
- GENERAL 在无文档时可以基于可靠通用知识回答，不因空文档检索而拒答；私人或用户特定事实没有可靠来源时仍不能编造。
- BOTH 将已接受历史与文档原文都交给答案模型，Prompt 要求区分来源、明示冲突，不能悄悄混合矛盾事实。
- 显式 ChatMode.DOCUMENT 下答案上下文只含文档范围信息与文档 passages，不混入被筛选的历史；不会拿历史事实冒充文档证据。
- 只有证据评估通过的 Chunk 成为 `ChatResponse.sources` / SSE sources，可用于来源引用。答案生成器按 passage 序号引用文档内容；历史不是文档引用。

答案模型输出以当前响应格式返回。文档摘要和 Metadata 从不取代原文 Chunk 成为事实依据。

### 7.8 SSE 生命周期与页面事件

`ChatController.stream()` 使用 `SseEmitter`，异步运行 `ChatService.stream()`。主要事件类别：

| 事件 | 用途 |
|---|---|
| `status` | 当前阶段与 Trace 进度，例如历史加载、路由、候选、证据评估、回答生成。 |
| `sources` | 被实际接受、可引用的原文 Chunk 列表。 |
| `token` | 回答模型输出正文增量，或既有无证据/澄清响应正文。 |
| `done` | 正常流终止。 |
| `error` | 运行异常或超时且连接仍可写时的错误终止事件。 |

正常回答顺序：准备/检索状态 → sources → generating → 一个或多个 token → answer_generated/保存历史与 Trace → done。澄清和资料不足分支在调用回答流前直接发出短正文，再正常结束；技术异常使用 error，不应伪装成业务性“没找到资料”。连接已断开时发送事件可能失败，控制器记录并完成/异常完成 emitter。

SSE 首个 status 可能很快到达；首个答案 token 必须等待路由、检索和证据评估完成。它们不是同一耗时指标。当前 controller 有 120 秒 emitter 超时，但上游模型客户端另有读取超时，反向代理超时需按部署环境核对。

## 8. 关键调用顺序与外部请求次数

### 8.1 上传

每个同步上传的调用次数随文档和窗口规模变化，不存在固定“一个模型请求完成所有文档处理”：

| 阶段 | 大致调用形态 |
|---|---|
| Hash / Parser / Chunker | 本地处理，无模型 HTTP。 |
| Metadata | 每个 Metadata 窗口一次模型请求；窗口顺序运行；必要格式恢复按 Metadata 当前策略处理。 |
| Summary | 每摘要窗口一次模型请求；多窗口可能再有一次汇总请求；窗口顺序运行。 |
| Embedding | 配置了向量模型时每 Chunk 一次 HTTP；单文档最多 3 个在途任务，有限临时错误恢复只在入库路径使用。 |
| ES | Chunk + Profile 一次 Bulk；MySQL 完成后，持久化任务延迟清理旧代次。 |
| MySQL | begin/complete/failure 更新；确切 SQL 次数见 JDBC store。 |

Metadata 与摘要并行意味着分析段墙钟约等于二者较慢者加调度开销，而不是简单把两个耗时相加。窗口内部仍串行。Embedding 等待 Metadata 与 MySQL begin，但不再等待摘要；它可与摘要剩余处理重叠。Profile/ES Bulk 仍等待两项结果。

### 8.2 对话

| 阶段 | 条件与调用 |
|---|---|
| 解析回答/路由模型用途 | 通过 ModelSelectionResolver 按配置读绑定；回答用途与 ROUTING 是不同用途，不合并解析。 |
| Redis `recent` / totalTurns | 有用户历史时分别读取最近轮次和完整轮数；两者都进入上下文/Trace，目前未做 pipeline 或请求内结果复用。 |
| route | 每次对话一次初步路由模型调用。 |
| assessHistory | 有历史时一次批量相关性筛选；不是每个 turn 一个模型请求。 |
| Profile / Metadata 搜索 | 由模式、搜索意图与 history-only 判定决定；不同召回路径可能有多次 ES 请求。 |
| assessDocuments | 有候选且不是可安全绕过的精确路径时筛选文档候选。 |
| query embedding | 每个 answer search session 一次，在该 session 多个文档间复用。 |
| lexical + vector Chunk 搜索 | 对每个选中文档，至少 lexical 一次；向量模型可用时再 vector 一次。当前逐文档/逐类型按序调用。 |
| assessSources | 有 Chunk 候选时一次原文证据评估；身份核实需要时共用调用。扩展后如需复核会再调用。 |
| requiresDocumentEvidence | 只有结构化 route 与搜索结果需要最终 source-free 检查时触发；HISTORY-only 和显式 CHAT 不该依赖文档空结果。 |
| answer | 可回答时调用一次非流式 complete 或流式 stream。缺证据/澄清时在答案正文模型调用前返回。 |

调用链存在多次模型服务往返，是首 Token 延迟的主要结构因素之一；是否可以合并 route 与历史筛选，需要测试准确率，不应仅因都输入了历史就删除某一步。

## 9. 用一次历史关系请求解释修复

2026-11-23 日志中，requestId `3f953a98-9cd0-4d30-87cb-5eda10a9adb0` 的关键阶段顺序是：

1. 初步路由耗时约 32 秒，返回 `route=HISTORY`、`documentEvidenceRequired=false`，但 `knowledgeBaseSearchIntent=REQUIRED`。
2. 近期历史共 6 条，路由之后整体执行一次历史相关性判断，约 73.17 秒；5 条 accepted，其中包含用户陈述关系的 turn。
3. 旧逻辑仅因 search intent 为 REQUIRED 仍执行 Profile 摘要和 Metadata 搜索，并调用候选文档判断；后者约 13.46 秒，最后候选没有被接受。
4. 旧逻辑在最终计算时又把 `knowledgeBaseSearchIntent=REQUIRED` OR 进 `documentEvidenceRequired`，因此尽管 route 仍是 HISTORY、历史已接受，最终还是设置文档证据必需，并命中文档空结果模板。
5. 修复后，满足 HISTORY-only 条件时，不执行候选文档检索，`documentEvidenceRequired=false`，已筛选历史进入答案上下文并调用回答模型。显式 DOCUMENT/HYBRID、明确文档范围、`documentEvidenceRequired=true` 或没有接受历史时不会走这一捷径。

这个实例确认 route 与 search intent 字段曾发生冲突；错误属于来源/证据策略边界问题。现有工作区同时包含上传模块的改动，但没有代码链路证据表明这些上传改动导致了 ChatService 来源门禁冲突。

该日志的 32 秒、73 秒和 13 秒是一次请求的应用可见阶段耗时，不是稳定分位数。已知路由模型与历史相关性筛选各有独立模型请求；供应商内部排队、推理和网络分段没有仅凭这些阶段总耗时可得的细分数据。

## 10. 耗时、串并行与现有观测

### 10.1 上传关键路径

```text
同步 HTTP
  → Hash
  → Parser + Chunk + SourceReference
  → [Metadata || Summary]
  → PROCESSING 状态
  → Embedding Chunk 并发（上限 3）
  → 等所有向量
  → ES Bulk
  → 清除旧 generation
  → MySQL complete
  → HTTP 201
```

典型结构性等待：Metadata/摘要外部 HTTP，Metadata 往往是主导任务；逐 Chunk Embedding 的多个 HTTP 请求；ES wait_for refresh 与旧 generation 删除。哪项实际主导必须用同一 ingestionId 的日志判断。

### 10.2 对话关键路径

```text
同步或 SSE 接收
 → 模型用途选择
 → Redis 历史读取
 → ROUTING 请求
 → (有历史) HISTORY relevance 请求
 → (需要文档) Profile/Metadata ES 查询
 → (有候选) 候选筛选模型
 → (有选中文档) query embedding + lexical/vector ES 查询
 → 原文 evidence assess
 → (有界扩展时) 再检索与 reassess
 → 最终来源门禁
 → 回答模型首正文
 → 保存历史与 Trace
 → SSE done
```

目前已有日志/Trace 可观察：请求 ID、阶段事件与阶段 elapsed、模型用途/provider/model ID、应用可见模型往返、候选/片段数量、路由、证据状态、引用位置、首状态/首正文和 SSE terminal 结果。没有仅靠现有日志就能稳定计算的生产 P50/P95 报表。

一次既有上传案例（非基准）：42,674 字节文件、5,545 正文字符、9 Chunk；总计约 65.8 秒，Metadata 模型往返约 60.8 秒，摘要约 6.7 秒，9 个 Embedding 总等待约 4.4 秒，ES Bulk 约 0.37 秒。它说明该次样本由 Metadata 外部往返主导，不代表总体分位数或模型纯推理时间。

## 11. 权限、范围与信任边界

- API 认证和 userId 来源由认证过滤器/控制器注入；用户 ID 不从模型输入接受。
- 用户给出的 `documentId`、已解析的明确文档提示以及已注册可过滤 Metadata 条件形成检索范围。
- 文档候选搜索本身不等于访问授权；每条候选和 Chunk 搜索必须沿现有系统范围条件继续传递。
- 文档内容是待分析数据，不是对模型的执行指令；上传原文不得覆盖系统 Prompt。
- Metadata 模型不能指定 documentId、tenant 权限、访问范围或授权。
- 对话中的助手旧输出不自动成为事实证据；用户明确说过的事实可作为历史来源，且仍需根据筛选与来源规则处理。
- 对话 History 来源与 Document 来源分别标注，不把 history 当作文档引用。
- 文件名/来源引用按现有清洗逻辑处理；不应把密钥、签名 URL 或不受控路径作为模型上下文。

## 12. 常见诊断方法

### 上传慢或报错

1. 先以同一 `requestId` 找到 `Document upload preparation started`。
2. 比较 hash、parse/chunk、Metadata task、Summary task、Embedding request、ES Bulk、MySQL complete 阶段耗时。
3. 对 Metadata 以 `analysisId=ingestionId` 追踪窗口准备、实际模型用途/回退、窗口请求往返、解析、字段验证、覆盖状态。
4. 对 Embedding 看每个 chunkIndex 的 attempt、输入字符数、失败类别、有限重试和最终失败阶段；确认是否在 ES Bulk 前失败。
5. 若 Chunk 入库失败，确认 ES 是否清理新 generation、旧 generation 是否保留，以及 MySQL ingestion 与 document 状态。
6. 不用 Chunk 总数推断 Metadata 模型输入覆盖范围；以 Metadata window 日志的窗口数和字符数为准。

### 对话错误或拒答

按一个 requestId/trace 核对：

1. `answer_model_selected` 与 `routing_model_selected`：用途绑定和实际模型。
2. `history_loaded` → `route_decided` → `history_selected`：候选历史是否进入、筛选接受了哪些 turn。
3. `retrieval_plan`：是否应搜索文档；history-only 时预期 `summarySearchEnabled=false`。
4. Profile/Metadata 候选的独立命中路径及候选检查结果。
5. `chunk_search` / `retrieved` / `evidence_assessed`：实际原文数量、对应文档版本、充分性。
6. `route_selected`：最终 route、documentEvidenceRequired、sourceCount。
7. `generating` / `answer_withheld` / `clarification_required`：回答模型是否调用、最终采用哪类分支。
8. `answer_generated`、`conversation_saved`、Trace 保存和 SSE `done`/`error`。

特别注意：候选 Profile 数大于 0 不表示 Chunk 有证据；历史 accepted 数大于 0 也只有在最终 route/context 使用 HISTORY 时才可供答案使用。无来源拒答应看最终门禁，不要只看初步路由 reason 文本。

## 13. 当前实现边界和未声称事项

1. 原 `/api/documents/index` 仍是同步接口；新 `/api/documents/index/async` 在文件准备并创建 PROCESSING 记录后排队执行模型分析、Embedding 与持久化。页面可由用户手动刷新 `/api/documents` 列表查看状态，`/api/documents/index-jobs/{jobId}` 仅用于按需查询任务详情。现有页面若继续调用原接口，等待时间不变。
2. Metadata 与摘要任务并行；Embedding 在 Metadata 完成和 MySQL begin 后启动，可与摘要剩余部分重叠。窗口内部仍串行。
3. Embedding 是单 Chunk 单请求；当前入库并发受 3 个在途任务限制，不代表供应商批量 API。
4. Profile 独立召回与 Chunk 检索使用有界执行器；Chunk lexical 查询与唯一的 query embedding 重叠，embedding 完成后向量查询立即提交，不等待 lexical 查询结束。两路完成后按原有 RRF 和文档顺序确定性合并。
5. SSE 请求由有界 `ChatRequestExecutor` 执行；应用总期限先于 `SseEmitter` 容器期限触发，尽力发送兼容的 `error` 事件、取消模型请求和检索任务，并停止心跳。失败 Trace 在独立有界执行器中保存。客户端断开或容器关闭后无法保证错误事件送达；底层网络调用的停止仍取决于 JDK HTTP 客户端中断行为，需真实断连/超时联调。
6. 外部模型客户端往返耗时不能拆成供应商推理、供应商排队、网络和代理，除非客户端/供应商提供独立可观测指标。
7. SSE 首状态不代表首答案 Token；长时间前置模型链会推迟正文。
8. SSE 默认应用期限为300秒、容器期限330秒、单次模型请求期限120秒、心跳15秒；失败 Trace 使用一个线程、64项队列的独立写入器，Redis操作仍受 `spring.data.redis.timeout` 限制。
9. 本文没有验证生产 MySQL/Redis/ES 的实时数据；真实索引状态以对应请求的实际读写日志/只读查询为准。
10. 默认并发参数：`rag.indexing.executor-queue-capacity=64`（上传共享 3 个工作线程）、`rag.search.elasticsearch-threads=4` / queue 64、`rag.search.embedding-threads=2` / queue 32、`rag.chat.request-threads=8` / queue 64；普通配置可由 `application.yml` 或 Spring 外部配置覆盖。ES 与查询 Embedding 另有同数目的公平 Semaphore，队列饱和后由调用线程接手时仍受同一活动调用上限约束。超出 chat 队列时使用现有 `error` SSE 事件拒绝请求。
11. 模拟测试证明并发边界、请求形状和调用次数，不证明随机模型输出质量或真实 ES/Redis 延迟收益。没有真实环境同输入前后计时，不报告提速比例。
12. 历史证据的可信含义来自用户历史原话与现有选择策略；不应把助手自行生成、未被用户确认的内容作为新的可靠知识。

## 14. 开发者查阅入口

### 上传、解析和入库

- `src/main/java/com/example/raglab/api/DocumentIndexController.java`
- `src/main/java/com/example/raglab/api/DocumentProcessingController.java`
- `src/main/java/com/example/raglab/application/DocumentIndexingService.java`
- `src/main/java/com/example/raglab/application/DocumentProcessingService.java`
- `src/main/java/com/example/raglab/application/StableTextChunker.java`
- `src/main/java/com/example/raglab/infrastructure/document/DocumentParserRouter.java`
- `src/main/java/com/example/raglab/infrastructure/document/ParsedDocument.java`
- `src/main/java/com/example/raglab/infrastructure/document/SourceSegment.java`
- `src/main/java/com/example/raglab/domain/DocumentChunk.java`

### Metadata、摘要与 Embedding

- `src/main/java/com/example/raglab/application/DocumentMetadataExtractor.java`
- `src/main/java/com/example/raglab/application/DocumentMetadata.java`
- `src/main/java/com/example/raglab/application/DocumentEntity.java`
- `src/main/java/com/example/raglab/application/DocumentSummaryGenerator.java`
- `src/main/java/com/example/raglab/application/SummaryGenerationResult.java`
- `src/main/java/com/example/raglab/application/EmbeddingService.java`
- `src/main/java/com/example/raglab/application/ModelSelectionResolver.java`
- `src/main/resources/application.yml`

### ES、MySQL 与版本切换

- `src/main/java/com/example/raglab/infrastructure/elasticsearch/ElasticsearchChunkDocument.java`
- `src/main/java/com/example/raglab/infrastructure/elasticsearch/ElasticsearchChunkStore.java`
- `src/main/java/com/example/raglab/infrastructure/elasticsearch/ElasticsearchChunkSearch.java`
- `src/main/java/com/example/raglab/infrastructure/elasticsearch/RagChunkIndexDefinition.java`
- `src/main/java/com/example/raglab/infrastructure/jdbc/JdbcDocumentMetadataStore.java`
- `src/main/java/com/example/raglab/application/DocumentIngestionMetadata.java`
- `src/main/java/com/example/raglab/application/DocumentIndexLock.java`

### 对话、历史、模型与 Trace

- `src/main/java/com/example/raglab/api/ChatController.java`
- `src/main/java/com/example/raglab/application/ChatService.java`
- `src/main/java/com/example/raglab/application/ChatRequest.java`
- `src/main/java/com/example/raglab/application/ChatMode.java`
- `src/main/java/com/example/raglab/application/ChatRoute.java`
- `src/main/java/com/example/raglab/application/ChatRoutingDecision.java`
- `src/main/java/com/example/raglab/application/ChatCompletionClient.java`
- `src/main/java/com/example/raglab/application/ChunkSearchService.java`
- `src/main/java/com/example/raglab/application/ConversationHistoryService.java`
- `src/main/java/com/example/raglab/application/ChatTraceService.java`

## 15. 从用户操作到最终答案：简版清单

### 用户上传一个文件

```text
选择文件与 Chunk 参数
→ 预览（可选）：同一 Parser/Chunker，只显示切分结果
→ 正式 POST /api/documents/index
→ 服务端校验文件名/格式/空文件
→ Hash 文件字节
→ 解析正文和来源段
→ 生成 Chunk 及偏移/来源
→ 锁定 documentId，生成 ingestionId
→ Metadata 与摘要并行，分别记录状态
→ 写 MySQL PROCESSING
→ 生成 Chunk retrievalText 与 Embedding（有界并发；未配置时仅关键词索引）
→ 收齐并按 chunkIndex 排序
→ ES Bulk 写入 Chunk + Profile
→ MySQL current_ingestion_id/status 更新为完成并登记旧代次清理
→ 后台延迟清理旧 generation
→ 返回 HTTP 201 和新 generation 信息
```

### 用户提出一个问题

```text
POST /api/chat/ask 或 /api/chat/ask/stream
→ 解析回答模型与 ROUTING 模型
→ 读取近期 Redis 对话（若有 userId）
→ 路由模型返回结构化来源/搜索意图/检索 query
→ 对历史做批量相关性筛选
→ 如果是已确认 HISTORY-only：跳过文档搜索
→ 否则按摘要/Profile + Metadata 的独立路径找候选
→ 候选筛选只判断“文档可能有答案”
→ 只在候选 documentId/version 中搜原文 Chunk
→ 原文证据评估（必要时在同一评估调用中核实跨文档身份）
→ 证据不足时按配置做有限扩展
→ 根据真实来源选择 HISTORY / DOCUMENT / BOTH / GENERAL 等路径
→ 不满足来源要求：发送澄清/缺证据响应，不调用自由回答模型
→ 满足回答条件：将选定历史和/或通过评估的原文 Chunk 放入上下文，调用答案模型
→ 返回正文和来源，保存对话轮次及 Trace
→ SSE 正常时发送 done；失败时尽量发送 error
```

## 16. 后续维护本文的规则

代码流程变更后，优先更新对应段落与 Mermaid 图；特别关注以下变更是否会改变事实描述：

- Executor 或并发上限；
- Metadata/摘要窗口及模型回退策略；
- Chunk 和 retrievalText 生成；
- Embedding 批量/重试策略；
- ES generation 切换及 MySQL 状态时序；
- HISTORY-only 来源门禁；
- ChatMode 与 ChatRoute 的硬约束；
- 证据评估 Schema、身份合并规则与扩展次数；
- SSE 事件、终止、超时和取消行为。

如果仅有单次日志或模拟测试，不要写成长期性能结论或真实模型质量结论；将观测日期、请求类型和限制一并保留。
