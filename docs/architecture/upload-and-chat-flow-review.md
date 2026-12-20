# 当前文档上传与 RAG 对话流程（供缺陷评审）

> 更新日期：2026-11-22  
> 目的：按当前仓库实现说明上传、解析、索引和对话的真实执行顺序，标出同步、并行、模型调用和延迟风险，供外部 GPT 独立评审。本文只记录代码现状和待验证风险，不代表这些风险都已在生产中复现。

## 1. 系统组件和数据去向

| 内容 | 当前存储/组件 | 用途 |
|---|---|---|
| 文档记录、入库状态、摘要及 Metadata 字段 | MySQL（`DocumentMetadataStore`） | 管理文档、状态和摘要/Metadata 查询 |
| 原文 Chunk、向量、文档摘要 Profile、检索 Metadata | Elasticsearch（Chunk 与 Profile 共用索引代次） | 文档候选搜索、全文/向量 Chunk 检索、原文证据 |
| 会话近期历史与历史归档 | Redis | 近期对话上下文、会话轮数与分页历史 |
| 模型凭据与用途绑定 | MySQL 配置存储，密钥经现有 cipher 解密 | 按用途解析 ROUTING、CHAT/ANSWER、EMBEDDING、Metadata/摘要回退模型 |

关键数据关系：一次文档处理生成 `documentId` 和 `ingestionId`；`ingestionId` 作为该文档当前内容代次标识。每个 Chunk 及 Profile 都携带这两个标识，搜索按文档及代次约束。ES 批量写入新代次成功后才删除旧代次；新代次写入失败会清理失败代次，以保留旧代次。

## 2. 上传与解析：当前实际调用顺序

主要入口是 `POST /api/documents/index`，不是预览接口。预览入口 `POST /api/documents/preview` 只解析并切分，不调用 Metadata/摘要模型、不生成向量、不写入数据库或 ES。

```mermaid
sequenceDiagram
    participant UI as 上传页面
    participant API as DocumentIndexController
    participant Svc as DocumentIndexingService
    participant Parse as Parser + Chunker
    participant Pool as ingestionExecutor（固定3线程）
    participant Meta as DocumentMetadataExtractor
    participant Sum as DocumentSummaryGenerator
    participant Emb as EmbeddingService
    participant DB as MySQL
    participant ES as Elasticsearch

    UI->>API: multipart 上传（同步 HTTP）
    API->>Svc: index(file, documentId, chunkSize, overlap)
    Svc->>Svc: 计算文件 SHA-256
    Svc->>Parse: 解析正文并切分 Chunk（同步）
    Parse-->>Svc: 正文、Chunk、来源位置
    Svc->>Svc: 获取文档锁，创建 ingestionId
    par 文档 Metadata
        Svc->>Pool: 提交 Metadata 任务
        Pool->>Meta: 逐窗口调用模型、合并、校验
    and 文档摘要
        Svc->>Pool: 提交摘要任务
        Pool->>Sum: 逐窗口调用模型，必要时再汇总
    end
    Svc->>Svc: join 等待 Metadata 与摘要都结束
    Svc->>DB: 写 PROCESSING 文档记录
    par 各 Chunk Embedding（最多3个任务并行运行）
        Svc->>Pool: 每个 Chunk 提交一个任务
        Pool->>Emb: 每个 Chunk 单独发一次 HTTP embedding 请求
    end
    Svc->>Svc: join 等待全部向量完成
    Svc->>ES: 一次 Bulk 写入全部 Chunk + Profile
    ES-->>Svc: Bulk 成功后清理旧代次
    Svc->>DB: 更新完成状态
    Svc-->>API: 返回 documentId、ingestionId、Chunk 数量等
    API-->>UI: HTTP 201
```

### 2.1 解析和切分

`DocumentParserRouter` 按文件扩展名分发到 TXT/Markdown、PDF、DOCX、PPTX、XLSX 或 HTML 解析器；文件名会先清理路径部分。解析器返回正文与可用的页码、章节、表格/单元格等 `SourceSegment`。`DocumentProcessingService.preview(ParsedDocument, ...)` 调用同一 `DocumentChunker` 切分并将来源段映射回 Chunk。

