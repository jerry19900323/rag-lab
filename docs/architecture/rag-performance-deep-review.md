# 企业 RAG 全链路性能深度审查与优化规划

审查日期：2026-11-22  
审查方式：仓库静态调用链审查、现有单元/集成测试；未调用真实模型，未连接生产 MySQL、Redis、Elasticsearch，也未执行负载压测。  
范围：上传、解析、索引、检索、对话、SSE、状态、日志、并发和资源使用。除恢复测试基线所需的三处小修复外，没有调整生产业务流程。

## 1. 结论摘要

### 已由代码确认

1. `POST /api/documents/index` 是同步处理：HTTP 请求一直等待解析、Metadata、摘要、逐 Chunk Embedding、ES 写入及 MySQL 状态完成。
2. 上传先用 `MultipartFile.getBytes()` 算哈希，之后解析器再次读取同一文件。DOCX/XLSX/PPTX 使用流入口，PDF/TXT 使用 `getBytes()`；上传限制为 5 MB。
3. `DocumentProcessingService.withSourceReferences` 为每个 Chunk 遍历所有 SourceSegment，静态复杂度约为 Chunk 数 × Segment 数。
4. Metadata 与摘要并行，但各自的窗口模型调用是顺序执行。两项完成后才创建 MySQL PROCESSING 记录；Embedding 又等待两项完成。
5. Embedding 是逐 Chunk HTTP 请求。`DocumentIndexingService` 的固定 3 线程池同时承载 Metadata、摘要和 Embedding，且 `Executors.newFixedThreadPool` 使用无界任务队列。每个 `embed()` 会重新解析模型绑定、连接信息并解密密钥。
6. ES Bulk 将整代 Chunk 和 Profile 一次性构造成请求，并设置 `refresh=wait_for`；成功后执行按 documentId 清理旧代，失败时尝试清理新代。大文档时单个 Bulk 请求和内存峰值随 Chunk 数增长。
7. 多文档 Chunk 检索串行执行；每份文档的关键词 ES 查询与向量 ES 查询也串行。查询向量在单次检索 Session 的多个文档间复用；进入扩展检索会新建 Session 并重新计算向量。
8. 对话有可确认的串行模型链：路由、非空历史的相关性筛选、候选文档筛选、原文证据评估、条件触发的扩展与再次评估、条件触发的最终证据需求判断、答案生成。路由和历史筛选都接收近期历史，存在重复输入与重复判断的结构，但是否可合并必须以标注准确率集验证。
9. Redis 的 recent 和 total-turn 读取是两个顺序调用；写入对话时包含多个顺序 Redis 操作。Trace 保存也执行 Redis push、trim、expire。
10. SSE 超时为 120 秒；控制器通过未指定 Executor 的 `CompletableFuture.runAsync` 使用公共 ForkJoinPool 执行阻塞式对话流程。当前没有将客户端断开明确传播为模型/检索任务取消的通道。
11. 当前日志能看到多个阶段耗时，但没有可据此计算 P50/P95 的指标体系或稳定压测数据。现有进度 Trace 和日志亦包含摘要、Metadata、Chunk 预览和候选原因等内容，需要按部署环境的隐私策略治理。

### 需要实测，不能从代码推出实际瓶颈排序

- 外部模型推理/排队、TLS 建连、供应商并发限制和真实 token 负载占总耗时的比例。
- ES 查询、Bulk、refresh 与 delete-by-query 的集群耗时，以及并行化后的尾延迟。
- MySQL/Hikari、Redis/Lettuce、ES 客户端连接池是否饱和或排队。
- JVM 峰值堆、GC、PDF/Office 解析峰值内存和高并发上传的 OOM 风险。
- 公共 ForkJoinPool 在当前流量下是否饥饿；Embedding 与 Metadata/摘要共池是否已造成排队。
- SSE 断开后后台请求继续运行的实际资源成本，以及反向代理是否有额外超时。
- 所有建议的真实延迟收益和错误率影响。没有真实基准前不承诺百分比。

### 本轮修复的测试基线问题

- `application.yml` 的 `AUTH_SESSION_TTL` 默认值含非法尾字符，导致配置绑定/上下文启动错误；已恢复为合法 `8h`。
- 上传服务的 INFO 日志输出了完整摘要，隐私日志断言据此失败；改为记录摘要字符数，不改变持久化摘要。
- ES 测试断言 `bool.should` 子句的构建顺序，但查询语义为 OR 且 `minimumShouldMatch=1`；改为无序集合断言，没有改 DSL 或检索语义。
- 按仓库现有测试运行方式，全量 282 项测试现已通过（0 failures / 0 errors / 0 skipped）。命令及限制见第 5 节。

## 2. 真实调用链

### 2.1 上传与入库

```text
POST /api/documents/index（同步）
  → DocumentIndexController.index
  → DocumentIndexingService.index
      → MultipartFile.getBytes() 计算 SHA-256
      → DocumentProcessingService.preview(file)
          → DocumentParserRouter 按扩展名选择解析器
          → Parser 生成完整 ParsedDocument(content, sourceSegments)
          → StableTextChunker 生成 Chunk
          → 每个 Chunk 扫描 sourceSegments 并附来源引用
      → resolve documentId / Redis document lock
      → DocumentIndexingService.indexWhileLocked
          → 同一 3 线程池并发：DocumentMetadataExtractor.extract
          → 同一 3 线程池并发：DocumentSummaryGenerator.generate
          → 等待 Metadata 与 Summary 都完成
          → JdbcDocumentMetadataStore.begin（此时才写 PROCESSING）
          → 逐 Chunk 提交 embedding future（每 Chunk 一次模型解析及 HTTP 请求）
          → 等所有向量完成
          → 构造整代 Chunk + Profile 列表
          → ElasticsearchChunkStore.replaceDocumentChunks（Bulk + wait_for refresh）
          → delete-by-query 清理同 documentId 旧代
          → JdbcDocumentMetadataStore.complete
      → 返回 201
```

