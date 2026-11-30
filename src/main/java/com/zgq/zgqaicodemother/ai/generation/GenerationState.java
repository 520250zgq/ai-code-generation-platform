package com.zgq.zgqaicodemother.ai.generation;

/**
 * 一轮 AI 代码生成任务的生命周期状态。
 *
 * <p>任务由后台虚拟线程执行，和浏览器的 SSE 连接解耦：浏览器断开只会让本次观看结束，
 * 不会改变任务状态。只有任务真正生成完成、失败或被用户主动停止时才进入终止状态。</p>
 */
public enum GenerationState {

    /** 正在生成（可能还在等待并发许可或对话记忆加载）。 */
    RUNNING,

    /** 生成成功，代码已落盘，AI 回复已写入对话历史。 */
    COMPLETED,

    /** 生成失败，失败原因已写入对话历史。 */
    FAILED,

    /** 用户主动停止；不会写入 AI 回复，也不会更新预览。 */
    CANCELLED
}
