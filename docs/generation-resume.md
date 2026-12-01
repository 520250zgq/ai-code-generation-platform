# 生成任务断线续传（返回上一页不中断生成）

本文记录“生成网站过程中返回上一页，再进入应用时生成中断且被应用级锁锁死”的定位过程与修复方案。

## 1. 问题现象

1. 用户输入提示词后开始生成网站；
2. 生成过程中不小心返回上一页，再点进应用；
3. 生成已经断开，代码/对话没有落库，预览不会更新；
4. 再尝试生成时接口一直返回“该应用正在生成中，请等待当前生成结束”，只能重启服务恢复。

## 2. 根因定位

这是**两个独立缺陷叠加**的结果，缺一不可。

### 2.1 生成任务被绑定在 HTTP/SSE 订阅上

修复前 `AppServiceImpl#chatToGenCode` 的结构是：

```java
return Flux.defer(() -> {
    Lease lease = aiConcurrencyLimiter.acquire(appId);
    Flux<String> stream = doChatToGenCode(...);
    return stream.doFinally(signal -> lease.close());
});
```

模型流就是返回给浏览器的 SSE 流本身：

- 页面卸载时前端 `AbortController.abort()` 取消 fetch，Servlet 容器感知到连接断开，Reactor 取消订阅；
- Reactor 的取消一路传到模型流：
  - `JsonMessageStreamHandler` 发现 `sink.isCancelled()` 后直接丢弃后续输出；
  - `doOnComplete`（保存 AI 回复）和 Vue 工程自动构建都不会执行；
  - HTML/多文件模式下模型调用本身也会被取消；
- 因此“返回上一页 = 取消生成”，这是第一个缺陷。

### 2.2 应用级锁是线程绑定的，跨线程释放会静默失败

`AiConcurrencyLimiter` 原来用 `KeyedLock`（内部 `ReentrantLock`）保护“同一应用只允许一轮生成”，
许可在 `Flux.doFinally` 中归还：

```java
public void unlock(K key) {
    Entry entry = entries.get(key);
    if (entry == null || !entry.lock.isHeldByCurrentThread()) {
        throw new IllegalMonitorStateException("当前线程未持有该 key 的锁：" + key);
    }
    ...
}
```

- 许可是在**订阅 SSE 的请求线程**上获取的；
- 浏览器断线后，Reactor 的终止/取消回调可能在**另一个线程**（容器异步错误处理线程）执行；
- 于是 `doFinally` 中的 `lease.close()` 跨线程调用 `unlock`，抛出 `IllegalMonitorStateException`；
- `AiConcurrencyLimiter#releaseQuietly` 捕获异常并只打一条 warn，锁因此**永远不会释放**；
- `ReentrantLock` 的持有者线程早已结束，后续任何请求都拿不到这个应用的锁，表现为永久“正在生成中”。

全局并发信号量（`Semaphore`）的释放本身是线程无关的，所以只有**单个应用**被锁死，其他应用还能正常生成——这与用户反馈完全一致。

> 复现用例：`AiConcurrencyLimiterTest#leaseCanBeClosedFromAnotherThread`。修复前该用例会超时失败，
> 修复后通过。

## 3. 修复方案

### 3.1 生成任务与连接解耦

新增 `ai/generation` 包：

| 类 | 作用 |
| --- | --- |
| `GenerationSession` | 一轮生成任务：状态、可回放输出流、上游订阅、取消信号 |
| `GenerationSessionRegistry` | 按 appId 登记任务，保证同一应用互斥，保留刚结束的任务供回放 |
| `AiGenerationService` | 在虚拟线程中执行生成、写对话历史、处理停止与失败 |
| `GenerationStatus` | 对外状态快照（RUNNING / COMPLETED / FAILED / CANCELLED / IDLE） |
| `GenerationCancelledException` | 用户主动停止的控制流异常，对应 SSE `stopped` 事件 |

执行模型：