代码依据：`DocumentIndexController.java:33-58`、`DocumentIndexingService.java:140-205,208-310,311-410`、`DocumentProcessingService.java:20-60`、`DocumentParserRouter.java:21-32`。

### 2.2 对话与检索

```text
POST /api/chat/ask 或 /ask/stream
  → ChatService.prepare
      → 回答模型用途解析（必要时回退）
      → Redis recent + totalTurns
      → 路由模型：历史指代解析、独立问题、初步路由和检索策略
      → 若历史非空：再次调用 assessHistory 筛选补充历史
      → Profile 摘要检索（改写 query；若改写不同，再查原问题）
      → Metadata 精确过滤/原问题词项独立召回（有条件时）
      → 合并候选；无候选时可能做摘要/Metadata 扩展
      → assessDocuments（除既有精确 Metadata 分支外）
      → Chunk Search Session：一次 Query Embedding
      → 逐 Profile 串行：关键词 ES 查询 → 向量 ES 查询 → RRF
      → assessSources；多文档身份问题时在同一评估中要求身份字段
      → 证据不足时最多按配置做有界扩展，再检索及评估
      → 条件触发 requiresDocumentEvidence
      → 选证据、组装上下文
  → ChatCompletionClient.streamAnswer/completeAnswer
  → Redis 保存对话、Trace 保存
  → SSE token/done 或 error
```

代码依据：`ChatService.java:164-224`、`:250-398`、`:399-625`、`:784-800`；`ChunkSearchService.java:42-104`；`ElasticsearchChunkSearch.java:38-140`；`ChatController.java:92-149`。

关键语义保持：摘要/Profile/Metadata 负责定位，最终文档事实仍由原文 Chunk 和证据判断支撑。本轮未改此规则。

## 3. 全链路问题与优化清单

以下条目按端到端延迟潜力、并发稳定性、资源收益和风险综合排序。所有具体优化都须通过基准与回归后再逐项实施。除明确标记“无语义影响”的机械优化外，不应直接并行化模型决策或减少调用。

