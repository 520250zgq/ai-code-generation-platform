package com.zgq.zgqaicodemother.ai.generation;

import cn.hutool.core.util.StrUtil;
import com.zgq.zgqaicodemother.exception.BusinessException;
import com.zgq.zgqaicodemother.model.enums.CodeGenTypeEnum;
import lombok.extern.slf4j.Slf4j;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 一轮 AI 代码生成任务。
 *
 * <p>这是本次修复的核心：任务不再依附于某一次 HTTP/SSE 订阅，而是由后台虚拟线程独立执行，
 * 并把生成内容写入一个可回放的 {@link Sinks.Many}。浏览器关闭或返回上一页时，订阅被取消，
 * 但任务继续运行；重新进入应用后可以订阅同一个 sink，从头回放已有内容并继续接收后续内容。</p>
 *
 * <p>任务状态与输出都只在这里维护，服务层负责实际调用模型；这样“连接生命周期”和
 * “生成生命周期”彻底分开，避免浏览器断开导致生成中断、历史丢失或应用锁泄漏。</p>
 */
@Slf4j
public final class GenerationSession {

    /**
     * 非业务异常统一展示的失败提示；原始异常只写日志，避免把 NPE、类名和服务器路径暴露给用户。
     */
    static final String GENERIC_FAILURE_MESSAGE = "AI 生成中断，请重试";

    /**
     * 生成任务 id，仅用于日志和状态展示。
     */
    private final String generationId = UUID.randomUUID().toString();

    private final Long appId;

    private final Long userId;

    private final String prompt;

    private final CodeGenTypeEnum codeGenType;

    private final long startedAtMillis = System.currentTimeMillis();

    /**
     * 多订阅者、可回放的输出流。
     *
     * <p>使用 replay().all()：晚到的订阅者（重新进入的页面、第二个标签页）能拿到从第一个字符
     * 开始的完整内容；任务结束后再订阅也能拿到完整结果和终止信号。缓冲区随任务结束时清理，
     * 不会长期占用内存。</p>
     */
    private final Sinks.Many<String> chunks = Sinks.many().replay().all();

    private final AtomicReference<GenerationState> state = new AtomicReference<>(GenerationState.RUNNING);

    /**
     * 面向用户的失败/停止原因；原始异常只写日志，不直接返回给客户端。
     */
    private final AtomicReference<String> message = new AtomicReference<>();

    /**
     * 生成上游的订阅句柄，用户主动停止时用它取消模型流和工具循环。
     */
    private final AtomicReference<Disposable> upstream = new AtomicReference<>();

    /**
     * 执行生成的后台线程，停止超时或上游不响应取消时用中断兜底。
     */
    private final AtomicReference<Thread> worker = new AtomicReference<>();

    /**
     * 是否收到过停止请求。用于在 worker 启动早期（还没绑定上游）也能正确退出。
     */
    private final AtomicBoolean cancelRequested = new AtomicBoolean();

    private volatile long finishedAtMillis;

    GenerationSession(Long appId, Long userId, String prompt, CodeGenTypeEnum codeGenType) {
        this.appId = appId;
        this.userId = userId;
        this.prompt = prompt;
        this.codeGenType = codeGenType;
    }

    /**
     * 可被任意数量的观看者订阅的输出流；任务结束后会补发终止信号。
     */
    public Flux<String> chunks() {
        return chunks.asFlux();
    }

    public String generationId() {
        return generationId;
    }

    public Long appId() {
        return appId;
    }

    public Long userId() {
        return userId;
    }

    public String prompt() {
        return prompt;
    }

    public CodeGenTypeEnum codeGenType() {
        return codeGenType;
    }

    public long startedAtMillis() {
        return startedAtMillis;
    }

    public long finishedAtMillis() {
        return finishedAtMillis;
    }

    public GenerationState state() {
        return state.get();
    }

    public boolean isRunning() {
        return state.get() == GenerationState.RUNNING;
    }

    public boolean isCancelled() {
        return cancelRequested.get() || state.get() == GenerationState.CANCELLED;
    }

    /**
     * 推送一段模型输出。任务已经终止时直接丢弃，避免终止后继续往缓冲区追加内容。
     *
     * @param chunk 模型输出片段
     */
    void emit(String chunk) {
        if (StrUtil.isEmpty(chunk) || !isRunning()) {
            return;
        }
        Sinks.EmitResult result = chunks.tryEmitNext(chunk);
        if (result.isFailure()) {
            log.debug("生成输出推送失败，appId={}，generationId={}，result={}",
                    appId, generationId, result);
        }
    }

    /**
     * 绑定执行生成的后台线程。
     */
    void bindWorker(Thread thread) {
        worker.set(thread);
        if (isCancelled()) {
            thread.interrupt();
        }
    }

    /**
     * 绑定模型流订阅句柄；如果停止请求先到，则立刻取消这次订阅。
     */
    void bindUpstream(Disposable disposable) {
        upstream.set(disposable);
        if (isCancelled()) {
            disposable.dispose();
        }
    }

    /**
     * 生成成功：先标记状态，再通知所有观看者正常结束。
     */
    void complete() {
        if (!state.compareAndSet(GenerationState.RUNNING, GenerationState.COMPLETED)) {
            return;
        }
        finishedAtMillis = System.currentTimeMillis();
        chunks.tryEmitComplete();
    }

    /**
     * 生成失败：保存面向用户的原因，并把原始异常交给观看者（控制器会转换成 SSE error 事件）。
     *
     * @param error 原始失败原因
     */
    void fail(Throwable error) {
        if (!state.compareAndSet(GenerationState.RUNNING, GenerationState.FAILED)) {
            return;
        }
        message.set(userMessageOf(error));
        finishedAtMillis = System.currentTimeMillis();
        chunks.tryEmitError(error);
    }

    /**
     * 用户主动停止：取消上游模型流、中断后台线程，并通知观看者停止原因。
     *
     * @return 本次调用是否真正改变了状态（已经结束时返回 false）
     */
    boolean cancel() {
        cancelRequested.set(true);
        if (!state.compareAndSet(GenerationState.RUNNING, GenerationState.CANCELLED)) {
            return false;
        }
        message.set(GenerationCancelledException.MESSAGE);
        finishedAtMillis = System.currentTimeMillis();
        // 先终止输出流，保证观看者立刻收到 stopped；随后取消上游和中断线程释放资源。
        chunks.tryEmitError(new GenerationCancelledException());
        Disposable disposable = upstream.get();
        if (disposable != null) {
            disposable.dispose();
        }
        Thread thread = worker.get();
        if (thread != null) {
            thread.interrupt();
        }
        return true;
    }

    /**
     * 生成当前状态快照。
     */
    GenerationStatus status() {
        long now = finishedAtMillis > 0 ? finishedAtMillis : System.currentTimeMillis();
        return new GenerationStatus(appId, generationId, state.get().name(), isRunning(),
                startedAtMillis, Math.max(0L, now - startedAtMillis), prompt, message.get());
    }

    /**
     * 把内部异常转换为前端可读提示，避免暴露服务器路径和堆栈。
     */
    private static String userMessageOf(Throwable error) {
        if (error instanceof GenerationCancelledException) {
            return GenerationCancelledException.MESSAGE;
        }
        if (error instanceof BusinessException businessException
                && StrUtil.isNotBlank(businessException.getMessage())) {
            return businessException.getMessage();
        }
        return GENERIC_FAILURE_MESSAGE;
    }
}
