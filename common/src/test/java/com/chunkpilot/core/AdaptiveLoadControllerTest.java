package com.chunkpilot.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0.5 AdaptiveLoadControllerTest — 共享负载自适应控制器 (v0.10 重构).
 *
 * 挡 (用户 2026-08-27 评审 + 落地):
 *   1. 票侧预算在高负载档位必须真的降, 不能被保底下限顶回去 (旧版自废武功).
 *   2. 生成侧按 loadFactor 连续映射, 高负载可降到 0 (紧急停手).
 *   3. MSPT 不对称 EMA: 上升快(响应生成爆炸), 下降慢(避免抖动).
 */
class AdaptiveLoadControllerTest {

    @Test
    void 紧急mspt_生成与预算都归零() {
        AdaptiveLoadController c = new AdaptiveLoadController();
        c.sample(100.0);
        assertEquals(0, c.suggestGenerationCount(4));
        assertEquals(0, c.suggestBudget(100));
    }

    @Test
    void 健康mspt_生成满额预算满额() {
        AdaptiveLoadController c = new AdaptiveLoadController();
        c.sample(10.0);
        assertEquals(4, c.suggestGenerationCount(4));
        assertEquals(100, c.suggestBudget(100));
    }

    @Test
    void 高负载档位_预算真正下降不被保底顶回() {
        AdaptiveLoadController c = new AdaptiveLoadController();
        // 平滑到 ~45ms (高负载): 预算应降到 20% 而不是被保底抬回
        for (int i = 0; i < 50; i++) c.sample(45.0);
        int budget = c.suggestBudget(100);
        assertEquals(20, budget,
            "mspt≈45 (高负载) 预算应=20%×100=20, 不能被保底顶回 (实际=" + budget + ")");
    }

    @Test
    void 中负载_预算40不保底() {
        AdaptiveLoadController c = new AdaptiveLoadController();
        for (int i = 0; i < 50; i++) c.sample(42.0);
        assertEquals(40, c.suggestBudget(100));
    }

    @Test
    void 低负载_保底生效防止饿死() {
        AdaptiveLoadController c = new AdaptiveLoadController();
        for (int i = 0; i < 50; i++) c.sample(36.0);
        // mspt 36 (低): 60%×100=60, 保底 20 不干扰
        assertEquals(60, c.suggestBudget(100));
    }

    @Test
    void 不对称EMA_上升快下降慢() {
        AdaptiveLoadController c = new AdaptiveLoadController();
        c.sample(10.0); // 初始化到 10
        double up1 = c.sample(45.0);   // 一次大幅升高
        double up2 = c.sample(45.0);
        double rise = up2 - up1;

        // 重置为高值, 测试下降慢
        AdaptiveLoadController d = new AdaptiveLoadController();
        d.sample(45.0);
        double down1 = d.sample(10.0); // 一次大幅降低
        double down2 = d.sample(10.0);
        double fall = Math.abs(down2 - down1);

        assertTrue(rise > fall,
            "上升应快于下降 (rise=" + rise + " fall=" + fall + ")");
    }

    @Test
    void 生成侧连续映射_负载越低生成越多() {
        // 不经过 EMA, 直接用静态方法验证连续映射
        assertEquals(4, AdaptiveLoadController.suggestGenerationCount(4, 30.0));
        assertEquals(3, AdaptiveLoadController.suggestGenerationCount(4, 35.0));
        assertEquals(1, AdaptiveLoadController.suggestGenerationCount(4, 40.0));
        assertEquals(0, AdaptiveLoadController.suggestGenerationCount(4, 45.0));
        assertEquals(0, AdaptiveLoadController.suggestGenerationCount(4, 60.0));
    }

    // ================== 1.0.1 新增 ==================

    /**
     * O2/O7: **默认 = 现状** 必须是"逐位等价", 不是"约等于".
     * 出厂 (targetMspt=35, emergencyMspt=50) 必须精确复现 1.0.0 的硬编码字面量 30/35/40/45/50.
     */
    @Test
    void 默认锚与1_0_0逐位等价() {
        AdaptiveLoadController.Thresholds t = AdaptiveLoadController.Thresholds.defaults();
        assertEquals(30.0, t.veryLow);
        assertEquals(35.0, t.low);
        assertEquals(40.0, t.mid);
        assertEquals(45.0, t.high);
        assertEquals(50.0, t.emergencyMspt);
        // 显式传入出厂配置也必须落在同一组数上 (configure 走的是同一条路)
        AdaptiveLoadController.Thresholds t2 = AdaptiveLoadController.Thresholds.of(35.0, 50.0);
        assertEquals(t.veryLow, t2.veryLow);
        assertEquals(t.low, t2.low);
        assertEquals(t.mid, t2.mid);
        assertEquals(t.high, t2.high);
        assertEquals(t.emergencyMspt, t2.emergencyMspt);
        // 出厂配置下 configure 不应产生任何告警
        assertTrue(new AdaptiveLoadController().configure(35.0, 50.0, 0.5, 0.05, 50).isEmpty());
    }

