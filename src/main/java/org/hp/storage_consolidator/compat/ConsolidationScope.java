package org.hp.storage_consolidator.compat;

import org.hp.storage_consolidator.Storage_consolidator;

import java.util.IdentityHashMap;
import java.util.Map;

/** 将整理专用行为限制在当前线程的同步调用内，并在作用域结束时统一刷盘延迟的容器保存。 */
public final class ConsolidationScope implements AutoCloseable {
    private static final ThreadLocal<Integer> DEPTH = ThreadLocal.withInitial(() -> 0);
    private static final ThreadLocal<Map<Object, Runnable>> DEFERRED_SAVES = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> FLUSHING = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** 支持嵌套调用，关闭时恢复进入前的状态。 */
    public ConsolidationScope() {
        DEPTH.set(DEPTH.get() + 1);
    }

    /** 普通玩家操作和自动化不在此作用域内。 */
    public static boolean active() {
        return DEPTH.get() > 0;
    }

    /**
     * 在整理作用域内登记可合并的整箱保存回调；非整理或正在刷盘时返回 false，立即执行原保存逻辑。
     */
    public static boolean deferSave(Object key, Runnable flushAction) {
        if (!active() || FLUSHING.get() || key == null || flushAction == null) {
            return false;
        }
        Map<Object, Runnable> pending = DEFERRED_SAVES.get();
        if (pending == null) {
            pending = new IdentityHashMap<>();
            DEFERRED_SAVES.set(pending);
        }
        pending.putIfAbsent(key, flushAction);
        return true;
    }

    /** 即使整理抛出异常也必须释放线程状态并落盘所有延迟保存。 */
    @Override
    public void close() {
        int remaining = DEPTH.get() - 1;
        if (remaining > 0) {
            DEPTH.set(remaining);
            return;
        }
        DEPTH.remove();
        Map<Object, Runnable> pending = DEFERRED_SAVES.get();
        DEFERRED_SAVES.remove();
        if (pending == null || pending.isEmpty()) {
            return;
        }
        FLUSHING.set(Boolean.TRUE);
        try {
            for (Runnable flush : pending.values()) {
                try {
                    flush.run();
                } catch (RuntimeException exception) {
                    Storage_consolidator.LOGGER.warn("Failed to flush deferred inventory save after consolidation tick", exception);
                }
            }
        } finally {
            FLUSHING.remove();
        }
    }
}
