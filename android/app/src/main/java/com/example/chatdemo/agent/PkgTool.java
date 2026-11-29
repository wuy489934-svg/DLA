package com.example.chatdemo.agent;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * phone_pkg：内置组件清单与命令定位。
 *
 * 这个工具存在的意义是「让模型先看清有什么」：
 * DLA 的命令行能力全部随 APK 安装（busybox / node / ripgrep / Python），
 * 没有 apt/pkg，也不能在运行时下载一个 ELF 来执行（targetSdk 29+ 的可写目录不可执行）。
 * 所以这里只做只读盘点：组件、版本、软链、applet、某个命令最终解析到哪里。
 */
public final class PkgTool {

    public static final String NAME = "phone_pkg";
    private static final String TAG = "DlaPkg";
    private static final int TIMEOUT = 15_000;

    private PkgTool() {}

    public static boolean isPkg(String name) {
        return NAME.equals(name);
    }

    public static JSONObject spec() throws Exception {
        JSONObject properties = new JSONObject();
        properties.put("action", new JSONObject()
                .put("type", "string")
                .put("enum", new JSONArray().put("list").put("applets").put("which").put("doctor"))
                .put("description", "list=组件与版本；applets=busybox 提供的命令；which=查一个命令解析到哪；doctor=执行链自检"));
        properties.put("name", new JSONObject()
                .put("type", "string")
                .put("description", "action=which 时要查的命令名；action=applets 时可作前缀过滤"));

        return new JSONObject()
                .put("name", NAME)
                .put("description",
                        "查看 DLA 内置的命令行组件（busybox / node / ripgrep / Python）与已装语言包，"
                                + "并确认某个命令到底有没有、解析到哪个文件。"
                                + "内置组件随 APK 安装，不能单独升级，也没有 apt/pkg；"
                                + "运行时下载的可执行文件在应用目录里无法执行（Android 10+ 限制），"
                                + "所以缺命令时不要试图 apt install 或下载二进制，改用 node / python 脚本，"
                                + "或让用户升级到带该组件的版本。")
                .put("input_schema", new JSONObject()
                        .put("type", "object")
                        .put("properties", properties));
    }

    public static McpClient.ToolResult execute(Context context, JSONObject arguments) {
        String action = arguments.optString("action", "list").trim().toLowerCase();
        String name = arguments.optString("name", "").trim();
        RuntimeEnv.ensureLinks(context);
        try {
            switch (action) {
                case "applets":
                    return new McpClient.ToolResult(applets(context, name), false);
                case "which":
                    return new McpClient.ToolResult(which(context, name), name.isEmpty());
                case "doctor":
                    return new McpClient.ToolResult(doctor(context), false);
                case "list":
                default:
                    return new McpClient.ToolResult(list(context), false);
            }
        } catch (Throwable error) {
            Log.w(TAG, "phone_pkg failed", error);
            return new McpClient.ToolResult("组件盘点失败：" + error, true);
        }
    }

    private static String list(Context context) throws Exception {
        StringBuilder text = new StringBuilder("内置组件（随 APK 安装，不能单独升级）\n");
        for (RuntimeEnv.Component component : RuntimeEnv.components()) {
            File lib = new File(RuntimeEnv.nativeDir(context), component.lib);
            boolean ready = lib.isFile();
            int links = 0;
            for (String command : component.commands) {
                if (RuntimeEnv.commandReady(context, command)) {
                    links++;
                }
            }
            text.append("- ").append(component.name).append(": ")
                    .append(ready ? "可用" : "缺失")
                    .append(" · ").append(component.lib)
                    .append(" · ").append(ready ? humanSize(lib.length()) : "-")
                    .append(" · ").append(links).append('/').append(component.commands.length).append(" 个命令软链");
            String version = versionOf(context, component);
            if (!version.isEmpty()) {
                text.append(" · ").append(version);
            }
            text.append('\n');
        }
        text.append("- python: 3.12（Chaquopy，进程内解释器，无 python 命令）\n");

        text.append("\n语言包（只有这两类能「装」，装的是代码不是可执行文件）\n");
        text.append("- Node：").append(packageCount(RuntimeEnv.nodeModules(context), "package.json"))
                .append(" 个包（files/node_modules，NODE_PATH 已包含；用 phone_npm 安装）\n");
        text.append("- Python：").append(distInfoCount(RuntimeEnv.pySite(context)))
                .append(" 个包（files/py，phone_py 启动时会加进 sys.path；用 phone_pip 安装）\n");

        text.append("\n没有的东西（不要尝试安装，运行不了）\n");
        text.append("- apt / pkg / dpkg：Debian 包依赖 glibc 与 /usr 前缀，Android 上没有意义\n");
        text.append("- gcc / clang / make：工具链 150 MB+，且编译产物在应用目录不能执行\n");
        text.append("- 运行时下载的 ELF：只有 APK 的 nativeLibraryDir 可执行\n");
        return text.toString();
    }

    private static String applets(Context context, String prefix) throws Exception {
        if (!RuntimeEnv.busyboxReady(context)) {
            return "busybox 缺失（libbusybox.so 不在 nativeLibraryDir）。";
        }
        ProcessRunner.Result result = exec(context, "busybox --list", TIMEOUT);
        if (result.exit != 0) {
            return "busybox --list 失败：" + result.stderr.trim();
        }
        List<String> names = new ArrayList<>();
        for (String line : result.stdout.split("\n")) {
            String item = line.trim();
            if (item.isEmpty()) {
                continue;
            }
            if (prefix.isEmpty() || item.startsWith(prefix)) {
                names.add(item);
            }
        }
        StringBuilder text = new StringBuilder();
        text.append("busybox applet ").append(names.size()).append(" 个");
        if (!prefix.isEmpty()) {
            text.append("（前缀 ").append(prefix).append("）");
        }
        text.append("：\n").append(String.join(" ", names));
        return text.toString();
    }

