package com.zgq.zgqaicodemother.ai.generation;

/**
 * 应用当前生成任务快照，供前端判断“进入页面时是否还有一轮生成在后台继续”。
 *
 * <p>{@code state} 为 {@code IDLE} 时表示当前实例上没有该应用的任务（从未开始、已完成且超过
 * 保留窗口，或服务重启）。前端只在 {@code running=true} 时接管输出，其余情况按对话历史回显。</p>
 *
 * @param appId         应用 id
 * @param generationId  本轮任务 id，便于日志排查
 * @param state         RUNNING / COMPLETED / FAILED / CANCELLED / IDLE
 * @param running       是否仍在生成
 * @param startedAt     开始时间（epoch 毫秒）
 * @param elapsedMillis 已经运行或总共运行的毫秒数
 * @param prompt        本轮提示词，前端重连后用于补显示用户消息和“重新生成”
 * @param message       失败或停止时的可读原因；进行中与成功时为 null
 */
public record GenerationStatus(Long appId,
                               String generationId,
                               String state,
                               boolean running,
                               long startedAt,
                               long elapsedMillis,
                               String prompt,
                               String message) {

    /**
     * 没有对应任务时的空闲快照。
     *
     * @param appId 应用 id
     * @return 空闲状态
     */
    public static GenerationStatus idle(Long appId) {
        return new GenerationStatus(appId, null, "IDLE", false, 0L, 0L, null, null);
    }
}