默认切分参数为 `chunkSize=800`、`overlap=100`，单位是 Java 字符串长度（UTF-16 code unit）；接口可覆写，合法 chunkSize 范围 100–10000，overlap 必须小于 chunkSize。预览和正式上传共用解析/切分服务。

正式上传在解析前先对上传字节计算 SHA-256，再调用解析器读取文件内容。因此文件字节至少会被读取两次（哈希和解析）；通常不是主要耗时来源，但大文件/内存型 MultipartFile 值得测量。

### 2.2 Metadata 与摘要：并行启动，任务内部仍然串行

`DocumentIndexingService.indexWhileLocked` 将 Metadata 和摘要两个任务提交到同一个固定 3 线程的 `ingestionExecutor`，随后在上传请求线程上 `join` 两个 Future。两项任务可以重叠，但 HTTP 上传仍一直等到后续向量生成、ES 写入和 MySQL 完成。

**Metadata：**

- 用途优先级：`INFORMATION_EXTRACTION` → `DOCUMENT_SUMMARY` → `ANSWER` → `CHAT`。
- 将已有 Chunk 内容组成最多约 12000 字符的输入窗口，并带 Chunk 标识；每个窗口通过 `for` 循环逐个请求模型，窗口之间不并发。
- 当前响应格式解析配置最多两次尝试（格式/JSON 错误时才走第二次尝试）；模型请求成功后还要做字段结构、原文证据、实体/主体引用等服务端校验和窗口合并。
- 提取失败不会阻断 Chunk 入库，返回文件名标题等降级 Metadata，并标记为 `PARTIAL`。字段缺少不一定意味着整次任务失败。

**摘要：**

- 用途优先级：`DOCUMENT_SUMMARY` → `ANSWER` → `CHAT`。
- 先按约 10000 字符窗口组织全文。每个窗口由循环依次调用模型；多窗口时再发一次合成摘要请求。单窗口无需额外合成。
- 失败窗口会被记录；全部窗口失败时走标记为降级/部分覆盖的摘要路径。摘要与 Metadata 是分开的模型任务。

因此上传分析阶段的墙钟时间大致是两项任务中较慢的一项，但如果任一任务包含多个窗口，内部模型调用仍会累计串行耗时。两任务若命中同一个回退模型，会同时向同一模型服务发请求；可能减少墙钟时间，也可能争用同一供应商并发/额度。仓库代码没有显示专门的供应商级限流或并发隔离。

### 2.3 向量生成与持久化

- Metadata 和摘要都完成后，才写 MySQL 的 `PROCESSING` 记录；所以昂贵的分析阶段进行时，数据库状态记录还未建立。
- 若已配置 Embedding，系统为每一个 Chunk 创建一个异步任务，但这些任务仍使用同一个 3 线程池，最多约 3 个同时执行。每个任务调用一次 `EmbeddingService.embed(retrievalText)`，不是批量向量请求。
- `retrievalText` 是简短的文档上下文前缀（可用标题/章节等）加原始 Chunk；文档摘要不会被复制进每个 Chunk。Chunk `content` 仍保留原文，用于最终回答证据。
- `EmbeddingService.embed` 每次都会重新解析 EMBEDDING 模型配置。入库前还调用 `configured()` 与 `modelKey()`。`ModelSelectionResolver.resolve` 会查用途绑定、连接并解密 key；当前 resolver 本身没有缓存。此处有每个 Chunk 重复模型配置读取/解密的成本可能，需用实际耗时拆分验证。
- 所有 Chunk 的 Embedding 都结束后，才执行一笔 ES Bulk 写入。向量请求失败会使当前代次入库失败并记录失败状态；不会先写已完成的部分 Chunk。
- 没有 Embedding 模型时，向量为 null，Chunk 仍能走关键词检索。文档 Profile 保存摘要、业务 Metadata、系统 Metadata 和 Metadata 检索投影；Profile 不是普通正文 Chunk。

## 3. 对话与 RAG：当前实际调用顺序