    private static String which(Context context, String name) throws Exception {
        if (name.isEmpty()) {
            return "请给出要查的命令名，例如：wget / node / rg";
        }
        ProcessRunner.Result result = exec(context, "command -v " + ProcessRunner.quote(name), TIMEOUT);
        String path = result.stdout.trim();
        if (path.isEmpty()) {
            return "PATH 里没有 " + name + "。可用 phone_pkg action=list 看内置组件，"
                    + "或 phone_pkg action=applets 看 busybox 提供了哪些命令。";
        }
        StringBuilder text = new StringBuilder(name).append(" -> ").append(path);
        try {
            File file = new File(path);
            if (java.nio.file.Files.isSymbolicLink(file.toPath())) {
                text.append(" -> ").append(java.nio.file.Files.readSymbolicLink(file.toPath()));
            }
            if (file.isFile()) {
                text.append("（").append(humanSize(file.length())).append("）");
            }
        } catch (Throwable ignored) {
            // 只是补充信息
        }
        return text.toString();
    }

    private static String doctor(Context context) throws Exception {
        StringBuilder text = new StringBuilder("执行链自检\n");
        text.append("PATH = ").append(RuntimeEnv.environment(context).get("PATH")).append('\n');
        text.append("nativeLibraryDir = ").append(RuntimeEnv.nativeDir(context).getAbsolutePath()).append('\n');

        for (RuntimeEnv.Component component : RuntimeEnv.components()) {
            if (!new File(RuntimeEnv.nativeDir(context), component.lib).isFile()) {
                text.append("- ").append(component.name).append(": 缺失（").append(component.lib).append("）\n");
                continue;
            }
            String command = component.commands[0];
            if ("busybox".equals(component.name)) {
                command = "busybox | head -1";
            } else if ("node".equals(component.name)) {
                command = "node -v";
            } else if ("ripgrep".equals(component.name)) {
                command = "rg --version | head -1";
            }
            ProcessRunner.Result result = exec(context, command, 10_000);
            String line = result.stdout.trim().split("\n")[0];
            text.append("- ").append(component.name).append(": ")
                    .append(result.exit == 0 ? "OK" : "失败")
                    .append(line.isEmpty() ? "" : " · " + line).append('\n');
        }

        ProcessRunner.Result writeTest = exec(context, "echo probe > " + ProcessRunner.quote(
                new File(RuntimeEnv.home(context), ".dla-exec-probe").getAbsolutePath())
                + " && chmod 755 " + ProcessRunner.quote(
                new File(RuntimeEnv.home(context), ".dla-exec-probe").getAbsolutePath())
                + " && " + ProcessRunner.quote(
                new File(RuntimeEnv.home(context), ".dla-exec-probe").getAbsolutePath())
                + " 2>&1; rm -f " + ProcessRunner.quote(
                new File(RuntimeEnv.home(context), ".dla-exec-probe").getAbsolutePath()), 10_000);
        text.append("- 可写目录 exec：").append(writeTest.exit == 0
                ? "可用（异常，应该被系统拒绝）"
                : "被拒绝（符合 Android 10+ 限制，属预期）").append('\n');
        return text.toString();
    }

    private static ProcessRunner.Result exec(Context context, String command, int timeoutMs) throws Exception {
        return ProcessRunner.run(command, RuntimeEnv.home(context), RuntimeEnv.environment(context),
                timeoutMs, null);
    }

    private static String versionOf(Context context, RuntimeEnv.Component component) {
        try {
            String command;
            if ("busybox".equals(component.name)) {
                command = "busybox 2>&1 | head -1";
            } else if ("node".equals(component.name)) {
                command = "node -v";
            } else if ("ffmpeg".equals(component.name) || "ffprobe".equals(component.name)) {
                command = component.commands[0] + " -version 2>&1 | head -1";
            } else if ("dbclient".equals(component.name)) {
                command = "dbclient -V 2>&1 | head -1";
            } else {
                command = component.commands[0] + " --version 2>&1 | head -1";
            }
            ProcessRunner.Result result = exec(context, command, 8_000);
            String line = result.stdout.trim().split("\n")[0].trim();
            if (line.length() > 80) {
                line = line.substring(0, 80);
            }
            return line;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static int packageCount(File dir, String manifest) {
        File[] children = dir.listFiles();
        if (children == null) {
            return 0;
        }
        int count = 0;
        for (File child : children) {
            if (child.isDirectory() && !child.getName().startsWith(".") && !child.getName().startsWith("@")) {
                if (new File(child, manifest).isFile()) {
                    count++;
                }
            }
        }
        return count;
    }

    private static int distInfoCount(File dir) {
        File[] children = dir.listFiles();
        if (children == null) {
            return 0;
        }
        int count = 0;
        for (File child : children) {
            if (child.isDirectory() && child.getName().endsWith(".dist-info")) {
                count++;
            }
        }
        return count;
    }

    static String humanSize(long bytes) {
        if (bytes >= 1024L * 1024L) {
            return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0);
        }
        if (bytes >= 1024L) {
            return String.format(java.util.Locale.ROOT, "%.0f KB", bytes / 1024.0);
        }
        return bytes + " B";
    }
}
