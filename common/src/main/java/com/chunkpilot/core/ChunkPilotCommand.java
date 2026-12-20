package com.chunkpilot.core;

import com.chunkpilot.ChunkPilot;
import com.chunkpilot.config.ChunkPilotConfig;
import com.chunkpilot.i18n.I18n;
import com.chunkpilot.platform.PlatformAbstraction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.UUID;

/**
 * /chunkpilot 命令的业务逻辑
 * 平台侧负责注册命令并转发参数到本类
 *
 * 子命令:
 *   - status                       查看 ChunkPilot 当前状态
 *   - reload [player]              立刻重载某玩家（或自己）周边 view_distance 个区块
 *   - reload config                热重载配置文件
 *   - config show                  显示当前配置关键值
 *   - player [name]                查看某玩家加载详情
 *   - net [name]                   查看玩家网络统计
 *   - gen [queue|stats]            生成器状态
 *   - send [status]                发送排序器状态
 *   - probe [x z]                  只读区块探针（不加载区块）
 *   - diagnose                     服务器体检
 *   - lang [auto|en_us|zh_cn]      查看 / 切换输出语言
 *   - debug                        切换 debug 日志
 *   - help                         显示帮助
 *
 * ============================ v0.11.7 i18n ============================
 * 本类**所有面向人的输出**都走 {@link I18n}，不再有硬编码文案。
 *   - 玩家执行的命令 → `I18n.trFor(executorId, key, args)`: 自动用**该玩家客户端的语言**，
 *     控制台执行则用全局语言（默认 en_us）。
 *   - 控制台 / RCON → 全局语言。
 *   - 参数名 (enabled / view / v_min …) 故意**不翻译** —— 它们是 `chunkpilot.toml` 里的键名,
 *     翻译反而会让管理员对不上配置；翻译的是标题、说明、建议这些"人话"。
 */
public class ChunkPilotCommand {

    private static final Logger LOG = LoggerFactory.getLogger("ChunkPilotCommand");

    /** 翻译后的命令前缀 (含 § 颜色码). 每次读取, 支持运行时切语言。 */
    public static String prefix() {
        return I18n.tr("chunkpilot.prefix");
    }

    // ================= v0.11.9 权限策略 (集中在一处, Fabric/NeoForge 共用) =================
    //
    // 规则 (用户 2026-09-20 拍板):
    //   * 只要一个子命令能拿到"原版客户端拿不到的数据", 就必须 OP。
    //   * level 0 可用的只有: help / debug 之外的那些明确无害的 —— 见下表。
    //
    // 为什么策略放在这里而不是只靠 Brigadier `requires`:
    //   Brigadier 的 requires 挂在**节点**上, 而根节点 `chunkpilot` 必须保持 0
    //   (否则连 `/chunkpilot help` 都进不来), 于是 `/chunkpilot`(无参→status) 会绕过限制。
    //   平台层把命令源的权限等级传进来, 这里统一判定 ⇒ 无参路径也堵住了。
    //
    // 平台层仍需**同时**设置 requires: 这样非 OP 在 Tab 补全里根本看不到无权子命令。

    /** 所有人都能用 */
    public static final int PERM_ALL = 0;
    /** OP */
    public static final int PERM_OP = 2;
    /** 服主 / 服务器管理 (改服务端配置、调试) */
    public static final int PERM_OWNER = 4;

    /**
     * 该子命令(含参数形态)需要的权限等级。
     *
     *   help                       0   (纯静态文本)
     *   status                     0   (已剔除 tickets/mixinCalls/overrideCalls/providers)
     *   lang (查看)                0
     *   lang <code>                2   (全局切换, 影响所有人)
     *   reload                     0   (只重载**自己**的票)
     *   reload <player>            4   (动别人)
     *   reload config / config *   4
     *   net                        0   (只看自己)
     *   net <player>               4   (看别人的收发字节/ping)
     *   player                     2
     *   gen / send / probe         2
     *   diagnose                   0   (非 OP 只显示自己那一行; OP 显示全部)
     *   debug                      4
     */
    public static int requiredLevel(String[] args) {
        return requiredLevel(null, null, args);
    }

    /**
     * @param execName 命令执行者的名字 (玩家名), 用于"reload 自己的名字也算重载自己"的判断;
     *                 null = 未知 (按最小权限处理)
     */
    public static int requiredLevel(UUID executorId, String execName, String[] args) {
        if (args == null || args.length == 0) return PERM_ALL;   // 无参 = status
        switch (args[0].toLowerCase()) {
            case "help":
                return PERM_ALL;
            case "status":
                return PERM_ALL;
            case "lang":
            case "language":
                return args.length >= 2 ? PERM_OP : PERM_ALL;
            case "reload":
                if (args.length <= 1) return PERM_ALL;                       // 重载自己
                if ("config".equalsIgnoreCase(args[1])) return PERM_OWNER;   // 重载服务端配置
                // 显式写出自己的名字 = 重载自己, 同样 0 级 (用户口径: "重载自己=0, 重载别人=4")
                if (execName != null && execName.equalsIgnoreCase(args[1])) return PERM_ALL;
                return PERM_OWNER;                                           // 重载别人
            case "config":
                return PERM_OWNER;
            case "net":
                return args.length >= 2 ? PERM_OWNER : PERM_ALL;             // 只看自己 = 0
            case "player":
                return PERM_OP;
            case "gen":
            case "send":
            case "probe":
                return PERM_OP;
            case "diagnose":
            case "diag":
                return PERM_ALL;   // 非 OP 走"只看自己"分支
            case "debug":
                return PERM_OWNER;
            default:
                return PERM_ALL;
        }
    }