| # | 问题 / 模块 / 代码位置 | 当前逻辑与确认程度 | 影响机制及建议 | 兼容性、风险、验证与回滚 |
|---|---|---|---|---|
| 1 | 每 Chunk 重复 Embedding 配置解析；`EmbeddingService.java:31-45`、`ModelSelectionResolver.java:19-36`、`DocumentIndexingService.java:311-337` | **代码已确认。** `configured()`、`modelKey()` 与每个 `embed()` 分别调用 resolver；resolver 分别查 assignment、connection 并解密密钥。 | 在单次 ingestion 中解析一次不可变配置对象，再由当前 Chunk 调用复用；每个新请求仍重新解析，避免跨请求缓存密钥。 | 不改变模型选择和向量输入，预期低风险。对比 1/7/20/100 Chunk 的 resolver/SQL 调用数、耗时和向量完全一致；回滚到逐次 resolver。 |
| 2 | Embedding 每 Chunk 一次 HTTP；`EmbeddingService.java:49-106`、`DocumentIndexingService.java:323-376` | **代码已确认**请求 body 的 `input` 是单个文本值，未见批量适配器。供应商批量协议能力尚未在当前适配器证实。 | 先测单条请求成本、连接复用和供应商能力；只有确认接口、响应顺序/数量/维度契约后，才设计可关闭的批量模式。不能臆造 API。 | 批量改变请求形态，存在映射/部分失败风险，先不实施。使用真实脱敏供应商契约和 Mock 映射测试；保留逐条模式作为开关回滚。 |
| 3 | 多文档 Chunk 检索串行；`ChatService.searchSelectedDocuments` (`ChatService.java:784-800`) | **代码已确认。** 对每个 Profile 顺序调用 AnswerSearchSession。 | 可在有界、专用执行器中并行不同 documentId 检索，收集时按原 Profile 次序合并，避免线程完成顺序改变结果。 | ES 查询语义不变但超时/负载与同分排序需验证；同一查询的 3 文档上限由 selection limit 配置。对比逐请求完整 Chunk ID 与排序一致；关闭并行回滚。 |
| 4 | 单文档关键词/向量 ES 查询串行；`ChunkSearchService.mergeForAnswer:87-104` | **代码已确认。** 先 `search()`，再 `searchByVector()`。 | 两查询无数据依赖（向量已预先生成），可并行，或评估 ES msearch 减少往返。优先不改变 DSL 和 RRF 输入。 | 检索结果必须逐条一致；验证故障传播及超时。若并行给 ES 加压或结果顺序变化，回到串行。 |
| 5 | SSE 使用公共 ForkJoinPool；`ChatController.java:116` | **代码已确认。** `CompletableFuture.runAsync` 未传 executor，而流程包含阻塞模型、Redis、ES I/O。 | 评估独立有界 SSE 请求执行器，明确队列容量、拒绝时显式返回错误、运行指标和取消策略。 | 不改变 SSE 协议，但排队策略影响高峰可用性。做并发饱和与拒绝测试，防静默丢任务；可回滚为当前执行方式。 |
| 6 | Ingestion 共用固定池且无界队列；`DocumentIndexingService.java:26-29,226-264,323-376` | **代码已确认。** 3 线程池服务 Metadata、摘要和全部 Chunk Embedding future；`newFixedThreadPool` 使用无界队列。 | 先采集队列长度、活跃数、排队等待、拒绝数；再按供应商与 CPU/ES 资源隔离或换有界池，拒绝显式失败并维护旧代保护。 | 线程数不能盲目上调；错误配置可能让上传排队或失败。以突发多文档压测确定容量；feature flag/配置可恢复原池。 |
| 7 | Chunk 创建大量等待任务；`DocumentIndexingService.java:323-385` | **代码已确认。** 所有 Chunk future 立即提交，列表保留至 join；池虽只有 3 活跃线程，队列无界。 | 有界分批提交或背压窗口，控制 future 与向量驻留数。必须保证同一 index 对应同一 Chunk、全代成功才切换。 | 功能语义可保持，执行节奏变化；测试 100 Chunk 映射、部分失败清理和旧代保护，按配置关闭。 |
| 8 | 解析全文及文件副本；`DocumentIndexingService.java:542-546`、`TextDocumentParser.java:26-37`、`PdfDocumentParser.java:24-27`、Office Parser | **代码已确认存在重复读取。** 哈希 `getBytes()` 后 preview 再解析；5MB 文件上限降低单文件风险。PDF/TXT再次 getBytes；DOCX/XLSX/PPTX读取流。 | 评估在一次请求内先读取字节后复用或流式哈希+解析；但 MultipartFile 可能是磁盘/内存实现，需实际测堆和磁盘 I/O。 | 保持哈希字节与解析一致，避免重复复制。验证大文件、异常关闭和哈希一致；风险中等，回滚旧双读。 |
| 9 | SourceSegment 映射 O(Chunk×Segment)；`DocumentProcessingService.java:43-57` | **代码已确认。** 每个 Chunk 对全文 Segment 执行 filter。 | 对按原文位置排序的 Segment 与 Chunk 做双指针扫描，输出来源必须与现有完全一致；或先测后再决定是否优化。 | 算法改动对页码/章节引用敏感。所有格式生成金标准对照，边界重叠测试；保留旧映射函数可快速回滚。 |
| 10 | Profile 摘要与 Metadata 搜索有重复往返；`ChatService.java:293-316,323-350` | **代码已确认调用结构。** 改写问题与原问题不同会分别查 Profile；摘要、路由 Metadata filter、Metadata terms 为独立请求；无候选时扩展也再查。 | 统计各分支命中增量与 ES latency；在不改 OR/过滤语义的前提下评估 msearch 合并请求。保留所有召回路径和权限约束。 | 结果合并/截断顺序可能影响召回，必须逐项对照 Profile ID+排名；不同查询不能被错误合并。失败时逐请求回滚。 |
| 11 | 每 Profile 关键词+向量各一 ES 往返；同 #4，另涉及 ES msearch | **代码已确认。** 每 Profile 的两路结果后 RRF；一个查询 embedding 已跨 Profile 复用。 | msearch可减少 HTTP往返，不等同并行线程；需用当前 Elasticsearch Java Client 版本验证协议和每子请求错误处理。 | 保持 DSL、每路 size、过滤条件和 RRF 数学；逐请求命中/排序比对；禁用 msearch回滚。 |
| 12 | 扩展检索重新计算 Query Embedding；`ChatService.java:523-524`、`searchSelectedDocuments` | **代码已确认。** 每次调用 `searchSelectedDocuments` 新建 Session；扩展检索针对相同 `evidenceQuery` 时会再次 embed。 | 把请求内 query vector/session 在同一轮扩展中复用，前提是 query、embedding model key、权限条件一致。 | 不跨请求缓存；仅减少重复向量调用，不跳过检索。断言扩展前后 embedding输入和模型 key 一致时只生成一次；否则保留重算。 |
| 13 | 初始 Profile 候选多条路径串行；`ChatService.java:293-316` | **代码已确认**顺序执行摘要和 Metadata 召回。 | 可评估不同独立 ES 请求并行，之后按固定优先级/稳定顺序合并去重。先度量各路实际命中与成本。 | 候选集合最终受 limit 约束，完成顺序不得影响截断。并行可能放大 ES 并发；通过固定候选 ID 集合回归，必要时关闭。 |
| 14 | Metadata/摘要窗口顺序模型调用；`DocumentMetadataExtractor.java:78-97`、`DocumentSummaryGenerator.java:94-139` | **代码已确认。** Metadata 遍历窗口串行；摘要窗口逐个调用，多个窗口后再 synthesis。 | 先核对供应商速率与合并语义。窗口有独立文本但最终合并对次序敏感；只能做有界并发后按 index 排序归并，并比较准确率/完整率。 | 可能改变模型随机性、限流与摘要覆盖，不在本轮直接并行。需固定文档集测试 metadata字段、摘要事实归属、JSON率和 P95；失败回退串行。 |
| 15 | Embedding 等待 Summary 完成；`DocumentIndexingService.java:265-270,311-337` | **代码已确认依赖关系。** retrievalText 使用 Metadata title/subjects及章节 prefix；不使用生成的 document summary。当前 await Metadata与Summary 后才开始 Embedding。 | 可评估 metadataFuture 完成后开启 Embedding，与 Summary synthesis尾段重叠；具体窗口级实现需要隔离池和供应商限流测量。 | 不可在 Metadata 前启动，不可改变 retrievalText。使用相同 metadata结果对比 retrievalText/向量输入；如总 P95 或错误率升高，恢复串行等待。 |
| 16 | PROCESSING状态创建较晚；`DocumentIndexingService.java:265-307`、`JdbcDocumentMetadataStore.java:23-47` | **代码已确认。** Metadata与Summary结束后才 `begin`。 | 上传慢时外部查询状态看不到长时间分析阶段；可将状态提前需改变事务时序/数据契约，当前仅建议设计，不直接改表。 | 涉及 MySQL状态与旧代次语义，不能把新代 PROCESSING 误当当前失效代；需要先做版本/状态模型方案与迁移评审。回滚需数据库兼容方案。 |
| 17 | 文件锁在解析后才取得；`DocumentIndexingService.java:141-205` | **代码已确认。** hash、parse/chunk在 `index()` 完成，之后 `indexProcessed()` acquire锁。重复 documentId 并发上传仍可先做重复解析。 | 评估提前锁定能否不改变documentId生成与冲突语义；或在锁内先做 content hash 去重。 | 锁持有时间会增加；Redis锁TTL 5m且无续租。必须测锁等待、失败释放和旧代保护；不得引入失效锁覆盖并发任务。 |
| 18 | Redis历史读取/写入往返；`ChatService.java:180-185`、`ConversationHistoryService.java:38-67,106-111` | **代码已确认。** recent range 与 totalTurns 分开读取；totalTurns通常先 archive size；append含size/range/push/trim/expire多操作。 | 采集Redis命令数与耗时；仅在保持archive兼容及TTL语义前提下评估pipeline/原子脚本/同一请求复用总数。 | pipeline会改变失败原子性，暂不直接实施。用Redis集成测试验证归档迁移、TTL与分页，再对比往返数。 |
| 19 | 对话历史重复进入模型；`ChatCompletionClient.route` (`ChatCompletionClient.java:50-88`) 与 `ChatService.java:205-214` | **结构已确认，效益/准确性待评估。** route收到全部近期 turn；随后 `assessHistory` 再传相同 history。 | 建立含指代、主题切换、闲聊混入的标注集；评估是否能在一次结构化输出里提供补充历史选择，不能直接删掉筛选调用。 | 可能丢失必要历史，准确率风险高。只作评估方案；没有等价准确率证据不合并。 |
| 20 | 模型配置/解密重复访问；`ModelSelectionResolver.java:19-36`、多个模型任务 | **Embedding路径已确认重复；其他对话任务的配置解析次数由具体调用点决定。** 各次 `resolve`会重复读 assignment/connection并解密。 | 增加 request-local 已解析模型对象复用，不做跨请求缓存；在配置变更即刻生效要求下，每个请求开始仍读取最新设置。 | API/模型绑定语义保持；统计SQL查询和解密耗时。测试配置更新后新请求取新值，回滚删除局部复用。 |
| 21 | 候选文档模型过滤可能损失召回；`ChatService.java:382-397` | **存在模型门槛，错误率尚未证实。** accepted候选进入后续检索，summary候选通常要模型判断。 | 用标注集衡量候选召回率/误拒率，分别按摘要、Metadata通道分析；不可仅为省延迟删掉调用。 | 可能改变 RAG准确率，禁止直接跳过。以高召回为门槛并审查漏召回例；保留当前路径回滚。 |
| 22 | 多阶段判断职责重叠；`ChatService.java:195,211,386,436,604` | **调用结构确认；是否重复语义不能仅凭代码定论。** routing、history、documents、sources、policy、answer逐级执行。 | 构建带人工标注集，记录各调用的增量信息、准确率和耗时；先分析，不删除/合并模型调用。 | 属高业务风险优化。仅在对照测试证明无准确率下降并有复核方案后另行确认。 |
| 23 | 路由与候选/证据模型串行导致首正文延迟；`ChatService.prepare`全流程在答案前 | **结构已确认；实际各阶段占比未知。** 回答流要等 prepare完成后才能调用 streamAnswer。 | Trace记录开始/完成/排队/外呼耗时和首 token；用真实并发压力定位最长阶段。不得为了提前输出正文绕过证据判断。 | 不改调用语义前先加指标；测试验证正文前证据阶段完成。回滚观测只需关闭指标/日志。 |
| 24 | 120s SSE期限及请求未显式取消；`ChatController.java:92-149` | **代码已确认120s和terminal标志；取消传播缺失。** terminal阻止后续发送，但ChatService没有接收取消token。 | 接入取消信号需检查 RestClient阻塞请求可取消能力，添加断开/超时的任务清理指标。 | 不能中断未支持取消的HTTP；改动有资源语义影响。先验证容器/代理连接行为，限流/取消回归后再实施。 |
| 25 | HTTP客户端分散且可观测配置有限；`ChatCompletionClient.java:30-43`、`EmbeddingService.java:25-30`、`ModelCatalogClient.java:21-28` | **代码已确认。** Chat/Embedding各自 `RestClient` 和 JDK factory；前两者5m/30s read timeout，Model Catalog 连接5s、read10s。未发现统一配置的证据。 | 分别测冷/热连接、DNS/TLS、HTTP连接复用、调用池排队；确认后再评估统一连接池或 timeout config化。 | 改客户端会影响所有供应商及错误策略，先测试兼容性；按任务保留旧client配置回滚。连接池具体默认值尚需运行时确认。 |
| 26 | ES Bulk整代构建和 wait_for refresh；`ElasticsearchChunkStore.java:43-55,128-136` | **代码已确认。** 列表内存包含所有Chunk向量；单次Bulk，成功后delete旧代；请求 refresh=wait_for。 | 观测Bulk body bytes、ES took、refresh wait、delete-by-query耗时和堆峰值；考虑可配置批写只有在代次原子可见语义维持时。 | 分批bulk可能让新代部分可见，不可直接做。维持失败新代清理与旧代保护的集成测试。 |
| 27 | ES旧代清理与MySQL切换的原子边界；`ElasticsearchChunkStore.java:43-55,140-150`、`JdbcDocumentMetadataStore.java:50-72` | **代码已确认两个存储跨系统步骤，不是同一事务。** ES写+删除后再MySQL complete。 | 需要故障注入审计每个窗口，核查“ES已切换、MySQL未完成”时检索过滤依赖；目前不改状态/索引。 | 可能属于一致性风险而非纯性能问题，建议做恢复测试；任何代次改动都可能影响版本隔离。回滚遵照现有别名/ingestion逻辑。 |
| 28 | 完整文本、Chunk、窗口、向量与Bulk结果同时驻留；上传/摘要/Embedding | **由当前对象生命周期静态确认持有多个列表/字符串；峰值需压测。** 文件5MB限制，但解压后的Office/PDF文本可能显著膨胀。 | 测小/中/大文件的堆峰、GC、解压比和100 Chunk并发；评估Parser流式或分阶段处理，不先改解析语义。 | Office压缩包膨胀风险需专门样本。性能与抽取结果完整性必须同时验收；回滚到当前一次性处理。 |
| 29 | 日志和用户Trace中存在内容字段；`ElasticsearchChunkSearch.java:46-68,102-119`、`ChatService.java:356-367,421-426`、`ChatTraceService.java:27-32` | **代码已确认**ES日志输出 summary/metadataDescription；候选Trace含Summary/Metadata/Chunk preview；Trace保存最近100条并设置TTL。当前还可能输出敏感字段和增大日志/Redis流量。 | 生产默认只记录长度、ID、分数、字段计数和原因码；受控调试通过临时开关/采样，Trace字段协议需兼容时单独评估。 | 生产日志治理不改检索，但用户可见Trace若去字段会有兼容风险；保持现有API并新增可选字段或只调整后端日志。以哨兵字符串测试日志与Redis trace泄漏。 |
| 30 | 解析容器与内存上限；`application.yml:32-35`，各格式 Parser | **代码确认上传限制5MB，未看到基于解析后字符数、PDF页数/Office条目数量的明确限制。** 不等于已发生OOM。 | 通过恶意压缩比、超多页/行文档测试解析堆和CPU；配置有效上限需作为兼容决定，不可直接加限制。 | 新限额可能拒绝现有合法文件，需产品确认；当前5MB上传限制可回滚环境配置。 |
| 31 | Chunk切分重复边界扫描；`StableTextChunker.java:17-63` | **代码确认每片段向前查自然边界，字符串 substring产生新内容。** 极高 overlap 可产生大量片段，但当前要求参数校验拒绝 overlap>=size；合法高overlap性能需测。 | profile不同文本结构和overlap，观察chunk数量与字符重复率；算法优化必须维持UTF-16 offsets、正文覆盖与边界偏好。 | 可能改分片和召回语义，当前只测不改；回归以完整Chunk偏移集合比对。 |
| 32 | 生成日志与异常栈体积；各层 `logger.error(..., exception)` | **部分路径明确打印完整异常栈**，外部异常文本可能含请求详情；影响大小/隐私须按client异常结构核查。 | 指标统计异常类型和供应商状态；生产避免异常消息包含请求正文/响应体。保留stack trace在受控DEBUG或按错误码采样。 | 排障能力要保留；用包含正文的mock异常断言生产日志不泄露。 |
| 33 | MySQL/Hikari、Redis、ES连接池能力未知 | `application.yml`配置DB URL/Redis 3s timeout/ES URI，但未见本项目显式Hikari pool size、Lettuce pool、ES连接池指标配置。**连接池是否瓶颈待运行时观测**。 | 盘点Spring Boot自动配置和真实运行时池参数；采集active/idle/pending、等待、超时，之后按负载调优。 | 不能只靠YAML猜默认值；先读取部署实例和压测数据。任何调大连接数需匹配DB/ES服务端能力。 |
| 34 | 缺少统一性能分位与请求计数 | 当前以日志 `elapsedMs` 作为局部观测，未确认项目接入导出直方图或基准框架。 | 建立低基数指标（usage/provider/stage），requestId/documentId不作指标标签；trace继续关联请求；先落地本地可重复测量方案。 | 观测本身无业务语义影响；压测验证开销。关闭新指标可回滚。 |

