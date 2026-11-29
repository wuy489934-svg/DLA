package com.example.chatdemo.agent;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * phone_npm：用内置 Node 跑内置 npm，安装纯 JavaScript 包。
 *
 * npm 自己就是 JS：APK 里带一份官方 tarball（assets/npm），首次使用时解到 files/npm，
 * 之后 `node files/npm/bin/npm-cli.js` 即可。装好的包落在 files/node_modules，
 * 正好是 NodeTool 已设置的 NODE_PATH，phone_js 里可以直接 require。
 *
 * 边界：只能装纯 JS 包。带原生模块（node-gyp / prebuild）的包会失败，
 * 因为设备上没有编译器，而且编译产物在应用目录里也不能执行。
 */
public final class NpmTool {

    public static final String NAME = "phone_npm";
    private static final String TAG = "DlaNpm";
    private static final int DEFAULT_TIMEOUT = 180_000;
    private static final int MAX_TIMEOUT = 600_000;

    private NpmTool() {}

    public static boolean isNpm(String name) {
        return NAME.equals(name);
    }

    public static JSONObject spec() throws Exception {
        JSONObject properties = new JSONObject();
        properties.put("action", new JSONObject()
                .put("type", "string")
                .put("enum", new JSONArray().put("install").put("list").put("remove"))
                .put("description", "install=装包；list=看已装；remove=卸载"));
        properties.put("package", new JSONObject()
                .put("type", "string")
                .put("description", "包名，可带版本，例如 `lodash` / `dayjs@1.11.13`；install/remove 必填"));
        properties.put("registry", new JSONObject()
                .put("type", "string")
                .put("description", "可选，npm registry，默认 https://registry.npmjs.org；网络慢时可用 https://registry.npmmirror.com"));
        properties.put("timeout_ms", new JSONObject()
                .put("type", "number")
                .put("description", "超时毫秒，默认 180000，最大 600000"));

        return new JSONObject()
                .put("name", NAME)
                .put("description",
                        "用内置 Node 的 npm 安装纯 JavaScript 包（不依赖 Termux）。"
                                + "装好的包在 files/node_modules，phone_js 里可直接 require('包名')。"
                                + "只支持纯 JS：需要编译原生模块的包（sharp / better-sqlite3 / canvas 等）会失败，"
                                + "这不是网络问题，换纯 JS 的替代包。"
                                + "list 不需要联网。安装可能较慢，超时默认 180 秒。")
                .put("input_schema", new JSONObject()
                        .put("type", "object")
                        .put("properties", properties));
    }

    public static McpClient.ToolResult execute(Context context, JSONObject arguments) {
        String action = arguments.optString("action", "list").trim().toLowerCase();
        String name = arguments.optString("package", "").trim();
        String registry = arguments.optString("registry", "").trim();
        int timeout = Math.max(10_000, Math.min(arguments.optInt("timeout_ms", DEFAULT_TIMEOUT), MAX_TIMEOUT));

        try {
            RuntimeEnv.ensureLinks(context);
            if (!RuntimeEnv.nodeReady(context)) {
                return new McpClient.ToolResult("内置 Node 不可用（libdshnode.so 缺失），无法运行 npm。", true);
            }
            switch (action) {
                case "list":
                    return new McpClient.ToolResult(list(context), false);
                case "install":
                    return install(context, name, registry, timeout);
                case "remove":
                    return remove(context, name, timeout);
                default:
                    return new McpClient.ToolResult("未知 action：" + action + "（可用 install / list / remove）", true);
            }
        } catch (Throwable error) {
            Log.w(TAG, "npm failed", error);
            return new McpClient.ToolResult("npm 操作失败：" + error, true);
        }
    }

    private static McpClient.ToolResult install(Context context, String name, String registry, int timeout)
            throws Exception {
        if (name.isEmpty()) {
            return new McpClient.ToolResult("请给出要安装的包名，例如 lodash。", true);
        }
        File npm = ensureNpm(context);
        if (npm == null) {
            return new McpClient.ToolResult("内置 npm 解包失败（assets/npm 里没有 tarball？）。", true);
        }
        StringBuilder command = new StringBuilder();
        command.append("node ").append(ProcessRunner.quote(new File(npm, "bin/npm-cli.js").getAbsolutePath()));
        command.append(" install ").append(ProcessRunner.quote(name));
        command.append(" --prefix ").append(ProcessRunner.quote(context.getFilesDir().getAbsolutePath()));
        // 不用 --no-save：npm 需要 package.json 记录已装依赖，否则下一次安装会把上一个包当
        // extraneous 清掉（曾经出现「装 debug 时把 is-number 删了」）。
        command.append(" --no-audit --no-fund --loglevel=error");
        if (!registry.isEmpty()) {
            command.append(" --registry ").append(ProcessRunner.quote(registry));
        }
        ProcessRunner.Result result = run(context, command.toString(), timeout);
        StringBuilder text = new StringBuilder();
        text.append(result.exit == 0 ? "安装完成" : "安装失败")
                .append(" · ").append(result.ms).append(" ms · 退出码 ").append(result.exit).append('\n');
        text.append("--- npm 输出 ---\n").append(result.stdout.trim().isEmpty() ? "（无）" : result.stdout.trim());
        if (!result.stderr.trim().isEmpty()) {
            text.append("\n--- stderr ---\n").append(result.stderr.trim());
        }
        if (result.exit == 0) {
            text.append("\n提示：在 phone_js 里直接 require('").append(packageRoot(name))
                    .append("') 即可；list 可确认版本。");
        } else {
            text.append("\n排查：① 纯 JS 包才能装；② 网络/registry 是否可达；③ 包名拼写。");
        }
        return new McpClient.ToolResult(text.toString(), result.exit != 0);
    }

