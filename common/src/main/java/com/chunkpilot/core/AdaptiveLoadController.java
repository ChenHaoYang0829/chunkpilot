package com.chunkpilot.core;

import java.util.ArrayList;
import java.util.List;

/**
 * 共享负载自适应控制器 — 统一生成侧与票侧的自适应回路 (v0.10 重构; 1.0.1 数据化 + 硬快速通路 + 滞回).
 *
 * 目标:
 *   1. 修掉 SectorBudgetController "保底下限把高负载降档顶回去" 的自废武功:
 *      高负载档位真的降, 只有低负载档才保底防饿死 (down-adjust 优先于 floor).
 *   2. 统一生成侧(GenerationScheduler)与票侧(SectorBudgetController)的自适应:
 *      二者共享同一个**生效** MSPT, 避免两套回路各自反应、互相抵消.
 *   3. MSPT 用不对称 EMA 平滑: 上升快(立刻响应 worldgen 爆炸), 下降慢(避免抖动/过冲).
 *
 * 1.0.1 改动 (依据内部设计评审记录):
 *   A. **阈值数据化 (O2/O7)**: 档界不再是硬编码字面量, 统一由 {@link Thresholds} 表达 ——
 *      档界 = targetMspt + {−5, 0, +5, +10}, 紧急档 = emergencyMspt.
 *      targetMspt=35 / emergencyMspt=50 (出厂默认) 时与 1.0.0 的 {30,35,40,45,50} **逐位相同**.
 *   B. **硬快速通路 (O1)**: 平台若提供 quick 信号 (vanilla 的 getCurrentSmoothedTickTime,
 *      alpha=0.2 EMA ≈ 5 tick 时间常数), 则它连续 >= emergencyMspt 时进入**门控**;
 *      门控期间"档位判定用的有效值"**直接饱和到 emergencyMspt** (即紧急档 ⇒ 两侧都归零),
 *      而不是 max(smoothed, quick) —— 后者会把 quick 的抖动注入共享判定, 反而制造 churn.
 *      退出条件 quick < emergencyMspt − {@value #GATE_EXIT_MARGIN} ms (滞回).
 *      平台无 quick 信号 (返回负值) 时门控恒不生效 ⇒ 行为与 1.0.0 逐位相同.
 *   C. **滞回 (O3)**: 票侧分档不再在界上逐 tick 跳: 负载升高时立即降档, 负载回落时必须
 *      低于 (升档界 − 滞回带宽) 才升档. 紧急档带宽单独放大 (界上抖动代价最高).
 *      **首次**判定无历史 ⇒ 按升档界直接判定, 与 1.0.0 逐位相同.
 *   D. **首个采样守卫**: 服务器第 1 个 tick 上 getAverageTickTimeNanos() = 0/1 = 0.0ms,
 *      拿它做初始化会让 loadFactor(0)=1.0 ⇒ 启动最重的那个 tick 上满速生成. 现在跳过非正样本.
 *
 * 负载系数 loadFactor ∈ [0,1]:
 *   1.0 = 负载健康可满载; 0.0 = 高负载/紧急停手.
 *   在 [veryLow (=target−5), high (=target+10)] 之间线性插值.
 */
public final class AdaptiveLoadController {

    // ===== 出厂默认 (等价于 1.0.0 的硬编码字面量) =====
    /** 目标 MSPT (= 1.0.0 的 MSPT_LOW / generation.targetMspt 默认值) */
    public static final double DEFAULT_TARGET_MSPT = 35.0;
    /** 紧急档 (= 1.0.0 的 MSPT_EMERGENCY / protection.disableMspt 默认值) */
    public static final double DEFAULT_EMERGENCY_MSPT = 50.0;
    /** 上升系数 (快): mspt 升高时立刻响应 (= 1.0.0 ALPHA_RISE) */
    public static final double DEFAULT_ALPHA_RISE = 0.5;
    /** 下降系数 (慢): mspt 回落后缓慢恢复 (= 1.0.0 ALPHA_FALL) */
    public static final double DEFAULT_ALPHA_FALL = 0.05;

