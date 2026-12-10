package org.hp.storage_consolidator.access;

import net.minecraftforge.items.IItemHandler;

/** 向整理服务暴露 Tom's Storage 1.20.1 Forge 终端的合并库存处理器与脏状态刷新入口。 */
public interface TomStorageTerminalAccess {
    /** 返回终端当前维护的网络库存处理器。 */
    IItemHandler storageConsolidator$getItemHandler();

    /** 标记终端物品视图需要立即重扫并同步给客户端（兼容 Star Optimized 等带缓存节流的优化模组）。 */
    void storageConsolidator$markDirty();
}