## 4. 上传、检索阶段的请求与等待估算

### 上传

| 环节 | 当前可确认的工作/外部调用 | 主要等待与资源 | 统计方式 |
|---|---|---|---|
| 上传与哈希 | Multipart接收后 `getBytes()` SHA-256 | 文件缓冲/字节数组；同步占用Servlet请求线程 | 控制器到返回总耗时；哈希独立计时已存在 |
| 解析、切分 | parser解析全文、创建SourceSegment、Chunk与来源映射 | 解析CPU、解压、全文和多个对象常驻 | parse+chunk现有聚合耗时；需加 parser 与来源映射分别计时 |
| Metadata | 每个窗口一次模型调用，窗口顺序；格式错误可最多2次尝试（常量MAX_METADATA_FORMAT_ATTEMPTS） | 外部请求、长prompt、失败窗口重试 | 现有任务/window日志；补真实HTTP尝试和供应商token usage统计 |
| 摘要 | 每窗口一次顺序调用；多窗口再一次合成调用 | 与Metadata并行，但共用ingestion pool和供应商资源 | 现有summary窗口、总耗时、模型调用数 |
| Embedding | 每Chunk一次HTTP；最多3个同时活跃（与上述任务共享池） | 请求数线性增长、每次配置resolve，future队列无界 | 现有每Chunk耗时；汇总请求数、排队和pool指标 |
| ES | 一次全代Bulk + 旧代delete-by-query；失败时新代cleanup | 大请求体、refresh wait、删除扫描 | 应分别量 bulk client total、ES took、refresh与delete耗时 |
| MySQL | begin两条SQL事务，complete两条SQL事务；失败时更新失败状态 | 连接池等待/事务时延 | SQL计数和连接池等待；当前未见项目级导出 |