    // ===== 档界相对 targetMspt 的偏移 (ms) =====
    //   出厂 target=35 ⇒ 30 / 35 / 40 / 45, 与 1.0.0 的五个字面量逐位相同.
    private static final double OFFSET_VERY_LOW = -5.0;
    private static final double OFFSET_LOW = 0.0;
    private static final double OFFSET_MID = 5.0;
    private static final double OFFSET_HIGH = 10.0;
    /** 紧急档与 high 之间的最小余量: emergency 必须 > high, 否则档界倒置 (high 档不可达) */
    private static final double MIN_EMERGENCY_GAP = 5.0;

    // ===== 滞回带宽 (ms) =====
    /** 普通档界: 升档界与降档界之差 */
    private static final double HYSTERESIS_MS = 1.0;
    /** 紧急档: 界上抖动代价最高 ("完全停手"档不能被逐 tick 顶回去) */
    private static final double EMERGENCY_HYSTERESIS_MS = 5.0;

    /** 门控退出余量 (ms): quick 必须跌到 emergency − 此值以下才解除门控 */
    private static final double GATE_EXIT_MARGIN = 5.0;

    /**
     * 不可变阈值组. 出厂默认 = 1.0.0 的五个硬编码字面量 {@code {30, 35, 40, 45, 50}}.
     */
    public static final class Thresholds {
        /** 锚: 目标 MSPT (generation.targetMspt) */
        public final double targetMspt;
        /** 紧急档: >= 此值完全停手 */
        public final double emergencyMspt;
        /** 很低: 票侧 80%, loadFactor=1.0 的起点 */
        public final double veryLow;
        /** 低: 票侧 60% */
        public final double low;
        /** 中: 票侧 40%; 只有低于此档才允许保底 */
        public final double mid;
        /** 高: loadFactor=0, 票侧 20% */
        public final double high;

        private Thresholds(double targetMspt, double emergencyMspt) {
            this.targetMspt = targetMspt;
            this.emergencyMspt = emergencyMspt;
            this.veryLow = targetMspt + OFFSET_VERY_LOW;
            this.low = targetMspt + OFFSET_LOW;
            this.mid = targetMspt + OFFSET_MID;
            this.high = targetMspt + OFFSET_HIGH;
        }

        /** 出厂默认阈值组 (逐位等于 1.0.0 的 30/35/40/45/50) */
        public static Thresholds defaults() {
            return new Thresholds(DEFAULT_TARGET_MSPT, DEFAULT_EMERGENCY_MSPT);
        }

        /**
         * 由 (targetMspt, emergencyMspt) 构造阈值组.
         *
         * <p>防御性回落 (不抛异常, 保证任何配置下都有可用档界):
         * target 非正/非有限 ⇒ 出厂默认; emergency 未高于 high ⇒ 回落到 target + 10 + 余量.
         * 告警由 {@link #configure} 统一产生 (同一套规则 ⇒ 生成侧与票侧不会各算一套).
         */
        public static Thresholds of(double targetMspt, double emergencyMspt) {
            if (!Double.isFinite(targetMspt) || targetMspt <= 0.0) return defaults();
            double em = emergencyMspt;
            if (!Double.isFinite(em) || em <= targetMspt + OFFSET_HIGH) {
                em = targetMspt + OFFSET_HIGH + MIN_EMERGENCY_GAP;
            }
            return new Thresholds(targetMspt, em);
        }

        @Override
        public String toString() {
            return String.format(java.util.Locale.ROOT,
                "target=%.1f emergency=%.1f ladder={veryLow=%.1f low=%.1f mid=%.1f high=%.1f}",
                targetMspt, emergencyMspt, veryLow, low, mid, high);
        }
    }

    // ===== 状态 =====
    private Thresholds thresholds = Thresholds.defaults();
    private double alphaRise = DEFAULT_ALPHA_RISE;
    private double alphaFall = DEFAULT_ALPHA_FALL;
    private double smoothedMspt = 0.0;
    private boolean initialized = false;

    /** quick 信号 (平台提供时 >= 0); < 0 = 平台无此信号 ⇒ 门控不生效 */
    private double quickMspt = -1.0;
    /** 门控是否生效 (硬快速通路) */
    private boolean gateLatched = false;
    /** 本进程内门控是否曾触发 (诊断用) */
    private boolean gateEverLatched = false;
    private long gateActivations = 0;

    /** 票侧滞回当前档位; -1 = 尚无历史 (首次判定按升档界, 与 1.0.0 逐位相同) */
    private int hystTier = -1;

    // ===== 配置 (O2/O7: 阈值数据化) =====