    /** 旧的三参入口: 视为"未知权限来源" ⇒ 按最小权限处理 (fail-closed)。 */
    public static String execute(UUID executorId, String executorName, String[] args) {
        return execute(executorId, executorName, args, PERM_ALL);
    }

    /** 主入口 (平台层应传命令源的真实权限等级) */
    public static String execute(UUID executorId, String executorName, String[] args, int permLevel) {
        int need = requiredLevel(executorId, executorName, args);
        if (permLevel < need) {
            ChunkPilot cp = ChunkPilot.getInstance();
            if (cp != null && cp.getPlatform() != null) {
                cp.getPlatform().logCommand(executorName,
                    "DENIED " + String.join(" ", args) + " (need=" + need + " have=" + permLevel + ")");
            }
            return prefix() + I18n.trFor(executorId, "chunkpilot.error.need_op", need, permLevel);
        }
        if (args == null || args.length == 0) return executeStatus(executorId, executorName);
        switch (args[0].toLowerCase()) {
            case "status":  return executeStatus(executorId, executorName);
            case "reload":  return executeReload(executorId, executorName, args);
            case "config":  return executeConfig(executorId, executorName, args);
            case "player":  return executePlayer(executorId, executorName, args);
            case "net":     return executeNet(executorId, executorName, args);
            case "gen":     return executeGen(executorId, executorName, args);
            case "send":    return executeSend(executorId, executorName, args);
            case "probe":   return executeProbe(executorId, executorName, args);
            case "lang":    return executeLang(executorId, executorName, args);
            case "diagnose":
            // 1.0.1 修复 (接线): 这里原来调的是三参 executeDiagnose(...) —— 它按"未知权限来源"
            //   fail-closed 传 PERM_ALL, 于是 diagnose 的 **OP 专属段** (总需求 / park 计数 /
            //   前瞻统计 / 1.0.1 的自适应快照) 在任何权限下都进不去, 等于死代码:
            //   控制台是 4 级也看不到。必须把本方法已经拿到的真实 permLevel 传下去。
            case "diag":    return executeDiagnose(executorId, executorName, args, permLevel);
            case "debug":   return executeDebug(executorId, executorName);
            case "help":
            default:        return getHelpText(executorId, permLevel);
        }
    }

    // ================= v0.11.7: /chunkpilot lang =================

    /**
     * `/chunkpilot lang`            → 显示当前语言 + 可用语言
     * `/chunkpilot lang <code>`     → 运行时切换 (不写回配置文件)
     * `/chunkpilot lang auto`       → 恢复自动 (玩家跟随客户端语言)
     */
    public static String executeLang(UUID executorId, String executorName, String[] args) {
        ChunkPilot cp = ChunkPilot.getInstance();
        if (cp != null && cp.getPlatform() != null) {
            cp.getPlatform().logCommand(executorName, args.length >= 2 ? "lang " + args[1] : "lang");
        }
        String available = String.join("§7, §e", I18n.availableLanguages());

        if (args.length < 2) {
            String mode = I18n.isForced()
                ? I18n.trFor(executorId, "chunkpilot.command.lang.mode_forced")
                : I18n.trFor(executorId, "chunkpilot.command.lang.mode_auto");
            return prefix() + I18n.trFor(executorId, "chunkpilot.command.lang.current",
                    I18n.language(), I18n.displayName(I18n.language()), mode)
                + "\n" + prefix() + I18n.trFor(executorId, "chunkpilot.command.lang.list", available);
        }

        String code = args[1].trim();
        if (I18n.AUTO.equalsIgnoreCase(code)) {
            I18n.override(null);
            return prefix() + I18n.trFor(executorId, "chunkpilot.command.lang.auto_set");
        }
        String normalized = I18n.normalize(code);
        if (!I18n.availableLanguages().contains(normalized)) {
            return prefix() + I18n.trFor(executorId, "chunkpilot.command.lang.unknown", code, available);
        }
        I18n.override(normalized);
        // 切完之后用**新语言**回话, 让管理员立刻看到效果
        return prefix() + I18n.trFor(executorId, "chunkpilot.command.lang.set",
                normalized, I18n.displayName(normalized));
    }

    // ================= probe =================

    /**
     * v0.11.5e: `/chunkpilot probe [x z]` — 只读区块探针 (不加载区块).
     *
     * 存在的理由: 1.21.3 的 `/execute if loaded <pos>` 会**同步加载**该区块
     *   (实现走 getWorldChunk(x,z), load=true), 用它做监控会自己制造主线程停摆.
     * 这里只查 hasChunk / ChunkHolder / ticketLevel, 零副作用, 可以放心高频调用.
     */
    public static String executeProbe(UUID executorId, String executorName, String[] args) {
        ChunkPilot cp = ChunkPilot.getInstance();
        if (cp == null) return I18n.trFor(executorId, "chunkpilot.error.not_initialized");
        PlatformAbstraction platform = cp.getPlatform();

        UUID target = executorId;
        if (target == null) {
            var online = platform.getOnlinePlayers();
            if (!online.isEmpty()) target = online.keySet().iterator().next();
        }
        int worldId = target == null ? 0 : platform.getPlayerWorldId(target);
        if (worldId == 0) worldId = platform.getOverworldId();   // 控制台/无玩家 → 主世界
        if (worldId == 0) return prefix() + I18n.trFor(executorId, "chunkpilot.error.no_world");

        int cx;
        int cz;
        if (args.length >= 3) {
            try {
                cx = Integer.parseInt(args[1]) >> 4;
                cz = Integer.parseInt(args[2]) >> 4;
            } catch (NumberFormatException e) {
                return prefix() + I18n.trFor(executorId, "chunkpilot.command.probe.usage");
            }
        } else {
            int[] pc = platform.getPlayerChunkPos(target);
            if (pc == null) return prefix() + I18n.trFor(executorId, "chunkpilot.command.probe.no_chunkpos");
            cx = pc[0];
            cz = pc[1];
        }

        StringBuilder sb = new StringBuilder();
        sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.probe.title"))
          // 注意: 语言跟随**命令执行者** (executorId), 不是被探测的玩家 (target)
          .append(platform.probeChunk(worldId, cx, cz, executorId));
        if (target != null) {
            double speed = cp.getOptimizer().getSpeedTracker().getSpeed(target);
            double dir = cp.getOptimizer().getSpeedTracker().getDirection(target);
            sb.append(I18n.trFor(executorId, "chunkpilot.command.probe.player",
                    prefix(), speed, speed * 20.0, Math.toDegrees(dir)));
        }
        platform.logCommand(executorName, "probe " + cx + " " + cz);
        return sb.toString();
    }

