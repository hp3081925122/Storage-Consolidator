package org.hp.storage_consolidator.access;

import com.tom.storagemod.inventory.IInventoryAccess;

/**
 * 向整理服务暴露 Tom's Storage 终端的真实网络访问器与脏状态刷新入口。
 */
public interface TomStorageTerminalAccess {
    IInventoryAccess storageConsolidator$getInventoryAccess();

    /** 标记终端物品与空槽统计需要立即重扫并同步给客户端（兼容 Star Optimized 等优化模组）。 */
    void storageConsolidator$markDirty();
}