API：`POST /api/chat/ask` 为非流式；`POST /api/chat/ask/stream` 为 SSE。SSE 超时在 `ChatController` 中固定为 120 秒；后台处理用 `CompletableFuture.runAsync`，未指定专用 Executor，使用 JVM 公共 ForkJoinPool。状态事件会在准备阶段发送，但回答正文要等 `ChatService.prepare` 完成后才开始。

```mermaid
flowchart TD
    A[接收请求 / SSE started] --> B[选择 CHAT/ANSWER 模型]
    B --> C[读 Redis 近期历史与总轮数]
    C --> D[ROUTING 模型：解析指代、生成检索问题、结构化路由]
    D --> E{是否有历史}
    E -- 有 --> F[额外 ROUTING/回答模型调用：筛选相关历史]
    E -- 无 --> G[结构化搜索计划]
    F --> G
    G --> H{是否需要查文档}
    H -- 否 --> N[组装普通回答上下文]
    H -- 是 --> I[摘要候选搜索 + Metadata 精确候选搜索]
    I --> J[合并去重候选]
    J --> K{明确 Metadata Filter 命中?}
    K -- 是 --> L[候选直接选入原文验证]
    K -- 否 --> M[模型批量评估文档摘要/Metadata]
    L --> O[按文档顺序逐个做 Chunk 混合检索]
    M --> O
    O --> P[Embedding query 一次；每文档关键词 ES 后向量 ES]
    P --> Q[Evidence 模型评估 s/a，必要时包含跨文档身份判断]
    Q --> R{证据不足且扩展启用?}
    R -- 是，最多配置次数 --> I
    R -- 否 --> S[确定回答/澄清/缺证据/检索错误]
    S --> T[如有需要，再调模型判断是否必须有文档证据]
    T --> U[Answer/Chat 模型流式生成]
    N --> U
    U --> V[Redis 保存对话，保存执行 Trace，SSE done]
```

### 3.1 进入回答前的模型调用

按实际请求分支，下列调用按顺序执行，并非每个问题都全部执行：

1. **选择回答模型。** 自动模式通常优先 CHAT，DOCUMENT/HYBRID 优先 ANSWER，另一用途可回退。
2. **读取近期会话。** Redis 近期历史默认上限 10 轮、TTL 24 小时；另有历史归档用于总轮数和分页。`recent` 与 `totalTurns` 是顺序读取。
3. **路由模型调用（非流式）。** 路由模型一次承担指代补全、独立检索问题、初步 Route、是否查知识库、证据需求、元数据条件和是否跨文档身份核实。回答正文不会在这里生成。
4. **相关历史筛选（仅历史非空）。** `assessHistory` 是第二次独立模型调用。路由模型已读取同一批近期历史，这一步又对历史逐轮筛选；二者串行且历史内容有重复输入。
5. **文档 Profile 候选查询。** 对话流程按条件顺序调用 ES：改写 query 摘要检索；若原问题与改写不同，再检索原问题；有路由 Metadata Filter 时再查一次精确 Metadata；有原文词项时再查一次 Metadata 词项。每个 ES 调用同步串行。仅在初次没有候选且扩展开启时，才执行一轮扩大后的候选搜索。
6. **候选文档复核。** 一般情况下，所有摘要/Metadata 候选打包成一次模型调用，判断可能相关的文档；明确的 Metadata 精确条件命中路径可跳过该模型调用。候选的 summary/metadata 只是定位线索，不作为回答证据。
7. **Chunk 检索。** `answerSearchSession` 为检索问题生成一次 query embedding，并重用于多个候选文档；之后 `searchSelectedDocuments` 用 `for` 循环按文档逐个查。每份文档先同步关键词查询，再同步向量查询。两路召回在同一文档内不是并行执行；不同文档也不是并行执行。混合结果用 RRF 合并。
8. **原文证据评估。** 召回 Chunk 和选中文档摘要（仅 locator）进入一次 `assessSources` 模型请求。通常只做证据判断；路由标记为跨文档身份核实且多个文档入选时，Prompt 才要求身份分组。身份字段异常与核心 `s/a` 错误现在分开处理。
9. **有界扩展。** 当证据/身份状态不足且配置允许时，先扩大文档候选，再按文档重复 Chunk 检索与证据评估；默认扩展开关开启、最大 1 轮。以上检索与模型调用按当前方法顺序串行。
10. **最终来源策略。** 特定条件下（搜索过文档、无有效来源、路由未要求文档且不是显式 CHAT/HYBRID）会再调用 `requiresDocumentEvidence` 模型，独立判断能否无来源回答。它和之前路由调用串行。
11. **最终回答。** 只有 `prepare` 完成后才调用 Answer/Chat 模型流式输出。流式时正文 Token 才开始到前端。随后保存 Redis 会话、Trace 并发送 done；若准备阶段异常，Controller 尝试发送 error 事件。

