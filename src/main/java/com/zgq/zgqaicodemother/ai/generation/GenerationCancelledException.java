package com.zgq.zgqaicodemother.ai.generation;

/**
 * 用户主动停止生成时使用的控制流异常。
 *
 * <p>它不是业务故障，因此不生成堆栈（{@code writableStackTrace=false}），避免每次停止
 * 都在日志里留下一条无意义的异常栈。控制器会把它转换为 SSE 的 {@code stopped} 事件，
 * 让仍连接着的页面把状态显示为“已停止”而不是“生成失败”。</p>
 */
public class GenerationCancelledException extends RuntimeException {

    /**
     * 面向用户的固定提示。
     */
    public static final String MESSAGE = "本次生成已停止";

    public GenerationCancelledException() {
        super(MESSAGE, null, false, false);
    }
}