    // ================= diagnose =================

    /**
     * v0.11.6: `/chunkpilot diagnose` —— "服务器扛得住吗" 体检.
     *
     * 背景 (bench bot 实测): 无 C2ME 时原版 worldgen/后处理吞吐只有 ~20~40 区块/秒,
     * 而一个玩家 34 m/s + 视距 10 的需求就是 `(34/16) × (2×10+1) ≈ 45 区块/秒`, 5 个玩家 ≈ 223/秒。
     * 结果就是"前方已加载前沿塌陷", 玩家一直被服务端拉回。
     * 这个命令把"需求"和"实际前沿深度"摆在一起, 让问题在游戏里就能看见。
     *
     * 所有查询都用非加载 API (hasChunk / probeChunk), 不会自己制造停摆.
     */
    public static String executeDiagnose(UUID executorId, String executorName, String[] args) {
        return executeDiagnose(executorId, executorName, args, PERM_ALL);
    }

    /**
     * @param permLevel 非 OP (level < 2) 时只输出执行者**自己**那一行;
     *                  总需求、主线程阻塞计数、前瞻窗口统计、"最差玩家"全部隐藏。
     */
    public static String executeDiagnose(UUID executorId, String executorName, String[] args,
                                         int permLevel) {
        try {
            return diagnose0(executorId, executorName, permLevel >= PERM_OP);
        } catch (Throwable t) {
            // 体检本身绝不能因为玩家刚好掉线/跨维度而报 "unexpected error"
            LOG.warn("[ChunkPilot] diagnose failed: {}", t.toString());
            return prefix() + I18n.trFor(executorId, "chunkpilot.error.diagnose_failed", String.valueOf(t));
        }
    }