    /**
     * 由配置注入阈值/EMA 系数. 返回**告警列表** (空 = 全部合法); 调用方负责记录一次.
     *
     * <p>出厂默认调用 (35, 50, 0.5, 0.05, 50) 返回空列表且阈值逐位不变 ⇒
     * "默认 = 现状" 是可断言的 (见 AdaptiveLoadControllerTest).
     *
     * @param targetMspt           锚: generation.targetMspt
     * @param requestedEmergencyMspt 自适应紧急档: adaptive.emergencyMspt
     * @param rise                  上升系数: adaptive.alphaRise
     * @param fall                  下降系数: adaptive.alphaFall
     * @param disableMspt          protection.disableMspt (只用于一致性告警, 不夹取 ——
     *                             夹取会把 emergency 压到 high 之下, 造成档界倒置)
     */
    public List<String> configure(double targetMspt, double requestedEmergencyMspt,
                                  double rise, double fall, int disableMspt) {
        List<String> warnings = new ArrayList<>();
        this.thresholds = Thresholds.of(targetMspt, requestedEmergencyMspt);
        if (this.thresholds.targetMspt != targetMspt) {
            warnings.add("adaptive: targetMspt=" + targetMspt + " 非法, 回落出厂默认 "
                + DEFAULT_TARGET_MSPT);
        }
        if (this.thresholds.emergencyMspt != requestedEmergencyMspt) {
            warnings.add("adaptive: emergencyMspt=" + requestedEmergencyMspt
                + " 必须 > high(=" + this.thresholds.high + "), 回落 "
                + this.thresholds.emergencyMspt);
        }
        if (Double.isFinite(rise) && rise > 0.0 && rise <= 1.0) {
            this.alphaRise = rise;
        } else {
            this.alphaRise = DEFAULT_ALPHA_RISE;
            warnings.add("adaptive: alphaRise=" + rise + " 非法 (需 0<x<=1), 回落 "
                + DEFAULT_ALPHA_RISE);
        }
        if (Double.isFinite(fall) && fall > 0.0 && fall <= 1.0) {
            this.alphaFall = fall;
        } else {
            this.alphaFall = DEFAULT_ALPHA_FALL;
            warnings.add("adaptive: alphaFall=" + fall + " 非法 (需 0<x<=1), 回落 "
                + DEFAULT_ALPHA_FALL);
        }
        if (this.thresholds.emergencyMspt > disableMspt) {
            // 数值可以同源, 时刻不会同源: disableMspt 的消费点用的是**原始** MSPT,
            // 而本控制器用的是平滑值 (必然滞后) ⇒ 往上升时 disable 路径先触发.
            warnings.add("adaptive: emergencyMspt=" + this.thresholds.emergencyMspt
                + " > protection.disableMspt=" + disableMspt
                + " ⇒ 紧急归零晚于 disable 生效 (建议 emergencyMspt <= disableMspt)");
        }
        this.hystTier = -1;   // 档界变了, 丢弃旧滞回状态
        return warnings;
    }

    public Thresholds getThresholds() { return thresholds; }
    public double getAlphaRise() { return alphaRise; }
    public double getAlphaFall() { return alphaFall; }

    // ===== 采样 (每 tick 由 ChunkLoadOptimizer.onServerTick 调用一次) =====

    /** 1.0.0 兼容入口: 平台无 quick 信号 ⇒ 门控不生效, 行为逐位不变. */
    public double sample(double rawMspt) {
        return sample(rawMspt, -1.0);
    }

    /**
     * 喂入当前原始 MSPT (以及平台的 quick 信号), 更新不对称 EMA 与门控状态, 返回平滑后的 MSPT.
     *
     * @param rawMspt  平台原始 MSPT (getAverageTickTimeNanos/1e6)
     * @param quickMs  平台 quick 信号 (<=0 或负 = 无); 见 PlatformAbstraction#getQuickTickMs
     */
    public double sample(double rawMspt, double quickMs) {
        this.quickMspt = quickMs;
        // 首个采样守卫: 服务器第 1 tick 的 getAverageTickTimeNanos() = agg/min(100,max(1,1)) = 0.0,
        //   拿它初始化会让 loadFactor(0)=1.0 ⇒ 启动那个最重的 tick 上满速生成. 跳过非正样本.
        if (rawMspt > 0.0 && Double.isFinite(rawMspt)) {
            if (!initialized) {
                smoothedMspt = rawMspt;
                initialized = true;
            } else if (rawMspt > smoothedMspt) {
                smoothedMspt += (rawMspt - smoothedMspt) * alphaRise;
            } else {
                smoothedMspt += (rawMspt - smoothedMspt) * alphaFall;
            }
        }
        updateGate();
        return smoothedMspt;
    }