### 3.2 检索范围和证据

- 文档候选来自摘要/Profile 匹配和 Metadata 精确值匹配，合并时按 documentId 去重，再受候选上限限制（默认 Profile 候选 5、最终选文档 3）。
- 摘要/Profile 搜索在当前 ES 查询中对 `documentSummary` 和 `metadataDescription` 执行全文 `match`；它不是摘要向量召回。
- Metadata exact 条件和从原问题/历史提取的词项是独立候选来源。路由元数据过滤用于可信条件；原始 Metadata 词项只召回候选，不自动变成 Chunk 硬过滤条件。
- Chunk 搜索有 documentId 和对应 ingestion/version 范围。摘要/Metadata 命中不等于证据；只有通过证据评估的原文 Chunk进入回答上下文和来源。
- 被选中文档按 `documentId` 串行查询，当前每份文档的关键词检索和向量检索也串行。使用向量检索时 query embedding 复用，避免每个文档重复计算 embedding。

## 4. 当前哪些工作并行，哪些串行

| 阶段 | 当前关系 | 可见的主要成本 |
|---|---|---|
| 文件哈希 → 解析/切分 | 串行 | 文件读取、格式解析、CPU/内存 |
| Metadata 分析 与摘要生成 | 两个任务并行；共享3线程池 | 两个供应商请求竞争；各自窗口内仍串行 |
| Metadata 多窗口 | 串行 | 每窗口一次模型请求，格式错误时最多两次尝试 |
| 摘要多窗口及合成 | 串行 | 每窗口一次模型请求；多窗口再加一次合成请求 |
| 等待 Metadata/摘要 → DB PROCESSING | 串行屏障 | 慢的分析任务决定下一阶段何时开始 |
| 每个 Chunk 的 Embedding | 最多3个并发任务；每 Chunk 一次 HTTP 请求 | 请求总数随 Chunk 数增长；网络 RTT 与限流 |
| 等待所有 Embedding → ES Bulk | 串行屏障 | 任一慢请求拖住整批写入 |
| Profile 摘要/Metadata 候选查询 | 多个条件查询串行 | ES RTT 累加，原问题与改写不同会增加查询 |
| 候选文档相关性判断 | 一次批量模型请求 | Prompt 含多个摘要和 Metadata；模型延迟 |
| Query Embedding → Chunk 搜索 | Query embedding 一次；每文档检索串行 | 每文档关键词 ES + 向量 ES，两次同步请求 |
| Chunk 证据评估 | 单次模型请求；扩展时再一轮 | 候选数量和上下文长度影响模型时延/输出规模 |
| 路由 → 历史筛选 → 文档候选复核 → 证据评估 → 可选最终门禁 | 串行 | 多次 LLM RTT 累加，回答首 Token 延迟高 |
| 最终回答 | 流式 | 只有前置准备完成后才开始 Token 输出 |

## 5. 目前能从代码确认的潜在缺陷/评审问题

以下是静态代码确认的结构，不表示每一点都是本次慢请求的实际根因：

