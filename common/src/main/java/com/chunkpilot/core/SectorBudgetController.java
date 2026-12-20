package com.chunkpilot.core;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * P2: 扇形加载自适应预算控制器
 *
 * v0.10 重构 (2026-08-27): 自适应逻辑下沉到共享 {@link AdaptiveLoadController}.
 *   - 预算档位 / 保底逻辑 / MSPT 平滑全部由共享控制器负责,
 *     与生成侧 (GenerationScheduler) 共享同一个**生效** MSPT, 不再各自独立采样.
 *   - 修掉旧版 "保底下限把高负载降档顶回 40" 的自废武功 (见 AdaptiveLoadController.suggestBudget).
 *
 * 1.0.1: **删除 P3 持久化** (config/chunkpilot/runtime_state.toml). 理由:
 *   - 恢复值只影响第一次 update() 之前的那次 getCurrentBudget —— 之后立刻被按 MSPT 推出来的
 *     档位替换 ⇒ 对行为实质无影响 (机制细节见内部设计评审记录);
 *   - 真 bug: loadFromDisk() 把 `sector_budget = 0` 当"无状态" (0 恰恰是"紧急停手"档) ⇒ 上次被压到 0
 *     的状态无法恢复; 实测状态文件里确实出现过 0;
 *   - 注释写 "median(...)" 而实现是加权算术平均, 名不符实;
 *   - 状态文件路径是相对 CWD 的 `config/chunkpilot/runtime_state.toml` 且**没有实例 id** ⇒
 *     同机多实例互相覆盖.
 *   本项目既有硬规则: **未生效的机制不进产物**.
 *
 * 本类现在只负责: 持有当前预算状态 (由共享控制器驱动).
 *
 * 关键参数 (由 AdaptiveLoadController 分档, 1.0.1 起档界以 targetMspt 为锚):
 *   initialBudget: 80
 *   紧急档: adaptive.emergencyMspt (默认 50ms) → 预算归 0
 *   档位 (默认锚 target=35): 高 45 / 中 40 / 低 35 / 很低 30 → 预算 20% / 40% / 60% / 80% / 100%
 */
public final class SectorBudgetController {

    /** 初始预算 (与 1.0.0 的"无状态文件"路径逐位相同) */
    private static final int INITIAL_BUDGET = 80;

    // 当前预算 (自适应, 由共享控制器驱动)
    private final AtomicInteger currentBudget = new AtomicInteger(INITIAL_BUDGET);

    /** 共享负载自适应控制器 (生成侧与票侧共用) */
    private final AdaptiveLoadController loadController;

    public SectorBudgetController(AdaptiveLoadController loadController) {
        this.loadController = loadController;
    }

    /**
     * 根据共享控制器 (当前**生效** MSPT, 含紧急门控) 更新预算.
     *
     * @param maxBudget 来自 config.maxSectorTickets 的硬上限
     */
    public void update(int maxBudget) {
        int targetBudget = loadController.suggestBudget(maxBudget);
        if (targetBudget != currentBudget.get()) {
            currentBudget.set(targetBudget);
        }
    }

    /**
     * 获取当前预算
     */
    public int getCurrentBudget(int maxBudget) {
        int b = currentBudget.get();
        return Math.min(b, maxBudget);
    }

    /** 当前预算的原始值 (诊断用; 不做上限裁剪) */
    public int getRawBudget() {
        return currentBudget.get();
    }
}