实际模型调用总数近似：Metadata窗口数×（每窗口实际尝试数）+ 摘要窗口数+必要时摘要合成 + Chunk数Embedding请求。不能由字符/Chunk数推导token；需按供应商响应usage采集。

### 对话

| 阶段 | 当前结构/外部往返 | 首Token关系 |
|---|---|---|
| 模型选择、Redis历史 | 回答模型绑定和路由绑定读取；recent + totalTurns | 均在答案生成之前 |
| 路由与历史筛选 | route一次；有历史时assessHistory一次 | 串行，路由已读取历史，筛选再次输入同一近期历史 |
| 候选Profile | rewritten摘要；rewrite不同则原问题摘要；有条件时Metadata filter与terms；扩展时再搜 | 顺序发出，候选筛选模型也在后续Chunk前 |
| 文档候选判断 | 非精确Metadata bypass时一次批量assessDocuments | 所有被选文档完成后才能查Chunk |
| Query embedding | 每个AnswerSearchSession一次 | 前置于Chunk ES搜索；按Session复用多文档 |
| Chunk检索 | 每文档关键词+向量ES串行；文档间串行 | 之后才进入证据评估 |
| 原文评估 | assessSources一次；若有有界扩展可再调用 | 必须完成后才决定最终上下文/回答策略 |
| 最终来源门禁 | 特定分支额外requiresDocumentEvidence | 条件触发，仍在回答前 |
| 回答 | `streamAnswer` 首正文Token后续渐进输出 | 当前可视状态事件早于正文；首Token等待全部prepare步骤 |
| 保存与Trace | Redis写历史、Redis写Trace | 流结束前/后需结合ChatService具体顺序观察 |