    @Test
    void 配置targetMspt_档界整体平移且生成与票侧同源() {
        AdaptiveLoadController c = new AdaptiveLoadController();
        assertTrue(c.configure(25.0, 40.0, 0.5, 0.05, 50).isEmpty());
        AdaptiveLoadController.Thresholds t = c.getThresholds();
        assertEquals(20.0, t.veryLow);
        assertEquals(25.0, t.low);
        assertEquals(30.0, t.mid);
        assertEquals(35.0, t.high);
        assertEquals(40.0, t.emergencyMspt);

        // 票侧行为: mspt=30 在新锚下是"中"档 (40%), 旧锚下是"很低" (80%)
        assertEquals(40, c.suggestBudgetAt(30.0, 100));
        // 生成侧必须用**同一套**阈值组: 40 >= emergency(40) ⇒ 归零 (旧锚下 40ms 还有 1)
        assertEquals(0, AdaptiveLoadController.suggestGenerationCount(4, 40.0, t));
        assertEquals(1, AdaptiveLoadController.suggestGenerationCount(4, 40.0));  // 旧默认锚不变
    }

    @Test
    void 配置非法值_回落默认并逐条告警() {
        AdaptiveLoadController c = new AdaptiveLoadController();
        java.util.List<String> w = c.configure(Double.NaN, 45.0, 2.0, -1.0, 50);
        AdaptiveLoadController.Thresholds t = c.getThresholds();
        assertEquals(AdaptiveLoadController.DEFAULT_TARGET_MSPT, t.targetMspt);
        assertEquals(AdaptiveLoadController.DEFAULT_EMERGENCY_MSPT, t.emergencyMspt);
        assertEquals(AdaptiveLoadController.DEFAULT_ALPHA_RISE, c.getAlphaRise());
        assertEquals(AdaptiveLoadController.DEFAULT_ALPHA_FALL, c.getAlphaFall());
        assertEquals(4, w.size(), "应逐条告警: targetMspt / emergencyMspt(<=high) / alphaRise / alphaFall, 实际=" + w);

        // emergencyMspt > disableMspt: 不夹取 (夹取会把 emergency 压到 high 之下 ⇒ 档界倒置), 只告警
        AdaptiveLoadController d = new AdaptiveLoadController();
        java.util.List<String> w2 = d.configure(35.0, 50.0, 0.5, 0.05, 40);
        assertEquals(1, w2.size(), "应提示 emergency > disableMspt, 实际=" + w2);
        assertEquals(50.0, d.getThresholds().emergencyMspt, "不得为迎合 disableMspt 而压坏档界");
    }

    /** D: 服务器第 1 个 tick 的 getAverageTickTimeNanos() = 0/1 = 0.0ms, 不能拿它初始化. */
    @Test
    void 首个采样为零时跳过_不用零初始化() {
        AdaptiveLoadController c = new AdaptiveLoadController();
        assertEquals(0.0, c.sample(0.0), 0.0);
        assertEquals(0.0, c.getSmoothedMspt(), 0.0);
        // 第一个**正**样本直接初始化 (若被 0 初始化过, 这里会变成 8*0.5 = 4.0)
        assertEquals(8.0, c.sample(8.0), 0.0);
    }

    /** B: 门控 —— quick 越过紧急档后, 生成侧与票侧必须**同时**归零 (紧急归零这条约束才真兑现). */
    @Test
    void 紧急门控_两侧同时归零且带滞回() {
        AdaptiveLoadController c = new AdaptiveLoadController();
        c.configure(35.0, 50.0, 0.5, 0.05, 50);
        c.sample(12.0, 11.0);
        assertFalse(c.isGateLatched());
        assertEquals(4, c.suggestGenerationCount(4));
        assertEquals(100, c.suggestBudget(100));

        c.sample(12.0, 50.5);
        assertTrue(c.isGateLatched(), "quick=50.5 应触发紧急门控");
        assertEquals(50.0, c.getEffectiveMspt(), 0.0,
            "门控生效时有效值直接饱和到 emergency 档 (不是 max(smoothed,quick), sample() 仍返回平滑值)");
        assertEquals(0, c.suggestGenerationCount(4));
        assertEquals(0, c.suggestBudget(100));

        // 滞回: quick 落到 46~49 之间仍保持 (否则会在 50 界上逐 tick 开/关)
        c.sample(12.0, 47.0);
        assertTrue(c.isGateLatched());
        assertEquals(0, c.suggestBudget(100));
        // 跌到 emergency − 5 以下才解除, 恢复成平滑值
        c.sample(12.0, 44.9);
        assertFalse(c.isGateLatched());
        assertEquals(c.getSmoothedMspt(), c.getEffectiveMspt(), 0.0);
        assertTrue(c.suggestBudget(100) > 0);
        assertEquals(1, c.getGateActivations());
    }

