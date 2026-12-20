package com.chunkpilot.fabric;

import com.chunkpilot.fabric.platform.FabricPlatform;
import com.chunkpilot.platform.PlatformAbstraction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * v1.0.1 — 紧急门控的"信号来源"契约测试.
 *
 * <p>背景: O1 的硬快速通路靠 {@link PlatformAbstraction#getQuickTickMs()} 提供跟手信号.
 * 那个接口方法是 **default 实现返回 -1 = "本平台没有此信号"**, 而 -1 会让门控**静默失效** ——
 * 也就是说, 如果哪天有人重命名/漏写平台的覆盖, 编译不报错、启动不报错、门控悄悄不生效,
 * 而离线回放 仍然显示"18 tick 归零"。
 * 这正是本项目第 4 类"改了没看见"的事故形态, 所以单独钉一条契约测试。
 *
 * <p><b>注意</b>: 这里**绝不实例化平台/MC 类** —— 1.21.9+ 的 FabricPlatform 静态初始化会碰
 * MC 注册表, 单测里 `new FabricPlatform()` 会 ExceptionInInitializerError 并毒化后续
 * Class.forName。"无服务端返回 -1" 那条守卫改用**源码扫描**验证 (与 TicketRadiusGuardTest 同一套路)。
 */
@DisplayName("v1.0.1 — quick 信号 (O1 硬快速通路) 平台合约")
class QuickTickSignalContractTest {

    private static Path findRepoRoot() {
        Path p = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath();
        for (int i = 0; i < 6 && p != null; i++) {
            if (Files.isRegularFile(p.resolve("settings.gradle"))) return p;
            p = p.getParent();
        }
        return null;
    }

    private static List<Path> platformFiles(Path root) throws IOException {
        List<Path> out = new ArrayList<>();
        for (String mod : new String[]{"fabric", "neoforge", "forge"}) {
            Path dir = root.resolve(mod + "/src/main/java/com/chunkpilot/" + mod + "/platform");
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> st = Files.walk(dir)) {
                st.filter(f -> f.toString().endsWith(".java")).forEach(out::add);
            }
        }
        return out;
    }

    @Test
    @DisplayName("T31 PlatformAbstraction.getQuickTickMs 必须是 default 方法 (否则 17 棵树 + 测试 fake 全要改)")
    void t31_quickTickIsDefaultMethod() throws Exception {
        Method m = PlatformAbstraction.class.getMethod("getQuickTickMs");
        assertTrue(m.isDefault(),
            "getQuickTickMs 必须是接口 default (返回 -1 = 无信号) —— 未适配的平台据此保持 1.0.0 行为");
        assertEquals(double.class, m.getReturnType());
    }

    @Test
    @DisplayName("T32 FabricPlatform **自己声明** getQuickTickMs (继承默认的 -1 会让门控静默失效)")
    void t32_fabricPlatformDeclaresQuickTick() throws Exception {
        Method m = FabricPlatform.class.getDeclaredMethod("getQuickTickMs");
        assertEquals(double.class, m.getReturnType());
        assertNotEquals(PlatformAbstraction.class, m.getDeclaringClass(),
            "getQuickTickMs 必须由 FabricPlatform 自己声明, 不能只是继承接口默认值");
    }

    @Test
    @DisplayName("T33 每个平台实现的 getQuickTickMs 都必须有'无服务端 → -1'守卫 (源码扫描, 不实例化 MC)")
    void t33_platformsGuardNoServer() throws IOException {
        Path root = findRepoRoot();
        assumeTrue(root != null, "找不到仓库根 (无 settings.gradle) ⇒ 本闸门跳过");
        List<Path> files = platformFiles(root);
        assumeTrue(!files.isEmpty(), "没有扫到任何平台源文件 ⇒ 跳过");

        int checked = 0;
        for (Path f : files) {
            String code = Files.readString(f, StandardCharsets.UTF_8);
            if (!code.contains("getQuickTickMs")) continue;
            checked++;
            int i = code.indexOf("public double getQuickTickMs()");
            assertTrue(i > 0, f.getFileName() + ": getQuickTickMs 必须是 public double");
            String body = code.substring(i, Math.min(code.length(), i + 900));
            assertTrue(body.contains("return -1.0;"),
                f.getFileName() + ": getQuickTickMs 必须有无服务端守卫 (return -1.0) —— "
                    + "否则门控会把 0/NaN 当信号");
        }
        assertTrue(checked > 0, "一个平台实现都没扫到 getQuickTickMs ⇒ 移植漏了");
        System.out.println("[QuickTickContract] ✅ 已扫 " + checked + " 个平台实现, 都有 -1 守卫");
    }

    @Test
    @DisplayName("T34 MinecraftServer 必须提供 quick 信号 (1.21.1+: getCurrentSmoothedTickTime; 1.20.1: getAverageTickTime)")
    void t34_minecraftServerHasAQuickSignal() throws Exception {
        // initialize=false: 1.21.11 起 MinecraftServer.<clinit> 会碰 GameRules→注册表, 直接
        // Class.forName(...) 触发静态初始化 ⇒ ExceptionInInitializerError (1.21.11 实测)。
        // 只查方法签名, 不需要初始化类。
        Class<?> c = Class.forName("net.minecraft.server.MinecraftServer", false,
            QuickTickSignalContractTest.class.getClassLoader());
        Method smooth = null;
        try {
            smooth = c.getMethod("getCurrentSmoothedTickTime");
        } catch (NoSuchMethodException ignored) {
            // 1.20.1: 没有这个 API —— 但它有 getAverageTickTime(), 且那本身就是 vanilla 的 alpha=0.2 EMA
        }
        if (smooth != null) {
            assertEquals(float.class, smooth.getReturnType(), "vanilla 声明是 float");
        } else {
            Method avg = c.getMethod("getAverageTickTime");
            assertEquals(float.class, avg.getReturnType(), "1.20.1 的 getAverageTickTime 是毫秒 (float)");
        }
    }
}