建议每次Trace明确区分 `stage_started` 和 `stage_completed`，记录排队、HTTP总往返、解析/校验、Chunk数、模型调用数、首回答正文Token和done。首字节/首token仅在客户端支持时记录；无供应商指标时不把HTTP总耗时拆成供应商排队和推理时间。

## 5. 三个测试基线问题与验证

| 失败 | 证据与根因 | 本轮处理 | 验证 |
|---|---|---|---|
| AUTH_SESSION_TTL上下文错误 | `src/main/resources/application.yml` 默认写成带无效尾字符的时长，Spring无法把它绑定为Duration。不是TTL语义或测试mock问题。 | 默认值恢复为 `${AUTH_SESSION_TTL:8h}`。 | 全量Spring测试已通过。 |
| DocumentIndexingService隐私日志断言 | `DocumentIndexingService` 将完整 `summary` 作为INFO参数写日志；哨兵测试因此捕获到正文。 | 改成 `summaryCharacters` 数值日志，摘要仍写入原有profile/MySQL。 | 相关并发与日志测试通过；全量通过。 |
| ElasticsearchChunkSearch子句顺序 | `bool.should`为OR，且 `minimumShouldMatch("1")`；生成器顺序与预期顺序相反，但调用方不消费列表下标，ES查询集合语义不依赖should排列。 | 只把测试从顺序相等改为无序相等，不改查询DSL。 | 相关查询构造测试及全量通过。 |

命令：

```bash
mvn -q -DargLine=-javaagent:/Users/li/.m2/repository/net/bytebuddy/byte-buddy-agent/1.18.10/byte-buddy-agent-1.18.10.jar test
```

结果：**282 tests, 0 failures, 0 errors, 0 skipped；50 test suites。** 另执行 `git diff --check`，通过。首次尝试的 javaagent路径不匹配本机本地Maven仓库，后续使用上面实际存在的agent jar完成测试。Mockito self-attach通过显式 `-javaagent` 避免；这不是生产代码变更。

本轮未用ES/Redis/MySQL真实实例执行性能测试，没有模型联调，也没有前后性能数字。全量测试通过不代表真实吞吐量或延迟已改善。

## 6. 当前观测能力盘点与缺口

### 已有