```
浏览器 ──GET /app/chat/gen/code──▶ 登记任务 ──启动──▶ 虚拟线程（真正生成）
   │                                   │                    │
   └──SSE 订阅（可随时断开）───────────┘                    ├─ ConversationMemory / MySQL
                                                            ├─ AiCodeGeneratorFacade（模型 + 文件工具）
                                                            └─ PreviewService / 对话历史

用户返回上一页：只移除 SSE 订阅者，虚拟线程继续运行并写历史/文件。

重新进入应用：
  GET /app/chat/gen/status  ──▶ RUNNING
  GET /app/chat/gen/resume  ──▶ 从头回放已生成内容，并继续接收后续片段
```

`GenerationSession` 使用 `Sinks.many().replay().all()` 保存本轮输出：晚到的页面能看到从第一个字符
开始的完整内容；任务结束后再订阅也能拿到完整结果和终止信号。

### 3.2 应用级许可改为线程无关的租约

新增 `KeyedSemaphore`（每个 key 一个公平 `Semaphore(1)` + 引用计数），替代 `AiConcurrencyLimiter`
中的 `KeyedLock`：

- 许可可以从任意线程释放，不再依赖 Reactor 回调线程与订阅线程一致；
- 引用计数归零即删除条目，不会随应用数量增长；
- 不可重入：每轮生成只申请一次，正是这里需要的语义。

同时，**许可的获取和释放都放在生成任务自己的虚拟线程里**（`AiGenerationService#runGeneration`），
不再交给 HTTP 订阅的 `doFinally`。即使请求线程提前结束，租约也由任务线程在 `finally` 中归还。

`KeyedLock` 仍然保留给 `ConversationMemoryCache`：那里的加锁/解锁都在同一个同步方法内完成，
线程绑定语义是正确的。

### 3.3 新增接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/app/chat/gen/code` | 启动一轮生成；同一应用已有任务时返回 `SERVICE_BUSY` |
| GET | `/api/app/chat/gen/status?appId=` | 查询当前任务状态，进入页面时先调用 |
| GET | `/api/app/chat/gen/resume?appId=` | 接管任务：回放已有内容 + 继续推送 |
| POST | `/api/app/chat/gen/stop?appId=` | 主动停止任务，取消上游模型流 |

SSE 事件协议在原有 `message`（`{"d":"..."}`）/`done`/`error` 基础上新增 `progress` 和 `stopped`：

- `progress`：思考提示，例如“正在理解需求并准备生成…”“AI 正在思考并生成代码…（已用时 6 秒）”。
  只更新页面状态文字，不属于生成内容，不写入对话历史；
- `error`：模型失败，前端展示失败原因；
- `stopped`：用户主动停止，前端展示“已停止”，不弹失败提示。

所有 SSE 接口都返回 `Cache-Control: no-cache, no-transform` 和 `X-Accel-Buffering: no`，
避免 Nginx 缓冲导致“看起来不输出、断线也不感知”。

### 3.4 思考提示与心跳：解决“页面一直空白”的体验

Vue 工程模式通过工具调用写文件。模型在生成工具调用参数（也就是整个文件的源码）时，
LangChain4j 只会把这段内容交给工具，不会产生可展示的正文；如果只等模型输出，页面可能
几十秒都停在“正在思考你的想法”，用户无法判断是卡死还是还在生成。

因此 SSE 响应在内容流之外增加一条 `progress` 心跳：

- 连接建立后立即推送一条：新任务显示“正在理解需求并准备生成…”，续传任务显示已运行时间；
- 之后每 3 秒推送一次“AI 正在思考并生成代码…（已用时 N 秒）”，直到内容流结束；
- 心跳在 Controller 层合并，不进入 `AiGenerationService` 的内容缓冲区，也不会污染对话历史；
- 前端用 `onProgress` 更新思考提示（无正文时）和消息状态行（有正文时），让用户始终能看到
  任务仍在运行；
- 续传时 Controller 会先读取任务已运行时间，避免重新连接后从“0 秒”重新计时。

### 3.5 前端行为

`AppChatPage.vue` 进入应用、加载完详情和历史后：

