package com.chunkpilot.porting;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 接线闸门: `/chunkpilot diagnose` 必须把**真实权限等级**传下去.
 *
 * <p>为什么需要这条: `diagnose0(..., full)` 里那段"OP 专属"内容 (总需求 / park 计数 /
 * 前瞻统计 / 1.0.1 的自适应快照) 一直是**运行期不可达**的死代码 —— 派发处调的是三参
 * {@code executeDiagnose(executorId, executorName, args)}, 而那个重载按"未知权限来源"
 * fail-closed 传 PERM_ALL ⇒ 即使控制台 (4 级) 执行也走"只看自己"分支。
 * 表现与"改了没看见"完全一样: 代码写了、编译过了、跑起来永远不出现。
 *
 * <p>本测试只做机械扫描 (与 TicketRadiusGuardTest 同一套路), 去掉注释后:
 * <ul>
 *   <li>必须存在 {@code executeDiagnose(executorId, executorName, args, permLevel)} 的调用;</li>
 *   <li>不得存在派发路径上的 {@code executeDiagnose(executorId, executorName, args);} 调用。</li>
 * </ul>
 */
class DiagnosePermissionGuardTest {

    private static String stripComments(String src) {
        String noBlock = src.replaceAll("(?s)/\\*.*?\\*/", "");
        StringBuilder sb = new StringBuilder();
        for (String line : noBlock.split("\n", -1)) {
            int i = line.indexOf("//");
            sb.append(i >= 0 ? line.substring(0, i) : line).append('\n');
        }
        return sb.toString();
    }

    private static Path findRepoRoot() {
        Path p = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath();
        for (int i = 0; i < 6 && p != null; i++) {
            if (Files.isRegularFile(p.resolve("settings.gradle"))) return p;
            p = p.getParent();
        }
        return null;
    }

    @Test
    @DisplayName("diagnose 必须传真实 permLevel —— 否则它的 OP 专属段(含自适应快照)是死代码")
    void diagnosePassesRealPermission() throws IOException {
        Path root = findRepoRoot();
        assumeTrue(root != null, "找不到仓库根 (无 settings.gradle) ⇒ 本闸门跳过");

        Path f = root.resolve("common/src/main/java/com/chunkpilot/core/ChunkPilotCommand.java");
        assumeTrue(Files.isRegularFile(f), "找不到 " + f + " ⇒ 跳过");
        String code = stripComments(Files.readString(f, StandardCharsets.UTF_8));

        assertTrue(code.contains("executeDiagnose(executorId, executorName, args, permLevel)"),
            "派发处必须把真实 permLevel 传给 executeDiagnose (否则 OP 专属段永远进不去)");
        assertFalse(code.contains("executeDiagnose(executorId, executorName, args);"),
            "派发处不得再调三参 executeDiagnose(...) —— 它按 fail-closed 传 PERM_ALL, 会把 OP 专属段变成死代码");
    }
}
