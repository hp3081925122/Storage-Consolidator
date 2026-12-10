package org.hp.storage_consolidator.compat;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.items.IItemHandler;
import org.hp.storage_consolidator.Storage_consolidator;
import org.hp.storage_consolidator.access.TomStorageMultiItemHandlerAccess;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

/**
 * 与 Toms Storage Star Optimized 的可选运行时兼容桥接，不引入任何编译期或运行期硬依赖。
 */
public final class StarOptimizedCompat {
    private static volatile boolean cachedInvsLookupDone;
    private static volatile Field cachedInvsField;

    private static volatile Class<?> cachedInvClass;
    private static volatile Method cachedInvPosMethod;
    private static volatile Method cachedInvSideMethod;

    private static volatile boolean markDirtyLookupDone;
    private static volatile Method markDirtyAtMethod;

    private StarOptimizedCompat() {
    }

    /**
     * 当 Star Optimized 覆写连接器 updateServer 后，从其 tsso$cachedInvs 缓存补录直连容器坐标。
     */
    public static void syncConnectorDirectLocations(
            BlockEntity connector,
            Level level,
            TomStorageMultiItemHandlerAccess access
    ) {
        if (connector == null || level == null || access == null) {
            return;
        }
        Field field = resolveCachedInvsField(connector.getClass());
        if (field == null) {
            return;
        }

        Object rawMap;
        try {
            rawMap = field.get(connector);
        } catch (ReflectiveOperationException | RuntimeException exception) {
            Storage_consolidator.LOGGER.debug(
                    "Failed to read Star Optimized connector cache at {}",
                    connector.getBlockPos(),
                    exception
            );
            return;
        }
        if (!(rawMap instanceof Map<?, ?> map) || map.isEmpty()) {
            return;
        }

        int synced = 0;
        for (Object entry : map.values()) {
            if (entry == null) {
                continue;
            }
            if (!ensureCachedInvAccessors(entry.getClass())) {
                return;
            }
            BlockPos pos;
            Direction side;
            try {
                Object rawPos = cachedInvPosMethod.invoke(entry);
                Object rawSide = cachedInvSideMethod.invoke(entry);
                if (!(rawPos instanceof BlockPos blockPos)) {
                    continue;
                }
                pos = blockPos;
                side = rawSide instanceof Direction direction ? direction : null;
            } catch (ReflectiveOperationException | RuntimeException exception) {
                Storage_consolidator.LOGGER.debug(
                        "Failed to read Star Optimized CachedInv entry at {}",
                        connector.getBlockPos(),
                        exception
                );
                return;
            }

            if (!level.isLoaded(pos)) {
                continue;
            }
            BlockEntity targetEntity = level.getBlockEntity(pos);
            if (targetEntity == null || targetEntity.isRemoved()) {
                continue;
            }
            try {
                LazyOptional<IItemHandler> optional = targetEntity.getCapability(ForgeCapabilities.ITEM_HANDLER, side);
                if (optional != null && optional.isPresent()) {
                    IItemHandler handler = optional.orElse(null);
                    if (handler != null) {
                        access.storageConsolidator$recordLocation(handler, level, pos);
                        synced++;
                    }
                }
            } catch (RuntimeException exception) {
                Storage_consolidator.LOGGER.debug(
                        "Skipped Star Optimized cached container capability failure at {}",
                        pos,
                        exception
                );
            }
        }

        Storage_consolidator.LOGGER.debug(
                "Synced {} direct container locations from Star Optimized cache at {}",
                synced,
                connector.getBlockPos()
        );
    }

    /**
     * 若安装了 Star Optimized，主动标记连接器网络缓存脏，避免通过指令 setBlock 建场景时等待定时全扫。
     */
    public static void notifyConnectorDirty(BlockEntity connector, BlockPos originPos) {
        if (connector == null || originPos == null) {
            return;
        }
        Method method = resolveMarkDirtyAtMethod(connector.getClass());
        if (method == null) {
            return;
        }
        try {
            method.invoke(connector, originPos, Boolean.TRUE);
            Storage_consolidator.LOGGER.debug(
                    "Notified Star Optimized connector cache dirty at {}",
                    originPos
            );
        } catch (ReflectiveOperationException | RuntimeException exception) {
            Storage_consolidator.LOGGER.debug(
                    "Failed to notify Star Optimized connector cache dirty at {}",
                    originPos,
                    exception
            );
        }
    }

    private static Field resolveCachedInvsField(Class<?> connectorClass) {
        if (cachedInvsLookupDone) {
            return cachedInvsField;
        }
        Field found = findDeclaredField(connectorClass, "tsso$cachedInvs");
        cachedInvsField = found;
        cachedInvsLookupDone = true;
        if (found != null) {
            Storage_consolidator.LOGGER.debug(
                    "Detected Star Optimized tsso$cachedInvs field on {}; enabling direct location fallback sync",
                    connectorClass.getName()
            );
        }
        return found;
    }

    private static boolean ensureCachedInvAccessors(Class<?> entryClass) {
        if (cachedInvClass == entryClass && cachedInvPosMethod != null && cachedInvSideMethod != null) {
            return true;
        }
        try {
            Method posMethod = entryClass.getMethod("pos");
            Method sideMethod = entryClass.getMethod("side");
            posMethod.setAccessible(true);
            sideMethod.setAccessible(true);
            cachedInvPosMethod = posMethod;
            cachedInvSideMethod = sideMethod;
            cachedInvClass = entryClass;
            return true;
        } catch (ReflectiveOperationException exception) {
            Storage_consolidator.LOGGER.debug(
                    "Star Optimized CachedInv accessors unavailable on {}",
                    entryClass.getName(),
                    exception
            );
            return false;
        }
    }

    private static Method resolveMarkDirtyAtMethod(Class<?> connectorClass) {
        if (markDirtyLookupDone) {
            return markDirtyAtMethod;
        }
        Method found = null;
        try {
            found = connectorClass.getMethod("tsso$markDirtyAt", BlockPos.class, boolean.class);
            found.setAccessible(true);
        } catch (ReflectiveOperationException ignored) {
        }
        markDirtyAtMethod = found;
        markDirtyLookupDone = true;
        return found;
    }

    private static Field findDeclaredField(Class<?> startClass, String fieldName) {
        Class<?> current = startClass;
        while (current != null && current != Object.class) {
            try {
                Field field = current.getDeclaredField(fieldName);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            } catch (RuntimeException exception) {
                return null;
            }
        }
        return null;
    }
}
