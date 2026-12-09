package org.hp.storage_consolidator;

import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.neoforge.common.ModConfigSpec;

import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Storage Consolidator 的公共配置。
 */
@EventBusSubscriber(modid = Storage_consolidator.MODID, bus = EventBusSubscriber.Bus.MOD)
public final class Config {
    private static final ModConfigSpec.Builder BUILDER = new ModConfigSpec.Builder();

    private static final ModConfigSpec.ConfigValue<java.util.List<? extends String>> BLOCKED_SOURCE_MOD_IDS =
            BUILDER.comment(
                    "默认排除 Refined Storage 和 AE2 这类网络仓储，其他可解析库存来源默认启用。",
                    "如需额外跳过某个模组，将其模组 ID 写入 blockedSourceModIds；删除默认 ID 可重新启用对应来源。"
            ).defineListAllowEmpty(
                    "blockedSourceModIds",
                    java.util.List.of("refinedstorage", "ae2"),
                    Config::isValidModId
            );

    private static final ModConfigSpec.BooleanValue SKIP_UNKNOWN_SOURCES =
            BUILDER.comment(
                    "无法解析到真实方块位置的库存是否跳过。开启可以避免处理未知的虚拟库存。"
            ).define("skipUnknownSources", true);

    private static final ModConfigSpec.IntValue MAX_TICK_BUDGET_MS =
            BUILDER.comment(
                    "每次服务端 tick 用于整理的基础时间预算（毫秒）。调低可减少对 TPS 的影响，调高可加快大型仓储的整理速度。"
            ).defineInRange("maxTickBudgetMs", 4, 1, 50);

    private static final ModConfigSpec.BooleanValue ADAPTIVE_TICK_BUDGET =
            BUILDER.comment(
                    "是否根据服务端近期平均刻耗时（MSPT）自适应调整单刻整理预算：服务端空闲时自动提速，高负载时自动回落保护 TPS。"
            ).define("adaptiveTickBudget", true);

    private static final ModConfigSpec.IntValue ADAPTIVE_MAX_TICK_BUDGET_MS =
            BUILDER.comment(
                    "开启自适应预算后，服务端空闲时单刻允许放宽到的最高时间预算（毫秒）。默认 16ms 仍保留充足余量以维持 20 TPS。"
            ).defineInRange("adaptiveMaxTickBudgetMs", 16, 1, 40);

    public static final ModConfigSpec SPEC = BUILDER.build();

    public static Set<String> blockedSourceModIds = Collections.emptySet();
    public static boolean skipUnknownSources = true;
    public static int maxTickBudgetMs = 4;
    public static boolean adaptiveTickBudget = true;
    public static int adaptiveMaxTickBudgetMs = 16;

    private Config() {
    }

    /**
     * 检查配置中的模组命名空间格式。
     */
    private static boolean isValidModId(Object value) {
        return value instanceof String modId && modId.matches("[a-z0-9_.-]+");
    }

    /**
     * 读取 NeoForge 配置值并统一命名空间大小写。
     */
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
        adaptiveTickBudget = ADAPTIVE_TICK_BUDGET.get();
        adaptiveMaxTickBudgetMs = ADAPTIVE_MAX_TICK_BUDGET_MS.get();
    }
}
