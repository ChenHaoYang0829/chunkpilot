package com.chunkpilot.core;

import com.chunkpilot.config.ChunkPilotConfig;
import com.chunkpilot.generation.FakePlatform;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 1.0.1 (O5) 运行期可观测 + 配置注入接线.
 *
 * <p>要点: 断言的是**运行期输出**与**行为**, 不是"源码里 grep 到了那行字符串" ——
 * 后者正是本项目栽过三次的"改了没看见".
 */
class AdaptiveDiagnosticsTest {

    private static final String[] REQUIRED_FIELDS = {
        "smoothedMspt=", "effectiveMspt=", "quickMs=", "gate=", "gateActivations=",
        "loadFactor=", "tier=", "genBudget=", "sectorBudget=", "cpBusy=", "thresholds={",
    };

    @Test
    void 快照包含验收脚本要断言的字段与数值() {
        AdaptiveLoadController ctl = new AdaptiveLoadController();
        ctl.sample(12.0, 11.0);
        String s = ChunkPilotCommand.adaptiveSnapshot(ctl, 100, 100, 4, true, 0.5);
        for (String f : REQUIRED_FIELDS) {
            assertTrue(s.contains(f), "快照缺少字段 " + f + " -> " + s);
        }
        assertTrue(s.contains("genBudget=4/4"), s);
        assertTrue(s.contains("sectorBudget=100/100"), s);
        assertTrue(s.contains("sectorBudgetNow=100/100"), s);
        assertTrue(s.contains("cpBusy=true(0.50)"), s);
        assertTrue(s.contains("gate=off"), s);
    }

    /** O5: 快照里的"此刻应得预算"是只读预测, 且与真正 update 的结果一致. */
    @Test
    void 快照预测预算与真实更新一致且不改状态() {
        AdaptiveLoadController ctl = new AdaptiveLoadController();
        ctl.sample(42.0, -1.0);                       // 中档 40%
        int before = ctl.getHysteresisTier();
        int peek = ctl.peekBudget(ctl.getEffectiveMspt(), 100);
        assertEquals(before, ctl.getHysteresisTier(), "peekBudget 不得推进滞回状态");
        assertEquals(peek, ctl.suggestBudget(100), "预测值必须等于真实更新后的值");
        assertEquals(40, peek);
    }

    /** O5 的探针必须是**只读**的: 打一次快照不能推进票侧滞回状态. */
    @Test
    void 快照是只读的不扰动控制状态() {
        AdaptiveLoadController ctl = new AdaptiveLoadController();
        ctl.sample(12.0, -1.0);
        ctl.suggestBudget(100);
        int tierBefore = ctl.getHysteresisTier();
        double smoothedBefore = ctl.getSmoothedMspt();

        assertNotNull(ChunkPilotCommand.adaptiveSnapshot(ctl, 100, 100, 4, false, 0.0));

        assertEquals(tierBefore, ctl.getHysteresisTier(), "快照不得改动票侧滞回状态");
        assertEquals(smoothedBefore, ctl.getSmoothedMspt(), 0.0);
    }

    @Test
    void 门控生效时快照报告gate与两侧归零() {
        AdaptiveLoadController ctl = new AdaptiveLoadController();
        ctl.configure(35.0, 50.0, 0.5, 0.05, 50);
        assertTrue(ctl.sample(12.0, 50.5) >= 0.0);
        String s = ChunkPilotCommand.adaptiveSnapshot(ctl, 0, 100, 4, false, 0.0);
        assertTrue(s.contains("gate=ON"), s);
        assertTrue(s.contains("effectiveMspt=50.00"), s);
        assertTrue(s.contains("genBudget=0/4"), s);
        assertTrue(s.contains("sectorBudget=0/100"), s);
    }

    /**
     * 配置注入接线: [adaptive]/[generation] 的键必须真的进到共享控制器, 且
     * adaptive.quickGateEnabled 真的决定要不要读平台的 quick 信号.
     */
    @Test
    void 优化器把配置注入控制器且quick门控开关被读() {
        ChunkPilotConfig cfg = new ChunkPilotConfig();
        cfg.generation.targetMspt = 25.0;
        cfg.adaptive.emergencyMspt = 40.0;
        FakePlatform p = new FakePlatform();
        p.setMspt(12.0);
        p.setQuickMs(41.0);          // >= emergency(40) ⇒ 应触发门控

        ChunkLoadOptimizer opt = new ChunkLoadOptimizer(cfg, p);
        assertEquals(20.0, opt.getLoadController().getThresholds().veryLow, 0.0, "锚应来自 targetMspt=25");
        assertEquals(40.0, opt.getLoadController().getThresholds().emergencyMspt, 0.0);
        opt.onServerTick();
        assertTrue(opt.getLoadController().isGateLatched(), "quick=41 >= emergency=40 ⇒ 门控生效");
        // 扇形预算由玩家更新路径推进 (ChunkLoadOptimizer.onPlayerChunkUpdate → budgetController.update)
        opt.getBudgetController().update(cfg.maxSectorTickets);
        assertEquals(0, opt.getBudgetController().getCurrentBudget(cfg.maxSectorTickets));

        // adaptive.quickGateEnabled=false ⇒ 同一个平台也不再门控 (键真的被读)
        cfg.adaptive.quickGateEnabled = false;
        ChunkLoadOptimizer opt2 = new ChunkLoadOptimizer(cfg, p);
        opt2.onServerTick();
        assertFalse(opt2.getLoadController().isGateLatched());
        assertTrue(opt2.getBudgetController().getCurrentBudget(cfg.maxSectorTickets) > 0);

        // 热重载: updateConfig 必须重新注入
        cfg.adaptive.quickGateEnabled = true;
        cfg.generation.targetMspt = 30.0;
        opt2.updateConfig(cfg);
        assertEquals(25.0, opt2.getLoadController().getThresholds().veryLow, 0.0);
    }

    /** O4 观测: cpBusy 必须有真实来源 (生成队列/在途/本 tick 请求/扇形票), 且占比可查. */
    @Test
    void cpBusy信号被计算出来() {
        ChunkPilotConfig cfg = new ChunkPilotConfig();
        FakePlatform p = new FakePlatform();
        p.setMspt(12.0);
        ChunkLoadOptimizer opt = new ChunkLoadOptimizer(cfg, p);
        opt.onServerTick();
        // 无玩家/无队列 ⇒ 不忙
        assertFalse(opt.isCpBusy());
        assertEquals(0.0, opt.getCpBusyRatio(), 0.0);
        // 多打几次 tick 后占比仍可查 (0 采样时为 0, 不是 NaN)
        for (int i = 0; i < 10; i++) opt.onServerTick();
        assertTrue(opt.getCpBusyRatio() >= 0.0 && opt.getCpBusyRatio() <= 1.0);
    }
}