- 上传：文件大小、hash、解析+切分、Metadata、Summary、Embedding单Chunk、bulk写、MySQL生命周期的若干阶段耗时和数量日志。
- 摘要：窗口数、输入字符数、窗口生成耗时、模型调用数、摘要字符数、总时长和覆盖状态。
- Metadata：窗口长度、源字符、字段候选/接受数量、合并与校验耗时。
- Embedding：模型标识、输入字符、配置解析耗时、HTTP round-trip、向量维数和失败类型。
- Chat：步骤Trace、候选数量、检索耗时、证据状态、扩展次数、回答阶段信息。
- SSE：120秒超时日志、最后步骤、error/done发送状态。
- 上传限制和部分超时：multipart 5MB、Redis 3秒、外网页面抓取连接5秒/请求15秒、ChatCompletion read timeout 5分钟、Embedding read timeout 30秒。

### 缺失或需在运行环境确认

- 全链路统一的可导出直方图、P50/P95/P99、QPS、错误率与首正文Token分布。
- JVM heap/GC、线程池队列/拒绝计数、执行器活跃数、连接池pending/active等与请求Trace的关联。
- 模型每次调用统一记录实际请求次数、重试次数、真实prompt/completion tokens、首字节/首token（供应商不给时标记缺失）。
- ES Bulk响应体大小、ES服务端 `took`、refresh wait、delete-by-query失败/冲突细节的分段指标。
- MySQL Hikari、Redis Lettuce、ES HTTP连接池运行值与等待时间；YAML未明确配置并不代表自动配置异常。
- 代理/LB/Servlet容器/前端的各层超时生效值及SSE写阻塞情况。
- 分析队列的队列长度、积压年龄、拒绝次数；当前executor是普通FixedThreadPool，未内建有界队列指标。
- 请求/对话/文档的日志与Trace内容字段治理；必须分别定义调试环境和生产环境策略。

## 7. 可重复性能基准方案

### 固定测试环境

记录 Git commit、JDK（当前本机JDK 21.0.11；`pom.xml`声明编译版本17）、JVM内存参数、CPU/OS、应用配置、ES/MySQL/Redis版本及资源、模型provider/model用途、网络位置、索引文档集hash、冷/热连接状态。测试期间不变更模型、chunk参数、检索limit、RRF或证据策略。

### 测试矩阵

| 类别 | 工作负载 | 负载方式 |
|---|---|---|
| 上传尺寸/切分 | 1、7、20、100 Chunk；短/中/大合法文件；TXT/DOCX/PDF/PPTX/XLSX/HTML | 先单请求冷/热各一轮，再逐渐增加并发；固定文档字节和hash |
| 上传并发 | 1、2、4、8并发上传；重复documentId和不同documentId分别测 | 逐档压测至错误或队列持续增长，停止条件固定 |
| 对话链路 | 普通聊天、单文档、多文档、metadata精确命中、证据不足/扩展、身份核实 | 0轮与10轮历史；固定对话/文档及标注答案 |
| SSE | 普通回答、文档回答、长预处理、客户端主动断开 | 测首状态、首正文、done/error、断开后资源剩余时间 |
| 故障 | 模型超时/429/5xx/JSON错，ES超时，Redis慢，Embedding TLS异常，新代写失败 | 通过stub或故障注入；检查旧代保护与显式失败 |
| 稳定性 | 连续混合上传/聊天，含不同用户和会话 | 至少多个稳定窗口；确认堆回落、GC、队列不持续上涨 |

### 采集指标

- 延迟：P50/P95/P99（P99仅当样本量充分）、每阶段排队/运行/外呼时间、首SSE状态、首正文Token、完整响应。
- 吞吐与错误：QPS、上传完成数/分钟、错误率、超时率、429率、重试量。
- 资源：JVM heap峰值/GC pause、CPU、线程池active/queue/rejected、连接池active/idle/pending。
- 依赖：模型调用数/用途/模型/真实token（缺失单独标明）、HTTP往返与连接信息（可观测才记录）、ES request数/took/Bulk bytes、MySQL SQL数与连接池等待、Redis command数与往返。
- 正确性：上传结果chunk索引映射一致、Metadata/摘要状态一致、每次检索Chunk ID/顺序/RRF分数一致；标注集统计Profile Recall@K、Chunk Recall@K、evidence acceptance precision/recall、identity decision准确率、答案事实支持率。

Mock基准只测CPU/调度/请求组装和调用次数，不能代表模型、ES或网络性能。生产数据只读快照脱敏并固定版本；对照每轮仅改变一个因素，按当前版本和候选优化版本成对执行，报告原始样本数及置信区间。

## 8. 分阶段实施路线图