    /** B: 平台没有 quick 信号 (1.20.1 等) ⇒ 门控恒不生效, 行为与 1.0.0 逐位相同. */
    @Test
    void 无quick信号平台_门控不生效且逐位等同1_0_0() {
        AdaptiveLoadController a = new AdaptiveLoadController();
        AdaptiveLoadController b = new AdaptiveLoadController();
        double[] raws = {8.0, 9.0, 45.0, 60.0, 55.0, 20.0, 9.0, 9.0};
        for (double r : raws) {
            assertEquals(a.sample(r), b.sample(r, -1.0), 0.0);
            assertEquals(a.getEffectiveMspt(), b.getEffectiveMspt(), 0.0);
        }
        assertFalse(b.isGateLatched());
    }

    /**
     * B 的关键回归: 门控期间有效值必须**恒为** emergency ⇒ 档位不随 quick 抖动翻转.
     * (被否掉的写法 eff = max(smoothed, quick) 会把 quick 的抖动注入共享档位判定,
     *  实测在 50±0.5 抖动下把档位翻转从 2 次抬到 7 次 —— 与 O3 滞回的目标直接对冲.)
     */
    @Test
    void 门控不把quick抖动注入共享档位() {
        AdaptiveLoadController c = new AdaptiveLoadController();
        c.configure(35.0, 50.0, 0.5, 0.05, 50);
        c.sample(12.0, 12.0);
        String prev = null;
        int flips = 0;
        for (int i = 0; i < 60; i++) {
            double quick = 50.0 + (i % 2 == 0 ? 0.5 : -0.5);
            c.sample(12.0, quick);
            c.suggestBudget(100);
            String tier = c.getTierName();
            if (prev != null && !tier.equals(prev)) flips++;
            prev = tier;
        }
        assertEquals(0, flips, "门控期间档位不得随 quick 抖动翻转 (实际 " + flips + " 次)");
        assertEquals("stop0%", c.getTierName());
    }

    /** C: 票侧滞回 —— 跨档界的稳态抖动不再让预算逐 tick 跳 (80↔60). */
    @Test
    void 票侧滞回_跨档界不再反复跳() {
        AdaptiveLoadController c = new AdaptiveLoadController();
        c.configure(35.0, 50.0, 0.5, 0.05, 50);
        int prev = -1;
        int flips = 0;
        for (int i = 0; i < 200; i++) {
            double mspt = (i % 2 == 0) ? 35.4 : 34.6;   // 正好骑在 low(35) 界上 ±0.4
            int b = c.suggestBudgetAt(mspt, 100);
            if (prev >= 0 && b != prev) flips++;
            prev = b;
        }
        assertEquals(0, flips, "滞回应让 80↔60 不再跳 (实际跳 " + flips + " 次)");
    }

    /** C: 紧急档的滞回带必须更宽 (进 >= emergency, 出 < emergency − 5). */
    @Test
    void 紧急档滞回带更宽() {
        AdaptiveLoadController c = new AdaptiveLoadController();
        assertEquals(0, c.suggestBudgetAt(50.0, 100));    // 进: >= 50
        assertEquals(0, c.suggestBudgetAt(46.0, 100));    // 带内: 仍归零
        assertEquals(40, c.suggestBudgetAt(44.0, 100));   // < 45 才升档
        // 高负载立即降档不受滞回延迟
        assertEquals(0, c.suggestBudgetAt(50.0, 100));
    }

    /**
     * C: 滞回**只**在"负载回落"方向生效 —— 降档 (负载升高) 立即执行, 不延迟;
     * 且首次判定无历史 ⇒ 按升档界直接判定. 每一步结果都与 1.0.0 的字面量档位一致.
     */
    @Test
    void 降档不延迟_逐步结果与1_0_0字面量一致() {
        AdaptiveLoadController c = new AdaptiveLoadController();
        assertEquals(60, c.suggestBudgetAt(35.0, 100));   // 恰好 35 ⇒ 低档 60% (旧行为)
        assertEquals(20, c.suggestBudgetAt(45.0, 100));
        assertEquals(40, c.suggestBudgetAt(40.0, 100));
        assertEquals(80, c.suggestBudgetAt(30.0, 100));
        assertEquals(0, c.suggestBudgetAt(50.0, 100));
        assertEquals(100, c.suggestBudgetAt(29.9, 100));
    }
}