    private void updateGate() {
        if (!(quickMspt >= 0.0)) {          // 平台无 quick 信号 ⇒ 门控恒不生效
            gateLatched = false;
            return;
        }
        if (gateLatched) {
            if (quickMspt < thresholds.emergencyMspt - GATE_EXIT_MARGIN) gateLatched = false;
        } else if (quickMspt >= thresholds.emergencyMspt) {
            gateLatched = true;
            gateEverLatched = true;
            gateActivations++;
        }
    }

    /** 当前平滑 MSPT (未叠加门控; 诊断用) */
    public double getSmoothedMspt() { return smoothedMspt; }

    /**
     * **生效** MSPT —— 生成侧与票侧**共用这一个值**做档位判定.
     *
     * <p>门控生效时直接饱和到 emergencyMspt (即"紧急档"), 不是 max(smoothed, quick):
     * 后者把 quick 的抖动注入共享判定, 会在 emergency 界上制造逐 tick 开/关.
     */
    public double getEffectiveMspt() {
        return gateLatched ? thresholds.emergencyMspt : smoothedMspt;
    }

    /** 平台 quick 信号 (负 = 无信号) */
    public double getQuickMspt() { return quickMspt; }
    /** 门控当前是否生效 (硬快速通路) */
    public boolean isGateLatched() { return gateLatched; }
    /** 门控累计触发次数 (诊断用) */
    public long getGateActivations() { return gateActivations; }
    /** 门控是否曾经触发过 (诊断用) */
    public boolean hasGateEverLatched() { return gateEverLatched; }

    // ===== 负载系数 =====

    /** 由指定 mspt 推导负载系数 [0,1] (出厂默认锚) */
    public static double loadFactor(double mspt) {
        return loadFactor(mspt, Thresholds.defaults());
    }

    /** 由指定 mspt + 指定阈值组推导负载系数 [0,1] */
    public static double loadFactor(double mspt, Thresholds t) {
        if (mspt >= t.high) return 0.0;
        if (mspt <= t.veryLow) return 1.0;
        return (t.high - mspt) / (t.high - t.veryLow);
    }

    // ===== 生成侧 (GenerationScheduler) =====

    /**
     * 静态: 由平滑 mspt 推导本 tick 允许生成的 chunk 数 (连续映射), 用**出厂默认锚**.
     *
     * @param maxCount 配置上限 (GenerationConfig.maxChunksPerTick)
     * @param mspt     平滑后的 MSPT (生产环境传共享控制器的**生效**值)
     */
    public static int suggestGenerationCount(int maxCount, double mspt) {
        return suggestGenerationCount(maxCount, mspt, Thresholds.defaults());
    }

    /**
     * 静态: 显式指定阈值组. 生成侧用 {@code Thresholds.of(cfg.targetMspt, cfg.adaptive.emergencyMspt)}
     * 构造**同一套**阈值组 ⇒ 两侧档界永远一致 (不会各算一套).
     */
    public static int suggestGenerationCount(int maxCount, double mspt, Thresholds t) {
        if (maxCount <= 0) return 0;
        if (mspt >= t.emergencyMspt) return 0;
        return (int) Math.round(maxCount * loadFactor(mspt, t));
    }

    /** 实例: 用本控制器共享的生效 MSPT + 本实例阈值组 */
    public int suggestGenerationCount(int maxCount) {
        return suggestGenerationCount(maxCount, getEffectiveMspt(), thresholds);
    }

    // ===== 票侧 (SectorBudgetController) =====

    /**
     * 用共享生效 MSPT 推导扇形 ticket 预算 (带滞回).
     *
     * @param maxBudget 硬上限 (ChunkPilotConfig.maxSectorTickets)
     * @return [0, maxBudget] 的当前预算
     */
    public int suggestBudget(int maxBudget) {
        return suggestBudgetAt(getEffectiveMspt(), maxBudget);
    }