    private static String diagnose0(UUID executorId, String executorName, boolean full) {
        ChunkPilot cp = ChunkPilot.getInstance();
        if (cp == null) return I18n.trFor(executorId, "chunkpilot.error.not_initialized");
        PlatformAbstraction platform = cp.getPlatform();

        boolean c2me = platform.isModLoaded("c2me");
        int vd = platform.getServerRenderDistance();
        var online = new java.util.LinkedHashMap<>(platform.getOnlinePlayers());
        int ring = 2 * vd + 1;

        StringBuilder sb = new StringBuilder();
        sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.diagnose.title",
            I18n.trFor(executorId, c2me ? "chunkpilot.command.diagnose.c2me.yes"
                                        : "chunkpilot.command.diagnose.c2me.no"),
            vd, online.size()));

        double totalDemand = 0.0;
        int worstFrontier = Integer.MAX_VALUE;
        String worstPlayer = null;
        for (var e : online.entrySet()) {
            UUID id = e.getKey();
            // v0.11.9: 非 OP 只允许看自己
            if (!full && (executorId == null || !executorId.equals(id))) continue;
            int[] pc = platform.getPlayerChunkPos(id);
            if (pc == null) continue;
            int worldId = platform.getPlayerWorldId(id);
            double vBpt = cp.getOptimizer().getSpeedTracker().getSpeed(id);
            double vMs = vBpt * 20.0;
            double demand = (vMs / 16.0) * ring;          // 每秒新进入视距的区块数
            totalDemand += demand;

            // 前方已加载前沿深度 (沿速度方向逐步试探, 全部非加载查询)
            double dir = cp.getOptimizer().getSpeedTracker().getDirection(id);
            double dx = Math.cos(dir), dz = Math.sin(dir);
            int frontier = 0;
            for (int k = 1; k <= vd + 14; k++) {
                int cx = pc[0] + (int) Math.round(dx * k);
                int cz = pc[1] + (int) Math.round(dz * k);
                if (!platform.isChunkLoaded(worldId, cx, cz)) break;
                frontier = k;
            }
            if (frontier < worstFrontier) {
                worstFrontier = frontier;
                worstPlayer = e.getValue();
            }
            String flag = (vBpt > 1.0 && frontier < 4) ? "§c" : "§a";
            var fwInfo = cp.getOptimizer().getForwardWindow().info(id);
            String fwText = fwInfo == null
                ? I18n.trFor(id, "chunkpilot.command.diagnose.fw.off")
                : I18n.trFor(id, "chunkpilot.command.diagnose.fw.on",
                    fwInfo.anchorX(), fwInfo.anchorZ(), fwInfo.anchorLevel(),
                    fwInfo.shiftX(), fwInfo.shiftZ());
            sb.append(prefix()).append(I18n.trFor(id, "chunkpilot.command.diagnose.player",
                flag, vBpt, vMs, pc[0], pc[1], frontier, demand, fwText));
        }
        if (!full) {
            sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.error.diagnose_self_only"))
              .append('\n');
        } else {
            sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.diagnose.total",
                    totalDemand, vd, online.size()));
            long parkSubs = platform.getParkSubstitutions();
            sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.diagnose.park",
                    parkSubs,
                    parkSubs > 0 ? I18n.trFor(executorId, "chunkpilot.command.diagnose.park.warn") : ""));
            sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.diagnose.fw_stats",
                    cp.getOptimizer().getForwardWindow().statsText(executorId)));
            // 1.0.1 (O5): 自适应控制器运行期快照 —— 只读、不扰动; 验收脚本按字段名断言
            //   (smoothedMspt / effectiveMspt / quickMs / gate / genBudget / sectorBudget / cpBusy).
            sb.append(prefix()).append(adaptiveSnapshot(cp)).append('\n');
        }

        // 结论
        if (!c2me) {
            sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.diagnose.noc2me.warn"));
            if (totalDemand > 40) {
                sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.diagnose.noc2me.over",
                        totalDemand));
                int suggestVd = (int) Math.max(2,
                    (16.0 * 25.0 / Math.max(1.0, totalDemand / Math.max(1, online.size())) - 1) / 2);
                String suggestSpeed = String.format("%.0f", 16.0 * 25.0 / (double) ring);
                sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.diagnose.advice",
                        suggestVd, suggestSpeed));
            } else {
                sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.diagnose.ok_single"));
            }
        } else {
            sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.diagnose.c2me_ok"));
        }
        if (full && worstPlayer != null) {
            sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.diagnose.worst",
                    worstPlayer, worstFrontier,
                    worstFrontier < 4
                        ? I18n.trFor(executorId, "chunkpilot.command.diagnose.worst.bad") : ""));
        }
        platform.logCommand(executorName, "diagnose");
        return sb.toString();
    }

    // ================= status / reload / config =================

    public static String executeStatus(UUID executorId, String executorName) {
        ChunkPilot cp = ChunkPilot.getInstance();
        if (cp == null) return I18n.trFor(executorId, "chunkpilot.error.not_initialized");

        PlatformAbstraction platform = cp.getPlatform();
        String status = cp.getOptimizer().getStatusText(executorId);
        String online = I18n.trFor(executorId, "chunkpilot.status.online",
                platform.getOnlinePlayers().size());

        platform.logCommand(executorName, "status");
        return prefix() + status + "\n" + prefix() + online;
    }

    public static String executeReload(UUID executorId, String executorName, String[] args) {
        // /chunkpilot reload config
        if (args.length >= 2 && "config".equalsIgnoreCase(args[1])) {
            ChunkPilot cp = ChunkPilot.getInstance();
            if (cp == null) return I18n.trFor(executorId, "chunkpilot.error.not_initialized");
            cp.reloadConfig();
            cp.getPlatform().logCommand(executorName, "reload config");
            return prefix() + I18n.trFor(executorId, "chunkpilot.command.reload.config_ok");
        }
        // /chunkpilot reload [player]
        return executeReloadPlayer(executorId, executorName, args.length >= 2 ? args[1] : null);
    }

    public static String executeReloadPlayer(UUID executorId, String executorName, String targetName) {
        ChunkPilot cp = ChunkPilot.getInstance();
        if (cp == null) return I18n.trFor(executorId, "chunkpilot.error.not_initialized");
        PlatformAbstraction platform = cp.getPlatform();
        String execName = platform.getOnlinePlayers().getOrDefault(executorId, "console");
        if (!cp.getConfig().enabled) {
            platform.logCommand(execName, "reload (disabled)");
            return prefix() + I18n.trFor(executorId, "chunkpilot.error.disabled");
        }

        Map<UUID, String> online = platform.getOnlinePlayers();

        UUID targetId = null;
        String targetDisplay = null;

        if (targetName == null || targetName.isEmpty()) {
            if (executorId == null) {
                platform.logCommand(execName, "reload (no target from console)");
                return prefix() + I18n.trFor(executorId, "chunkpilot.error.console_needs_player");
            }
            targetId = executorId;
            targetDisplay = online.get(executorId);
            if (targetDisplay == null) targetDisplay = executorId.toString().substring(0, 8);
        } else {
            for (Map.Entry<UUID, String> e : online.entrySet()) {
                if (e.getValue().equalsIgnoreCase(targetName)) {
                    targetId = e.getKey();
                    targetDisplay = e.getValue();
                    break;
                }
            }
            if (targetId == null) {
                platform.logCommand(execName, "reload (player not found: " + targetName + ")");
                return prefix() + I18n.trFor(executorId, "chunkpilot.error.player_not_found", targetName);
            }
        }

        int[] chunkPos = platform.getPlayerChunkPos(targetId);
        if (chunkPos == null) {
            platform.logCommand(execName, "reload (no chunkpos for " + targetDisplay + ")");
            return prefix() + I18n.trFor(executorId, "chunkpilot.error.no_chunkpos");
        }

        int worldId = platform.getPlayerWorldId(targetId);
        if (worldId == 0) {
            platform.logCommand(execName, "reload (no world for " + targetDisplay + ")");
            return prefix() + I18n.trFor(executorId, "chunkpilot.error.no_world_for_target");
        }

        int reloaded = cp.getOptimizer().forceReloadPlayer(targetId, worldId);

        platform.logCommand(execName, String.format("reload %s (%d tickets)", targetDisplay, reloaded));

        // v0.11.4: 语义变更 — 不再是"按视距铺满正方形", 而是撤销现有票后立即按当前速度/方向
        //   重算扇区 (新增量受自适应预算约束). 旧实现一次铺 (2r+1)^2 张票, 下一 tick 又被 diff
        //   全撤 → 卸载风暴.
        return prefix() + I18n.trFor(executorId, "chunkpilot.command.reload.player_ok",
                reloaded, targetDisplay, chunkPos[0], chunkPos[1]);
    }

    public static String executeConfig(UUID executorId, String executorName, String[] args) {
        ChunkPilot cp = ChunkPilot.getInstance();
        if (cp == null) return I18n.trFor(executorId, "chunkpilot.error.not_initialized");
        PlatformAbstraction platform = cp.getPlatform();
        if (args.length < 2) return configShow(cp.getConfig(), executorId);

        switch (args[1].toLowerCase()) {
            case "show":
                platform.logCommand(executorName, "config show");
                return configShow(cp.getConfig(), executorId);
            case "reload":
                cp.reloadConfig();
                platform.logCommand(executorName, "config reload");
                return prefix() + I18n.trFor(executorId, "chunkpilot.command.config.reloaded");
            default:
                return prefix() + I18n.trFor(executorId, "chunkpilot.error.unknown_config_sub", args[1]);
        }
    }

    /** 键名 (enabled / view / v_min …) 故意不翻译 —— 它们必须和 chunkpilot.toml 对得上。 */
    private static String configShow(ChunkPilotConfig c, UUID executorId) {
        StringBuilder sb = new StringBuilder();
        sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.config.header"));
        kv(sb, executorId, "general.enabled", c.enabled);
        kv(sb, executorId, "general.logLevel", c.logLevel);
        kv(sb, executorId, "general.language", c.language);
        kv(sb, executorId, "speed.windowTicks", c.speedWindowTicks);
        kv(sb, executorId, "speed.recentTicks", c.speedRecentTicks);
        kvUnit(sb, executorId, "speed.lowSpeedThreshold", c.lowSpeedThreshold,
                I18n.trFor(executorId, "chunkpilot.unit.blocks_per_tick"));
        kvUnit(sb, executorId, "speedTiers", c.speedTiers.size(),
                I18n.trFor(executorId, "chunkpilot.unit.tiers"));
        for (var t : c.speedTiers) {
            sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.config.tier",
                t.name, t.minSpeed, t.maxSpeed, t.coreRadius, t.sectorAngle, t.sectorRadius, t.tailRadius))
              .append('\n');
        }
        kv(sb, executorId, "forward_window.enabled", c.forwardWindow != null && c.forwardWindow.enabled);
        if (c.forwardWindow != null) {
            kv(sb, executorId, "forward_window.aheadChunks", c.forwardWindow.aheadChunks);
            kv(sb, executorId, "forward_window.forwardExtra", c.forwardWindow.forwardExtra);
            kv(sb, executorId, "forward_window.trackingShift", c.forwardWindow.trackingShift);
        }
        kv(sb, executorId, "protection.maxMspt", c.maxMspt);
        kv(sb, executorId, "protection.disableMspt", c.disableMspt);
        kv(sb, executorId, "protection.nonBlockingCollision", c.nonBlockingCollision);
        kv(sb, executorId, "protection.nonBlockingGetChunk", c.nonBlockingGetChunk);
        kv(sb, executorId, "integration.enabled", c.integrationEnabled);
        kv(sb, executorId, "integration.mtr.enabled", c.mtr.enabled);
        kv(sb, executorId, "integration.immersive_railroading.enabled", c.immersiveRailroading.enabled);
        kv(sb, executorId, "integration.create.enabled", c.create.enabled);
        kv(sb, executorId, "integration.create_aeronautics.enabled", c.createAeronautics.enabled);
        kv(sb, executorId, "integration.immersive_vehicles.enabled", c.immersiveVehicles.enabled);
        kv(sb, executorId, "generation.enabled", c.generation.enabled);
        kv(sb, executorId, "chunk_send.enabled", c.chunkSend.enabled);
        // 1.0.1 (O5/O7): [adaptive] 四键 —— 这里显示配置值, **运行期生效值**见 /chunkpilot diagnose
        //   (adaptiveSnapshot). 每个键都必须有行为读取点: ChunkLoadOptimizer.applyAdaptiveConfig
        //   → AdaptiveLoadController.configure (有单测断言"改了值 ⇒ 档界真的跟着变").
        kv(sb, executorId, "adaptive.emergencyMspt", c.adaptive.emergencyMspt);
        kv(sb, executorId, "adaptive.alphaRise", c.adaptive.alphaRise);
        kv(sb, executorId, "adaptive.alphaFall", c.adaptive.alphaFall);
        kv(sb, executorId, "adaptive.quickGateEnabled", c.adaptive.quickGateEnabled);
        return sb.toString();
    }

    /**
     * v1.0.1 (O5): 自适应控制器的**运行期**快照 —— 纯文本 key=value, 刻意不翻译
     * (与 configShow 的键名同理: 必须能和 toml 对上, 且要让验收脚本能 grep + 断言)。
     *
     * <p>**只读, 不扰动控制状态**: 预算走 {@code getCurrentBudget} 而不是 {@code suggestBudget}
     * (后者会推进票侧滞回状态), 生成量走无状态的换算。所以随时可以安全地多打几次。
     *
     * <p>为什么必须打"生效值"而不只打档位: 真正落地的每 tick 请求数还被队列空限速、
     * backlog 回补共用预算、windowRoom、maxNewTicketsPerTick 夹过 —— 只打档位会让人
     * "看见的是一个数、生效的是另一个数"。
     */
    public static String adaptiveSnapshot(ChunkPilot cp) {
        if (cp == null || cp.getOptimizer() == null) return "adaptive: unavailable";
        var opt = cp.getOptimizer();
        var cfg = cp.getConfig();
        int maxBudget = cfg == null ? 0 : cfg.maxSectorTickets;
        int maxGen = cfg == null || cfg.generation == null ? 0 : cfg.generation.maxChunksPerTick;
        return adaptiveSnapshot(opt.getLoadController(),
            opt.getBudgetController().getCurrentBudget(maxBudget), maxBudget, maxGen,
            opt.isCpBusy(), opt.getCpBusyRatio());
    }

    /** 上面的可单测重载: 不需要 ChunkPilot/服务端就能断言字段名与数值 (见 AdaptiveDiagnosticsTest). */
    public static String adaptiveSnapshot(AdaptiveLoadController ctl, int sectorBudget, int maxBudget,
                                          int maxGen, boolean cpBusy, double cpBusyRatio) {
        double eff = ctl.getEffectiveMspt();
        return String.format(java.util.Locale.ROOT,
            "adaptive: smoothedMspt=%.2f effectiveMspt=%.2f quickMs=%.2f gate=%s gateActivations=%d "
                + "loadFactor=%.3f tier=%s genBudget=%d/%d sectorBudget=%d/%d sectorBudgetNow=%d/%d "
                + "cpBusy=%s(%.2f) thresholds={%s}",
            ctl.getSmoothedMspt(), eff, ctl.getQuickMspt(),
            ctl.isGateLatched() ? "ON" : "off", ctl.getGateActivations(),
            AdaptiveLoadController.loadFactor(eff, ctl.getThresholds()),
            ctl.getTierName(),
            ctl.suggestGenerationCount(maxGen), maxGen,
            sectorBudget, maxBudget,
            // 扇形预算由玩家更新路径推进 ⇒ 没玩家更新时存储值是滞后的; 一起打"此刻应得值",
            // 避免"看见 80、实际判定 0"的误读 (只读预测, 不推进滞回状态).
            ctl.peekBudget(eff, maxBudget), maxBudget,
            cpBusy ? "true" : "false", cpBusyRatio,
            ctl.getThresholds());
    }

    private static void kv(StringBuilder sb, UUID id, String key, Object value) {
        sb.append(prefix()).append(I18n.trFor(id, "chunkpilot.command.config.kv", key, value)).append('\n');
    }

    private static void kvUnit(StringBuilder sb, UUID id, String key, Object value, String unit) {
        sb.append(prefix()).append(I18n.trFor(id, "chunkpilot.command.config.kv_unit", key, value, unit))
          .append('\n');
    }

    // ================= player / net =================

    public static String executePlayer(UUID executorId, String executorName, String[] args) {
        ChunkPilot cp = ChunkPilot.getInstance();
        if (cp == null) return I18n.trFor(executorId, "chunkpilot.error.not_initialized");
        PlatformAbstraction platform = cp.getPlatform();
        Map<UUID, String> online = platform.getOnlinePlayers();
        String targetName = args.length >= 2 ? args[1] : null;

        UUID targetId = resolveTarget(online, executorId, targetName);
        if (targetId == null) {
            String who = (targetName == null || targetName.isEmpty())
                ? I18n.trFor(executorId, "chunkpilot.unit.self") : targetName;
            return prefix() + I18n.trFor(executorId, "chunkpilot.error.player_not_found", who);
        }
        platform.logCommand(executorName, "player " + online.getOrDefault(targetId, targetId.toString()));
        return prefix() + cp.getOptimizer().getPlayerDebug(targetId);
    }

    /** /chunkpilot net [player] */
    public static String executeNet(UUID executorId, String executorName, String[] args) {
        ChunkPilot cp = ChunkPilot.getInstance();
        if (cp == null) return I18n.trFor(executorId, "chunkpilot.error.not_initialized");
        PlatformAbstraction platform = cp.getPlatform();
        Map<UUID, String> online = platform.getOnlinePlayers();
        String targetName = args.length >= 2 ? args[1] : null;

        UUID targetId = resolveTarget(online, executorId, targetName);
        if (targetId == null) {
            String who = (targetName == null || targetName.isEmpty())
                ? I18n.trFor(executorId, "chunkpilot.unit.self") : targetName;
            return prefix() + I18n.trFor(executorId, "chunkpilot.error.player_not_found", who);
        }
        PlatformAbstraction.NetStats stats = platform.getPlayerNetStats(targetId);
        if (stats == null) {
            return prefix() + I18n.trFor(executorId, "chunkpilot.error.no_net_stats",
                    online.getOrDefault(targetId, targetId.toString()));
        }
        String displayName = online.getOrDefault(targetId, targetId.toString().substring(0, 8));
        platform.logCommand(executorName, "net " + displayName);
        return prefix() + formatNetStats(displayName, stats, executorId);
    }

    private static UUID resolveTarget(Map<UUID, String> online, UUID executorId, String name) {
        if (name == null || name.isEmpty()) return executorId;
        for (Map.Entry<UUID, String> e : online.entrySet()) {
            if (e.getValue().equalsIgnoreCase(name)) return e.getKey();
        }
        return null;
    }

    private static String formatNetStats(String name, PlatformAbstraction.NetStats s, UUID executorId) {
        StringBuilder sb = new StringBuilder();
        sb.append(I18n.trFor(executorId, "chunkpilot.command.net.header", name));
        String cumulative = I18n.trFor(executorId, "chunkpilot.unit.bytes_per_second_cumulative");
        sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.net.rx",
                formatBytes(s.rxBytes), cumulative)).append('\n');
        sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.net.tx",
                formatBytes(s.txBytes), cumulative)).append('\n');
        String ping = s.pingMs >= 0
            ? I18n.trFor(executorId, "chunkpilot.command.net.ping_value", s.pingMs)
            : I18n.trFor(executorId, "chunkpilot.unit.unknown");
        sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.net.ping", ping)).append('\n');
        if (s.tickLatency >= 0) {
            sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.net.tick_latency",
                    s.tickLatency, I18n.trFor(executorId, "chunkpilot.unit.ticks"))).append('\n');
        }
        sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.net.hint"));
        return sb.toString();
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.2f MB", bytes / 1024.0 / 1024.0);
        return String.format("%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0);
    }

    public static String executeDebug(UUID executorId, String executorName) {
        ChunkPilot cp = ChunkPilot.getInstance();
        if (cp == null) return I18n.trFor(executorId, "chunkpilot.error.not_initialized");
        cp.getPlatform().logCommand(executorName, "debug");
        return prefix() + I18n.trFor(executorId, "chunkpilot.command.debug.hint");
    }

    // ================= gen / send =================

    /**
     * /chunkpilot gen [queue|stats]
     * v0.3.0 轨道优先生成器状态查询
     */
    public static String executeGen(UUID executorId, String executorName, String[] args) {
        ChunkPilot cp = ChunkPilot.getInstance();
        if (cp == null) return I18n.trFor(executorId, "chunkpilot.error.not_initialized");
        PlatformAbstraction platform = cp.getPlatform();
        String sub = args.length >= 2 ? args[1].toLowerCase() : "status";

        switch (sub) {
            case "queue":
                platform.logCommand(executorName, "gen queue");
                return genQueue(cp, executorId);
            case "stats":
                platform.logCommand(executorName, "gen stats");
                return genStats(cp, executorId);
            case "status":
            default:
                platform.logCommand(executorName, "gen status");
                return genStatus(cp, executorId);
        }
    }

    /** 前瞻窗口把前方可达推到 视距 + forwardExtra; 没开就是视距。 */
    private static int forwardBand(ChunkPilot cp) {
        var c = cp.getConfig();
        int vd = cp.getPlatform().getServerRenderDistance();
        if (c.forwardWindow != null && c.forwardWindow.enabled) {
            return vd + Math.max(0, Math.min(c.forwardWindow.forwardExtra, c.forwardWindow.aheadChunks));
        }
        return vd;
    }

    private static String genStatus(ChunkPilot cp, UUID executorId) {
        com.chunkpilot.config.GenerationConfig g = cp.getConfig().generation;
        StringBuilder sb = new StringBuilder();
        sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.gen.header"));
        kv(sb, executorId, "generation.enabled", g.enabled);
        kvUnit(sb, executorId, "generation.v_min", g.v_min,
                I18n.trFor(executorId, "chunkpilot.unit.chunks_per_second"));
        kvUnit(sb, executorId, "generation.lookAheadSeconds", g.lookAheadSeconds,
                I18n.trFor(executorId, "chunkpilot.unit.seconds"));
        kv(sb, executorId, "generation.sectorAngleBaseDeg", g.sectorAngleBaseDeg + "°");
        kv(sb, executorId, "generation.sectorAngleMaxDeg", g.sectorAngleMaxDeg + "°");
        kvUnit(sb, executorId, "generation.vMinMs", g.vMinMs,
                I18n.trFor(executorId, "chunkpilot.unit.meters_per_second"));
        kvUnit(sb, executorId, "generation.predictionTTLSeconds", g.predictionTTLSeconds,
                I18n.trFor(executorId, "chunkpilot.unit.seconds"));
        kv(sb, executorId, "generation.maxChunksPerTick", g.maxChunksPerTick);
        kvUnit(sb, executorId, "generation.targetMspt", g.targetMspt,
                I18n.trFor(executorId, "chunkpilot.unit.milliseconds"));
        if (!g.enabled) {
            sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.gen.disabled_hint"));
        }
        return sb.toString();
    }

    private static String genQueue(ChunkPilot cp, UUID executorId) {
        com.chunkpilot.generation.GenerationScheduler gen = cp.getGenerationScheduler();
        if (gen == null) return prefix() + I18n.trFor(executorId, "chunkpilot.error.gen_not_initialized");
        var top = gen.peekTop(10);
        // v0.11.8: 队列为空时不再只回一句 "(empty)" —— 把"为什么空"直接摆出来,
        //   否则很容易误判成"生成侧没接线"。
        String explain = prefix() + I18n.trFor(executorId, "chunkpilot.command.gen.queue.explain",
            gen.getLastTickCandidates(), gen.getLastTickSkippedLoaded(), gen.getLastTickEnqueued(),
            gen.getActivePlayerCount(), gen.getTotalSkippedLoaded());
        String hint = "\n" + prefix() + I18n.trFor(executorId, "chunkpilot.command.gen.queue.hint",
            forwardBand(cp));
        if (top.isEmpty()) {
            return prefix() + I18n.trFor(executorId, "chunkpilot.command.gen.queue.empty")
                + "\n" + explain + hint;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.gen.queue.header"));
        sb.append(explain).append('\n');
        for (int i = 0; i < top.size(); i++) {
            var e = top.get(i);
            int cx = com.chunkpilot.generation.GenerationScheduler.unpackX(e.chunkPos);
            int cz = com.chunkpilot.generation.GenerationScheduler.unpackZ(e.chunkPos);
            sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.gen.queue.entry",
                i + 1, cx, cz, e.weight, e.expiresAtTick, e.contributingPlayers.size()));
        }
        return sb.toString().trim();
    }

    private static String genStats(ChunkPilot cp, UUID executorId) {
        com.chunkpilot.generation.GenerationScheduler gen = cp.getGenerationScheduler();
        if (gen == null) return prefix() + I18n.trFor(executorId, "chunkpilot.error.gen_not_initialized");
        StringBuilder sb = new StringBuilder();
        sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.gen.stats.header"));
        kv(sb, executorId, "queueSize", gen.getQueueSize());
        kv(sb, executorId, "currentChunkCount", gen.getCurrentChunkCount());
        kvUnit(sb, executorId, "lastMspt", String.format("%.1f", gen.getLastMspt()),
                I18n.trFor(executorId, "chunkpilot.unit.milliseconds"));
        kv(sb, executorId, "tickCounter", gen.getTickCounter());
        kvUnit(sb, executorId, "lastTickPopped", gen.getLastTickPoppedCount(),
                I18n.trFor(executorId, "chunkpilot.unit.chunks"));
        sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.gen.stats.diag",
            gen.getLastTickCandidates(), gen.getLastTickSkippedLoaded(), gen.getLastTickEnqueued(),
            gen.getActivePlayerCount(), gen.getTotalSkippedLoaded())).append('\n');
        // v0.11.8: "搁置 → 负载低回补" 这条链路的实时状态 (回补数/已生成出队/离线丢弃/过期清理)
        sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.gen.stats.backlog",
            gen.getDeferredQueueSize(), gen.getLastTickDeferredPopped(), gen.getLastTickDeferredDone(),
            gen.getLastTickDeferredOffline(), gen.getLastTickDeferredExpired())).append('\n');
        kvUnit(sb, executorId, "deferredQueue", gen.getDeferredQueueSize(),
                String.format("(backfilled=%d, collected=%d, evicted=%d)",
                    gen.getLastTickDeferredPopped(), gen.getLastTickCollected(),
                    gen.getDeferredEvictions()));
        return sb.toString();
    }

    /**
     * /chunkpilot send [status]
     * v0.3.0 区块发送顺序优化器状态查询
     */
    public static String executeSend(UUID executorId, String executorName, String[] args) {
        ChunkPilot cp = ChunkPilot.getInstance();
        if (cp == null) return I18n.trFor(executorId, "chunkpilot.error.not_initialized");
        PlatformAbstraction platform = cp.getPlatform();
        platform.logCommand(executorName, "send status");
        return sendStatus(cp, executorId);
    }

    private static String sendStatus(ChunkPilot cp, UUID executorId) {
        com.chunkpilot.config.ChunkSendConfig s = cp.getConfig().chunkSend;
        StringBuilder sb = new StringBuilder();
        sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.send.header"));
        kv(sb, executorId, "chunk_send.enabled", s.enabled);
        kvUnit(sb, executorId, "chunk_send.v_min", s.v_min,
                I18n.trFor(executorId, "chunkpilot.unit.chunks_per_second"));
        kv(sb, executorId, "chunk_send.k", s.k);
        kvUnit(sb, executorId, "chunk_send.lookAheadSeconds", s.lookAheadSeconds,
                I18n.trFor(executorId, "chunkpilot.unit.seconds"));
        if (!s.enabled) {
            sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.send.disabled_hint"));
        } else {
            // 显示当前活跃玩家速度
            var optimizer = cp.getOptimizer();
            var online = cp.getPlatform().getOnlinePlayers();
            int activeCount = 0;
            for (UUID pid : online.keySet()) {
                double speed = optimizer.getSpeedTracker().getSpeed(pid);
                double vChunks = speed * 20.0 / 16.0;
                if (vChunks >= s.v_min) activeCount++;
            }
            sb.append(prefix()).append(I18n.trFor(executorId, "chunkpilot.command.send.active",
                    activeCount, online.size()));
        }
        return sb.toString();
    }

    // ================= help =================

    public static String getHelpText() {
        return getHelpText(null, PERM_OWNER);
    }

    public static String getHelpText(UUID executorId) {
        return getHelpText(executorId, PERM_ALL);
    }

    /** v0.11.9: 无权限的条目直接不显示 (不再暴露"有这么个命令可用")。 */
    public static String getHelpText(UUID executorId, int permLevel) {
        String p = prefix();
        // { 文案 key, 需要等级 } —— 与 requiredLevel() 保持同一张口径
        String[][] entries = {
            {"chunkpilot.command.help.header",        "0"},
            {"chunkpilot.command.help.status",        "0"},
            {"chunkpilot.command.help.reload",        "0"},
            {"chunkpilot.command.help.reload_config", "4"},
            {"chunkpilot.command.help.config_show",   "4"},
            {"chunkpilot.command.help.config_reload", "4"},
            {"chunkpilot.command.help.player",        "2"},
            {"chunkpilot.command.help.net",           "0"},
            {"chunkpilot.command.help.gen",           "2"},
            {"chunkpilot.command.help.send",          "2"},
            {"chunkpilot.command.help.probe",         "2"},
            {"chunkpilot.command.help.diagnose",      "0"},
            {"chunkpilot.command.help.probe_warning", "2"},
            {"chunkpilot.command.help.lang",          "0"},
            {"chunkpilot.command.help.debug",         "4"},
            {"chunkpilot.command.help.help",          "0"},
        };
        StringBuilder sb = new StringBuilder();
        boolean first = true;
        for (String[] e : entries) {
            if (permLevel < Integer.parseInt(e[1])) continue;
            sb.append(first ? p : "\n" + p).append(I18n.trFor(executorId, e[0]));
            first = false;
        }
        return sb.toString();
    }
}
