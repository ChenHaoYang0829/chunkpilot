package com.chunkpilot.config;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 1.0.1 (O2/O7): [adaptive] 与两个"解析了却零消费"的角度键.
 *
 * <p>本项目栽过三次同一个坑 ("mixin 写了没注册 / 配置键被解析但从不被读 / 口径不标注"),
 * 所以这里不只断言"解析到了", 而是断言**行为真的跟着变**:
 * <ul>
 *   <li>[adaptive] 四键 → AdaptiveLoadController 的档界 / EMA 系数 / 门控开关;</li>
 *   <li>generation.sectorAngleBaseDeg / sectorAngleMaxDeg → DeadlineGenerationSorter 的扇形半角
 *       (此前它们只被解析 + 被 /chunkpilot config 显示, 排序器用的是自己的硬编码 60/90).</li>
 * </ul>
 */
class AdaptiveConfigKeysTest {

    private static ChunkPilotConfig load(String toml) throws IOException {
        Path tmp = Files.createTempFile("chunkpilot-adaptive", ".toml");
        Files.writeString(tmp, toml);
        try {
            ChunkPilotConfig cfg = new ChunkPilotConfig();
            ConfigLoader.loadFromToml(cfg, tmp);
            return cfg;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Test
    void adaptive四键被解析() throws IOException {
        ChunkPilotConfig cfg = load("""
            [adaptive]
            emergencyMspt = 48.5
            alphaRise = 0.9
            alphaFall = 0.4
            quickGateEnabled = false
            """);
        assertEquals(48.5, cfg.adaptive.emergencyMspt, 0.0);
        assertEquals(0.9, cfg.adaptive.alphaRise, 0.0);
        assertEquals(0.4, cfg.adaptive.alphaFall, 0.0);
        assertFalse(cfg.adaptive.quickGateEnabled);
    }

    /** 键**被读**的行为证明: 配置值直接改变共享控制器的档界与 EMA 系数. */
    @Test
    void adaptive键改变控制器行为() throws IOException {
        ChunkPilotConfig cfg = load("""
            [generation]
            targetMspt = 30.0
            [adaptive]
            emergencyMspt = 45.0
            alphaRise = 0.9
            alphaFall = 0.1
            """);
        var ctl = new com.chunkpilot.core.AdaptiveLoadController();
        var warnings = ctl.configure(cfg.generation.targetMspt, cfg.adaptive.emergencyMspt,
            cfg.adaptive.alphaRise, cfg.adaptive.alphaFall, cfg.disableMspt);
        assertTrue(warnings.isEmpty(), "30/45 是合法组合, 不该告警: " + warnings);

        // 锚平移: 30 + {−5,0,+5,+10}
        assertEquals(25.0, ctl.getThresholds().veryLow, 0.0);
        assertEquals(30.0, ctl.getThresholds().low, 0.0);
        assertEquals(35.0, ctl.getThresholds().mid, 0.0);
        assertEquals(40.0, ctl.getThresholds().high, 0.0);
        assertEquals(45.0, ctl.getThresholds().emergencyMspt, 0.0);

        // 行为 1: 紧急档跟着配置走 —— 新配置下 high=40 / emergency=45
        //   (出厂锚下 45ms 是"高负载 20%"; 新锚下 45ms 已经归零)
        assertEquals(0, ctl.suggestBudgetAt(45.0, 100));
        assertEquals(0, ctl.suggestBudgetAt(44.0, 100), "紧急档滞回带内 (45−5=40) 仍应归零");
        assertEquals(40, ctl.suggestBudgetAt(39.9, 100), "跌破 40 才升档");
        // 行为 2: alphaRise=0.9 —— 首次 10ms, 再喂 20ms ⇒ 10 + (20−10)*0.9 = 19
        assertEquals(10.0, ctl.sample(10.0, -1.0), 1e-9);
        assertEquals(19.0, ctl.sample(20.0, -1.0), 1e-9);
        assertEquals(0.9, ctl.getAlphaRise(), 0.0);
    }

    /**
     * O6: 角度键接线后, 扇形半角真的由 generation.sectorAngleBaseDeg / MaxDeg 决定.
     * 用"同一路径 + 不同半角"断言候选集确实不同 (不是只断言配置字段被赋值).
     */
    @Test
    void 角度键真正决定扇形半角() {
        // 沿 +X 直飞 (瞬时方向 == 平滑方向 ⇒ deviation = 0 ⇒ theta 恰为 baseAngle)
        java.util.List<int[]> wide = com.chunkpilot.generation.DeadlineGenerationSorter.sortByDeadline(
            0, 0, 30.0, 1.0, 0.0, 1.0, 0.0, 16, 3.0, 0.5, Integer.MAX_VALUE, 90.0, 90.0);
        java.util.List<int[]> narrow = com.chunkpilot.generation.DeadlineGenerationSorter.sortByDeadline(
            0, 0, 30.0, 1.0, 0.0, 1.0, 0.0, 16, 3.0, 0.5, Integer.MAX_VALUE, 30.0, 30.0);

        assertFalse(wide.isEmpty(), "90° 扇形不该一个候选都没有");
        assertFalse(narrow.isEmpty(), "30° 扇形不该一个候选都没有");
        assertTrue(wide.size() > narrow.size(),
            "半角越大候选越多 (wide=" + wide.size() + " narrow=" + narrow.size() + ")");
        // 窄扇形的候选必须被宽扇形包含 (同一个扫描器, 只是角度更小)
        var wideSet = new java.util.HashSet<String>();
        for (int[] c : wide) wideSet.add(c[0] + "," + c[1]);
        for (int[] c : narrow) {
            assertTrue(wideSet.contains(c[0] + "," + c[1]), "窄扇形候选 " + c[0] + "," + c[1] + " 不在宽扇形里");
        }
        // 非法值回落常量 (60), 不抛异常
        assertFalse(com.chunkpilot.generation.DeadlineGenerationSorter
            .sortByDeadline(0, 0, 30.0, 1.0, 0.0, 1.0, 0.0, 16, 3.0, 0.5, 8,
                Double.NaN, -5.0).isEmpty());
    }
}