1. **上传 HTTP 请求覆盖整条流水线。** 用户等待解析、两个分析任务、所有 Chunk Embedding、ES Bulk 和数据库完成，模型环节会直接占满上传请求时长。当前 `/index` 不是“快速接收后异步处理”的任务 API。
2. **Embedding 是每 Chunk 单次请求，不是批量请求。** 3 线程只能把延迟并发摊开；N 个 Chunk 仍有 N 个外部请求，且所有请求完成前不会开始 ES Bulk。
3. **Chunk Embedding 对模型配置重复解析。** resolver 每次会读取用途 assignment/connection 并解密 key；入库阶段有预检查，每个 Chunk 请求又解析。需要 profile 证明此开销大小后再决定缓存模型解析结果。
4. **同一检索问题的各文档 Chunk 查询串行。** 每文档两次 ES 调用（lexical、vector）按顺序执行。文档候选越多，ES RTT 近似累加；若并发化，需要有界线程池、取消处理及稳定 RRF 合并。
5. **对话流程串行调用多个模型。** 路由、历史筛选、候选复核、证据评估、可能的最终证据判断、回答可能逐次消耗网络/推理时间。历史筛选尤其是在路由已读取历史后再来一次模型调用。
6. **Summary 候选目前为全文 Match，不是向量召回。** 对语义表达差异大的问题，可能漏候选；扩大候选或备用原问题会增加同步 ES 查询。是否需要语义索引需基于真实召回集评估。
7. **候选相关性模型与 Metadata 精确候选路径成本不同。** 普通摘要候选会调用模型批量筛选；精确 Metadata Filter 命中可跳过。应监控每类请求的候选数及筛选耗时，避免只按单次模型耗时推断。
8. **会话准备阶段才产生回答正文。** SSE 有状态进度，但首次 Token 要等完整路由、检索和证据评估完成；UI 会看到“正在处理”，却不会看到部分回答。前置步骤任何一个耗时/异常都会表现为首 Token 慢或流报错。
9. **SSE 使用公共 ForkJoinPool。** 在并发请求较多时，阻塞式模型/ES HTTP 调用可能占用公共池工作线程。现有代码未为聊天任务显式配置隔离线程池；需通过并发负载测试确认是否造成排队。
10. **`PROCESSING` 状态创建偏晚。** 当前先等 Metadata 和摘要，再写数据库处理记录；分析期间用户可能看不到可查询的处理中记录。日志有 ingestionId，但持久化状态尚未建立。
11. **调试日志存在内容量和隐私风险。** 当前部分日志/进度轨迹会写出完整摘要、Chunk preview、查询词项、候选 Metadata 描述或模型筛选理由（例如 `DocumentIndexingService` 的摘要落库日志、`ElasticsearchChunkSearch` 的摘要命中日志、ChatService 进度中的候选预览）。这些日志便于调试，但会增大日志 I/O，也可能记录简历/合同等敏感内容；建议完成缺陷定位后改为按需开关、长度限制或仅记 ID/计数。

## 6. 性能观测：当前已有与仍缺少

**已有较有用的耗时点：** 上传解析/切分、Metadata 与摘要各自任务/窗口调用、两任务墙钟、每个 Chunk Embedding、Embedding 总请求、ES Bulk、路由/历史筛选/文档筛选/证据评估/回答完成等均有不同程度的耗时日志。对外部模型使用应用可见的 HTTP 往返时间，不等于纯模型推理时间。

**应按同一个 requestId / analysisId 汇总而非只看总耗时：**

- Upload：文件 hash、parse、chunk、锁等待、Metadata/摘要各窗口、DB begin、embedding 队列等待和 HTTP RTT、ES Bulk、DB complete。
- Chat：模型解析、Redis history、route RTT、history judge RTT、每条候选查询、候选复核 RTT、query embedding RTT、每个文档每路 ES RTT、assessSources RTT、扩展轮次、final evidence policy RTT、首 Token、完整 answer RTT。
- 报 P50/P95 和并发度；以冷连接/热连接、短/长文档、1/3/10/多份候选文档分层。
- 模型供应商不返回 token 用量时标记缺失，不从正文字符数假装为真实 token 数。

## 7. 建议 GPT 优先评审的优化顺序

建议先给出方案和风险，不要直接重构整个链路：