| 阶段 | 内容 | 是否改业务/准确率 | 验收门槛 | 回滚 |
|---|---|---|---|---|
| 0 测试基线 | 修复非法TTL配置、摘要日志泄露、顺序脆弱断言 | 前两项仅修配置/日志；测试断言调整不改查询 | 282项全量通过 | 逐处回滚，但保留TTL修复和日志安全修复优先 |
| 1 性能观测 | 阶段start/end、分位指标、池/连接池状态、调用数及SSE首正文指标 | 不改变业务决策 | 与现有Trace关联且低基数，观测开销经压测 | 关闭新增指标/采样 |
| 2 Embedding复用与批量评估 | request-local模型配置复用；查清批量API后再做可关闭实现 | 配置复用无业务改变；批量需严格映射测试 | 向量和Chunk逐项一致、失败/限流可控 | 关闭批量，恢复单条 |
| 3 ES调度 | 先评估msearch，再评估多文档和词向量有界并行 | 不改DSL/RRF，但执行时序变 | 候选集合/排序严格一致，尾延迟不退化 | 开关退回串行 |
| 4 线程池隔离 | SSE与ingestion阻塞I/O有界隔离，队列和拒绝可见 | 协议不变，过载处理行为需评审 | 压测无饥饿/无静默丢任务/拒绝显式 | 保留旧执行器配置或开关 |
| 5 Summary/Metadata/Embedding依赖 | 仅评估Metadata完成后Embedding与Summary重叠；窗口级有界并行需准确性对照 | 有潜在模型竞争与输出顺序影响 | 字段、摘要、retrievalText、向量输入不变，P95/失败率改善 | 恢复原同步屏障 |
| 6 HTTP连接、超时和限流 | 核查有效连接池和供应商约束，按任务配置 | 失败语义必须保持 | 冷热连接、超时、取消、限流故障矩阵通过 | 保留现有client与超时 |
| 7 日志与内存 | 生产日志不输出全文/Metadata/摘要/Chunk；评估分批持有对象 | 后者可能改处理方式，需状态回归 | 哨兵不泄露；堆峰值下降且索引结果完全相同 | 调试级开关/恢复当前对象流 |
| 8 RAG准确率集 | 标注路由、历史、候选、chunk、身份、证据、无命中、答案评测集 | 只测，不删模型调用 | 每项调用增量职责和失败类型有证据 | 无生产变更 |
| 9 Profile召回/索引评估 | 评估Profile语义召回、候选limit和摘要遗漏 | 会改变召回结果，**只做离线设计** | 有召回收益、误召回成本和资源测量 | 不部署或回退索引版本 |
| 10 异步上传设计 | 在现有MySQL/执行机制上的独立任务API、幂等、恢复、旧代保护 | 会增加API/状态语义，**本轮只设计** | 单独产品与架构评审 | 不上线新入口 |

### 推荐执行顺序

优先阶段 1 建立性能基准与观测，再做阶段 2 的 request-local配置复用；随后做来源Segment双指针映射的等价性测试与本地性能比对。之后再根据真实瓶颈选择ES调度或线程池隔离。窗口并发、Profile语义召回、模型调用合并、PROCESSING状态前移和异步上传属于高风险或语义/结构变更，必须独立评估与确认。

## 9. 功能兼容与准确率约束

- 已完成三处基线修复未更改API、SSE协议、ES DSL/索引字段、MySQL表、Metadata、摘要Prompt、模型路由、RRF、候选数量、证据阈值或业务调用流程。
- 可优先实施且能保持现有功能的候选项：本次日志摘要内容改为长度；request-local模型配置复用；增加纯观测；来源映射算法等价优化；满足严格结果顺序一致性门槛的ES执行调度。
- 需要性能测试且可能增加依赖负载的候选项：Chunk/Profile/词向量并行、摘要/Metadata窗口并行、Embedding与摘要重叠、执行器容量调整。
- 可能影响准确率/业务结果的项目：删除/合并模型调用、跳过候选模型、Profile向量召回、扩大或缩小候选limit、修改RRF和证据门禁。当前只允许建立评测方案，不实施。
- 数据库/ES结构：本轮未改；PROCESSING提前写入或Profile新向量字段需要单独设计，不在本轮上线。

## 10. 回滚与风险控制

1. 当前小修复逐项独立，可通过 revert 本轮对应的三个 diff 回滚；但不建议回滚非法配置修复和摘要敏感日志修复。
2. 未来调度/并行优化必须提供运行时开关，默认保持当前行为，先小流量比较结果；遇到候选ID/排序不一致、错误率上升、P95恶化或线程池拒绝即关闭。
3. 任何涉及摘要/Metadata/Embedding输出、向量输入、ES DSL、RRF、权限范围、Chunk来源和MySQL版本切换的变更，均需使用旧新版本逐条一致性断言和旧代次故障回滚测试。
4. 全量测试通过只表明本地逻辑回归，不表明真实模型、网络、ES、Redis、MySQL的性能或并发稳定性已验证。

## 11. 阶段 1 观测补充（2026-11-22）

在原有日志基础上增加了以下低开销日志，不改变进度事件字段、SSE事件协议、检索顺序、模型调用或线程池：

- `ChatService.searchCandidatePath`：每种 Profile/Metadata 候选路径单独记录 requestId、path、候选数和耗时，失败时也记录路径和耗时。
- `ChatService.searchSelectedDocuments`：逐文档记录 documentId/version、query长度、候选数和耗时；批次记录总文档数、检索候选数、返回数和总耗时。
- `ChatCompletionClient.stream`：记录从回答模型请求开始到上游首个正文Token到达的耗时。
- `ChatController.stream`：记录首个status和首个token到达后端SSE发送层的耗时，并在done/error/timeout/连接回调记录总耗时、最后步骤和首事件时间；未发生的首事件以`-1`表示。

验证命令：

```bash
mvn -q -DargLine=-javaagent:/Users/li/.m2/repository/net/bytebuddy/byte-buddy-agent/1.18.10/byte-buddy-agent-1.18.10.jar -Dtest=ChatControllerTest,ChatServiceTest,ChatCompletionClientTest test
mvn -q -DargLine=-javaagent:/Users/li/.m2/repository/net/bytebuddy/byte-buddy-agent/1.18.10/byte-buddy-agent-1.18.10.jar test
```

结果：定向测试91项、全量测试282项均通过，0 failures、0 errors、0 skipped；`git diff --check`通过。当前日志把“上游首正文Token”和“应用接收首Token”分开记录，但尚未在真实页面/供应商连接上跑请求，因此没有真实首Token延迟数值，也没有测到Servlet容器、反向代理排队或网络首字节阶段。