    private static McpClient.ToolResult remove(Context context, String name, int timeout) throws Exception {
        if (name.isEmpty()) {
            return new McpClient.ToolResult("请给出要卸载的包名。", true);
        }
        File npm = ensureNpm(context);
        if (npm == null) {
            return new McpClient.ToolResult("内置 npm 解包失败。", true);
        }
        String command = "node " + ProcessRunner.quote(new File(npm, "bin/npm-cli.js").getAbsolutePath())
                + " uninstall " + ProcessRunner.quote(name)
                + " --prefix " + ProcessRunner.quote(context.getFilesDir().getAbsolutePath())
                + " --no-audit --no-fund --loglevel=error";
        ProcessRunner.Result result = run(context, command, timeout);
        StringBuilder text = new StringBuilder();
        text.append(result.exit == 0 ? "已卸载 " : "卸载失败 ")
                .append(name).append(" · 退出码 ").append(result.exit).append('\n');
        text.append(result.stdout.trim());
        if (!result.stderr.trim().isEmpty()) {
            text.append("\n").append(result.stderr.trim());
        }
        return new McpClient.ToolResult(text.toString().trim(), result.exit != 0);
    }

    private static String list(Context context) throws Exception {
        File dir = RuntimeEnv.nodeModules(context);
        List<String> lines = new ArrayList<>();
        collect(dir, "", lines);
        StringBuilder text = new StringBuilder();
        text.append("files/node_modules（NODE_PATH）：").append(lines.size()).append(" 个包\n");
        if (lines.isEmpty()) {
            text.append("还没有装包。用 phone_npm action=install 安装纯 JS 包。");
            return text.toString();
        }
        for (String line : lines) {
            text.append("- ").append(line).append('\n');
        }
        return text.toString();
    }

    private static void collect(File dir, String scope, List<String> lines) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (!child.isDirectory() || child.getName().startsWith(".")) {
                continue;
            }
            if (child.getName().startsWith("@")) {
                collect(child, child.getName() + "/", lines);
                continue;
            }
            String version = readVersion(new File(child, "package.json"));
            lines.add(scope + child.getName() + (version.isEmpty() ? "" : " " + version));
        }
    }

    private static String readVersion(File packageJson) {
        try {
            String text = new String(java.nio.file.Files.readAllBytes(packageJson.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8);
            JSONObject json = new JSONObject(text);
            return json.optString("version", "");
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static ProcessRunner.Result run(Context context, String command, int timeout) throws Exception {
        Map<String, String> env = RuntimeEnv.environment(context);
        env.put("npm_config_cache", new File(context.getFilesDir(), "npm-cache").getAbsolutePath());
        env.put("npm_config_audit", "false");
        env.put("npm_config_fund", "false");
        env.put("npm_config_update_notifier", "false");
        env.put("npm_config_progress", "false");
        return ProcessRunner.run(command, RuntimeEnv.home(context), env, timeout, null);
    }

    /**
     * 确保 files/npm 里有可用的 npm；没有就从 assets 解一份。
     * 返回 npm 根目录（里面有 bin/npm-cli.js），失败返回 null。
     */
    private static synchronized File ensureNpm(Context context) {
        File dir = RuntimeEnv.npmDir(context);
        File cli = new File(dir, "bin/npm-cli.js");
        if (cli.isFile()) {
            return dir;
        }
        AssetManager assets = context.getAssets();
        try {
            String[] candidates = assets.list("npm");
            if (candidates == null || candidates.length == 0) {
                Log.w(TAG, "assets/npm is empty");
                return null;
            }
            String tarball = null;
            for (String candidate : candidates) {
                if (candidate.endsWith(".tgz")) {
                    tarball = candidate;
                    break;
                }
            }
            if (tarball == null) {
                Log.w(TAG, "no .tgz in assets/npm");
                return null;
            }
            long started = System.currentTimeMillis();
            try (InputStream stream = assets.open("npm/" + tarball)) {
                int count = TarGz.extractFromStream(stream, dir, 1);
                Log.i(TAG, "npm extracted: " + count + " files in "
                        + (System.currentTimeMillis() - started) + " ms");
            }
            return cli.isFile() ? dir : null;
        } catch (Throwable error) {
            Log.w(TAG, "extract npm failed", error);
            return null;
        }
    }

    /** `foo@1.2.3` → `foo`；`@scope/foo@1` → `@scope/foo` */
    private static String packageRoot(String spec) {
        int at = spec.lastIndexOf('@');
        if (at > 0) {
            return spec.substring(0, at);
        }
        return spec;
    }
}