1. **先建立按阶段的基准。** 选固定上传文档和聊天问题，记录端到端、外部调用次数、每次 RTT、chunk/candidate 数、首 Token、P50/P95。先确认瓶颈是在上传分析、逐 Chunk embedding、串行 ES，还是模型路由链。
2. **评估 Embedding 批处理。** 先查当前供应商/适配器对多输入的实际支持及返回顺序/维度，再考虑一个批请求处理一组 Chunk；保留有限批大小和失败重试边界。不要假定当前 Cloudflare 模型接口天然支持某种批格式。
3. **评估异步上传任务 API。** 上传快速返回 ingestion/job 状态，后台执行分析和索引，前端轮询或 SSE 订阅进度。需设计失败重试、幂等、取消、并发限制和旧版本仍可用；这是 API/前端交互变化，不应作为隐蔽内部改动。
4. **减少聊天串行模型轮数。** 评估把“路由 + 历史指代/相关历史筛选”合为一个结构化调用；只对需要文档候选的请求做候选模型复核；证据评估和身份核实已设计成同一次调用。任何合并需保留证据边界和可诊断字段。
5. **并行查询候选文档。** 共享 query embedding 后，对不同 documentId 的 ES lexical/vector 查询做有界并行；或评估一条 ES 查询覆盖多个文档并按文档分组。保持 tenant/access/documentVersion 过滤、每文档配额和稳定 RRF 顺序，避免高分文档把其他候选全部挤出。
6. **复用解析完成的模型配置。** 对单次上传缓存已解析的 embedding model（仅请求范围内），减少每个 Chunk 重复从数据库读取和解密；需确认密钥轮换/配置更新语义不受影响。
7. **隔离阻塞 I/O 执行器。** 对上传和聊天分别设置有界池与队列拒绝策略，避免公共 ForkJoinPool 被阻塞式出站调用占满。并发、队列长度和超时应由压测结果确定。
8. **处理内容日志。** 在调试阶段可通过受控开关采集少量内容；默认生产日志应不写原文、摘要、Metadata 值和模型响应正文。内容采样应设置权限、时限和自动关闭。

## 8. 本地 GPT 评审时建议带上的问题

请 GPT 基于本文对应代码审查并回答：

1. 上传慢的最大可证实成本是什么？从 per-chunk embedding 改批处理，还是改异步任务 API，哪项收益更高、风险更低？
2. Metadata、摘要、Embedding 是否共享同一执行器/供应商连接并造成竞争？怎样设置池大小、批大小和限流，避免过载？
3. 对话链里路由、历史筛选、文档筛选、证据评估、最终证据门禁有哪些能合并或跳过？如何避免准确率回退和“没有搜索到却自由编造”？
4. 多文档 Chunk 搜索并发化的最小安全方案是什么？如何保留文档版本、权限过滤、每文档召回配额和 RRF 稳定性？
5. 目前线程池、SSE timeout、HTTP timeout、任务取消和用户断开连接的关系是否正确？
6. 需要补哪些 P50/P95 指标和测试才能证明优化有效？请区分代码已证实问题、压测后才知道的问题和猜测。
7. 对每项建议给出最小修改边界、API/前端兼容影响、失败回滚策略，不建议引入新架构或依赖。

## 9. 相关代码入口索引

- 上传入口：`src/main/java/com/example/raglab/api/DocumentIndexController.java`、`DocumentProcessingController.java`
- 解析与 Chunk：`application/DocumentIndexingService.java`、`DocumentProcessingService.java`、`DocumentChunker.java`、`StableTextChunker.java`、`infrastructure/document/DocumentParserRouter.java`
- 文档 Metadata/摘要：`application/DocumentMetadataExtractor.java`、`DocumentSummaryGenerator.java`
- 向量与 ES：`application/EmbeddingService.java`、`ChunkSearchService.java`、`infrastructure/elasticsearch/ElasticsearchChunkStore.java`、`ElasticsearchChunkSearch.java`
- 对话入口与 SSE：`api/ChatController.java`、`application/ChatService.java`
- 模型调用：`application/ChatCompletionClient.java`、`ModelSelectionResolver.java`
- 历史与追踪：`application/ConversationHistoryService.java`、`ChatTraceService.java`
- 主要配置：`src/main/resources/application.yml`（历史轮数/TTL、候选数、扩展检索、摘要窗口与输出长度等）