    /**
     * 用**指定** mspt 走同一条滞回逻辑 (诊断与单测用; 滞回状态仍落在本实例上).
     */
    public int suggestBudgetAt(double mspt, int maxBudget) {
        if (maxBudget <= 0) return 0;
        int tier = decideTier(mspt);
        hystTier = tier;
        return budgetForTier(tier, mspt, maxBudget);
    }

    /**
     * **只读**预测: 用当前滞回状态算"若此刻更新会得到多少预算", 但**不推进**状态。
     *
     * <p>诊断用 —— 扇形预算由玩家更新路径推进 (ChunkLoadOptimizer.onPlayerChunkUpdate →
     * SectorBudgetController.update), 所以在没有玩家更新时 {@code getCurrentBudget} 是**滞后的**;
     * 把"存储值"和"此刻应得值"一起打出来, 才不会出现"看见 80、实际判定 0"的误读。
     */
    public int peekBudget(double mspt, int maxBudget) {
        if (maxBudget <= 0) return 0;
        int plain = plainTier(mspt);
        int tier;
        if (hystTier < 0 || plain <= hystTier) {
            tier = plain;
        } else {
            double exitBoundary = riseBoundary(hystTier) - hysteresisFor(hystTier);
            tier = (mspt < exitBoundary) ? plain : hystTier;
        }
        return budgetForTier(tier, mspt, maxBudget);
    }

    /** 推进滞回状态的档位判定 */
    private int decideTier(double mspt) {
        int plain = plainTier(mspt);
        if (hystTier < 0 || plain <= hystTier) {
            return plain;                      // 首次 / 负载升高: 立即降档, 不延迟
        }
        double exitBoundary = riseBoundary(hystTier) - hysteresisFor(hystTier);
        return (mspt < exitBoundary) ? plain : hystTier;   // 回落: 必须低于降档界才升档
    }

    /** 档位 → 预算 (含"高负载不被保底顶回"规则) */
    private int budgetForTier(int tier, double mspt, int maxBudget) {
        double ratio = switch (tier) {
            case 0 -> 0.0;     // 紧急: 完全停手
            case 1 -> 0.2;     // 高负载: 20%
            case 2 -> 0.4;     // 中: 40%
            case 3 -> 0.6;     // 低: 60%
            case 4 -> 0.8;     // 很低: 80%
            default -> 1.0;    // 健康: 100%
        };
        int target = (int) Math.round(maxBudget * ratio);
        // 保底只在负载未进入"需要减量"档位时生效, 防止把降档顶回去
        if (mspt < thresholds.mid) {
            int minBudget = Math.max(1, (int) Math.round(maxBudget * 0.2));
            target = Math.max(minBudget, target);
        }
        return Math.max(0, Math.min(maxBudget, target));
    }

    /** 档位 0=紧急(0%) 1=高(20%) 2=中(40%) 3=低(60%) 4=很低(80%) 5=健康(100%); -1=未判定 */
    public int getHysteresisTier() { return hystTier; }

    /** 档位名 (诊断用) */
    public String getTierName() {
        return switch (hystTier) {
            case 0 -> "stop0%";
            case 1 -> "high20%";
            case 2 -> "mid40%";
            case 3 -> "low60%";
            case 4 -> "verylow80%";
            case 5 -> "healthy100%";
            default -> "n/a";
        };
    }

    // ===== 档界 (内部) =====

    /** 无滞回档位: 0=紧急 .. 5=健康 */
    private int plainTier(double mspt) {
        if (mspt >= thresholds.emergencyMspt) return 0;
        if (mspt >= thresholds.high) return 1;
        if (mspt >= thresholds.mid) return 2;
        if (mspt >= thresholds.low) return 3;
        if (mspt >= thresholds.veryLow) return 4;
        return 5;
    }

    /** 档位 t 的**升档界** (t=0..4): 进入该档所需的最小 mspt */
    private double riseBoundary(int tier) {
        return switch (tier) {
            case 0 -> thresholds.emergencyMspt;
            case 1 -> thresholds.high;
            case 2 -> thresholds.mid;
            case 3 -> thresholds.low;
            default -> thresholds.veryLow;
        };
    }

    private double hysteresisFor(int tier) {
        return tier == 0 ? EMERGENCY_HYSTERESIS_MS : HYSTERESIS_MS;
    }
}
