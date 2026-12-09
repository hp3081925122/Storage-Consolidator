package org.hp.storage_consolidator;

import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.event.config.ModConfigEvent;

import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Storage Consolidator 的公共配置。 */
@Mod.EventBusSubscriber(modid = Storage_consolidator.MODID, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class Config {
    /** 配置构建器。 */
    private static final ForgeConfigSpec.Builder BUILDER = new ForgeConfigSpec.Builder();
    /** 默认跳过的网络仓储模组。 */
    private static final ForgeConfigSpec.ConfigValue<java.util.List<? extends String>> BLOCKED_SOURCE_MOD_IDS =
            BUILDER.comment(
                    "默认排除 Refined Storage 和 AE2 这类网络仓储，其他可解析库存来源默认启用。",
                    "如需额外跳过某个模组，将其模组 ID 写入 blockedSourceModIds；删除默认 ID 可重新启用对应来源。"
            ).defineListAllowEmpty("blockedSourceModIds", java.util.List.of("refinedstorage", "ae2"), Config::isValidModId);
    /** 是否跳过无法定位方块的库存来源。 */
    private static final ForgeConfigSpec.BooleanValue SKIP_UNKNOWN_SOURCES =
            BUILDER.comment(
                    "无法解析到真实方块位置的库存是否跳过。开启可以避免处理未知的虚拟库存。"
            ).define("skipUnknownSources", true);
    /** 单次服务端 tick 用于整理的最大时间预算（毫秒）。 */
    private static final ForgeConfigSpec.IntValue MAX_TICK_BUDGET_MS =
            BUILDER.comment(
                    "每次服务端 tick 用于整理的最大时间预算（毫秒）。调低可减少对 TPS 的影响，调高可加快大型仓储的整理速度。"
            ).defineInRange("maxTickBudgetMs", 4, 1, 50);
    /** 对外暴露的配置规格。 */
    public static final ForgeConfigSpec SPEC = BUILDER.build();
    /** 规范化后的跳过模组集合。 */
    public static Set<String> blockedSourceModIds = Collections.emptySet();
    /** 是否跳过未知来源。 */
    public static boolean skipUnknownSources = true;
    /** 单次服务端 tick 整理时间预算（毫秒）。 */
    public static int maxTickBudgetMs = 4;

    /** 禁止实例化配置类。 */
    private Config() {
    }

    /** 检查配置中的模组命名空间格式。 */
    private static boolean isValidModId(Object value) {
        return value instanceof String modId && modId.matches("[a-z0-9_.-]+");
    }

    /** 读取 Forge 配置并统一命名空间大小写。 */
    @SubscribeEvent
    static void onLoad(ModConfigEvent event) {
        // 仅响应本模组配置，并更新库存过滤规则。
        if (event.getConfig().getSpec() != SPEC) {
            return;
        }
        blockedSourceModIds = BLOCKED_SOURCE_MOD_IDS.get().stream()
                .map(modId -> modId.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
        skipUnknownSources = SKIP_UNKNOWN_SOURCES.get();
        maxTickBudgetMs = MAX_TICK_BUDGET_MS.get();
    }
}