1. 先请求 `/chat/gen/status`；
2. `running=true` → 调用 `/resume` 接管输出，补显示本轮用户提示词，继续流式展示；
3. `running=false` → 按原有逻辑回显历史/预览，或对全新应用自动发送初始化提示词。

续传连接异常中断时（代理超时、服务重启等），前端会再查一次状态：

- 仍在运行 → 清空本地内容并重连（服务端会从头回放，不会重复拼接），最多 5 次；
- 已经结束 → 以数据库历史为准重新加载，避免把已保存的成功结果误报成失败。

点击“停止”时，前端同时调用停止接口；仅中止浏览器连接不会停止服务端任务。

**页面生命周期不得自动停止生成**：`onBeforeUnmount`、路由切换、登录用户 id 变化都只允许
取消当前 SSE 订阅，不能调用 `/chat/gen/stop`。此前 `AppChatPage.vue` 在登录用户变化时
`generating && !isOwner` 会调用 `stopGeneration()`，Vue 模式进入页面时可能触发，导致线上
出现“重新进入就被打断”。该监听已移除，停止只保留“停止”按钮一个入口。

### 3.6 三种模式与工作流的流式体验

- HTML / 多文件：模型输出 JSON，提示词要求 **`description` 第一个字段**；前端在代码仍
  流式增长时先展示 AI 的生成说明，随后展示代码块。这样不再只有 Vue 模式能看到 AI 的
  输出过程；
- Vue：模型正文 + 工具执行进度 + `progress` 心跳，本来就有可见的思考/工具过程；
- 工作流：SSE 断开后继续执行剩余节点、落盘代码和更新预览；事件只是观看者，不再因
  `sink.isCancelled()` 中途 `break`。

### 3.7 兜底与清理

- 任务结束后保留 **2 分钟**（`app.ai.generation.session-retention`）供刚刷新的页面回放，之后自动清理；
- 单轮任务运行超过 **2 小时**会被强制停止，防止模型/工具链卡死时永久占用应用许可；
- 应用被删除时，`cancelAndRemove` 停止并移除该应用的任务，避免后台继续写入已删除应用的数据；
- Vue 工具循环在检测到任务被停止后会抛出内部异常，主动跳出 LangChain4j 回调链，避免继续写文件。

## 4. 测试

后端：

```bash
mvn -q -Dtest=AiGenerationServiceTest,AiConcurrencyLimiterTest,KeyedSemaphoreTest,AppControllerChatStreamTest,AppServiceImplTest test
```

覆盖点：

- `generationContinuesAfterViewerDisconnects`：观看者取消后任务继续完成并写历史；
- `resumeReplaysExistingContentAndReceivesLiveChunks`：续传从头回放并继续接收；
- `stopCancelsGenerationAndReleasesPermit`：停止后不写 AI 回复、许可立即归还；
- `leaseCanBeClosedFromAnotherThread`：跨线程释放应用许可（本次锁泄漏的回归用例）；
- `failureSavesMessageAndReleasesPermit`：失败写记录并释放许可；
- 控制器 `progress` 心跳、`stopped` 事件与续传 SSE 格式。

前端（无需后端）：

```bash
cd zgq-ai-code-mother-frontend
npm run test:stream
```

新增“续传只携带 appId”和“`stopped` 抛出 `GenerationStoppedError`”两条用例。

## 5. 运维注意事项

1. **单实例内存态**：任务表在当前 JVM 内。多实例部署需要会话粘滞（同一用户固定到同一实例），
   否则 status/resume 可能落到另一个实例并回退到“按历史回显”。当前部署脚本是单实例，不受影响。
2. **Nginx/网关**：SSE 路径关闭代理缓冲（`proxy_buffering off`），`proxy_read_timeout` 不小于最长生成时间；
   后端已经返回 `X-Accel-Buffering: no` 作为兜底。
3. **服务重启**：内存任务会丢失；此时 status 返回 IDLE，页面按历史回显，不会永久锁死。
4. **排障关键词**：`登记 AI 生成任务`、`接管 AI 生成输出`、`AI 生成完成`、`AI 生成失败`、
   `用户停止 AI 生成`、`运行超过上限，强制停止`。
