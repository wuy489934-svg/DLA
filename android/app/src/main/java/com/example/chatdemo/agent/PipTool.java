package com.example.chatdemo.agent;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * phone_pip：给内置 CPython 安装纯 Python 包。
 *
 * 没有 pip 命令（Python 跑在进程内，不是 shell 里的 python3），所以这里直接按
 * PyPI JSON API 解析、下载 wheel、校验 SHA-256、解到 files/py；
 * phone_py 每次执行前会把 files/py 插进 sys.path，装完就能 import。
 *
 * 边界：只装 py3-none-any 纯轮子。带 C 扩展的包（numpy / pillow / lxml…）
 * 需要 Chaquopy 在构建期编译，运行时装不了——这一点必须如实告诉模型，别让它反复试。
 */
public final class PipTool {

    public static final String NAME = "phone_pip";
    private static final int MAX_PACKAGES = 40;
    private static final int MAX_DEPTH = 4;

    private PipTool() {}

    public static boolean isPip(String name) {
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
                .put("description", "包名，可带版本，例如 `requests` / `httpx==0.27.2`；install/remove 必填"));
        properties.put("index", new JSONObject()
                .put("type", "string")
                .put("description", "可选，PyPI JSON API 根地址，默认 https://pypi.org"));
        properties.put("timeout_ms", new JSONObject()
                .put("type", "number")
                .put("description", "整体超时毫秒，默认 120000，最大 600000"));

        return new JSONObject()
                .put("name", NAME)
                .put("description",
                        "给内置 CPython 3.12 安装纯 Python 包（不依赖 Termux、没有 pip 命令）。"
                                + "装好的包在 files/py，phone_py 里直接 import。"
                                + "只支持纯 Python 轮子（py3-none-any）：requests / httpx / bs4 / pyyaml 这类可以；"
                                + "numpy / pillow / lxml 这类带 C 扩展的装不了（需要构建期打包），不要反复重试。"
                                + "会自动解析纯 Python 依赖。list 不需要联网。")
                .put("input_schema", new JSONObject()
                        .put("type", "object")
                        .put("properties", properties));
    }

    public static McpClient.ToolResult execute(Context context, JSONObject arguments) {
        String action = arguments.optString("action", "list").trim().toLowerCase();
        String spec = arguments.optString("package", "").trim();
        String index = arguments.optString("index", "https://pypi.org").trim();
        long timeout = Math.max(15_000L, Math.min(arguments.optLong("timeout_ms", 120_000L), 600_000L));
        try {
            switch (action) {
                case "list":
                    return new McpClient.ToolResult(list(context), false);
                case "remove":
                    return remove(context, spec);
                case "install":
                    long budget = timeout + 20_000L;
                    return ToolTimeout.run(budget,
                            () -> install(context, spec, index, timeout), "pip install");
                default:
                    return new McpClient.ToolResult("未知 action：" + action + "（可用 install / list / remove）", true);
            }
        } catch (Throwable error) {
            return new McpClient.ToolResult("pip 操作失败：" + error, true);
        }
    }

    private static McpClient.ToolResult install(Context context, String spec, String index, long timeout)
            throws Exception {
        if (spec.isEmpty()) {
            return new McpClient.ToolResult("请给出要安装的包名，例如 requests。", true);
        }
        long deadline = System.currentTimeMillis() + timeout;
        File site = RuntimeEnv.pySite(context);
        StringBuilder log = new StringBuilder();
        List<String> installed = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        try {
            installOne(spec, site, index, deadline, log, installed, skipped, visited, 0);
        } catch (PayloadException error) {
            log.append("失败：").append(error.getMessage()).append('\n');
        }
        if (!installed.isEmpty()) {
            writeManifest(site, installedSnapshot(site));
        }
        StringBuilder text = new StringBuilder();
        text.append(installed.isEmpty() ? "没有安装新包" : "已安装 " + installed.size() + " 个包")
                .append(" · files/py\n");
        for (String item : installed) {
            text.append("+ ").append(item).append('\n');
        }
        if (!skipped.isEmpty()) {
            text.append("跳过（已存在或不满足条件）：").append(String.join(", ", skipped)).append('\n');
        }
        text.append("--- 过程 ---\n").append(log.toString().trim());
        if (!installed.isEmpty()) {
            text.append("\n提示：phone_py 里直接 import；带 C 扩展的包不支持，别反复重试。");
        }
        return new McpClient.ToolResult(text.toString(), installed.isEmpty() && log.indexOf("失败") >= 0);
    }

    private static void installOne(String spec, File site, String index, long deadline,
                                   StringBuilder log, List<String> installed, List<String> skipped,
                                   Set<String> visited, int depth) throws Exception {
        if (depth > MAX_DEPTH || installed.size() >= MAX_PACKAGES) {
            return;
        }
        if (System.currentTimeMillis() > deadline) {
            throw new PayloadException("超时：安装超过时间预算");
        }
        String name = spec;
        String version = "";
        int eq = spec.indexOf("==");
        if (eq > 0) {
            name = spec.substring(0, eq).trim();
            version = spec.substring(eq + 2).trim();
        }
        name = name.trim();
        String normalized = normalize(name);
        if (name.isEmpty() || !visited.add(normalized)) {
            return;
        }
        if (isInstalled(site, normalized)) {
            skipped.add(name);
            return;
        }

        String url = index.replaceAll("/+$", "") + "/pypi/" + name
                + (version.isEmpty() ? "" : "/" + version) + "/json";
        log.append("解析 ").append(url).append('\n');
        JSONObject json = getJson(url);
        JSONObject info = json.optJSONObject("info");
        if (info == null) {
            throw new PayloadException("PyPI 没有返回 " + name + " 的元数据");
        }
        String resolved = info.optString("version", version);
        JSONObject chosen = chooseWheel(json.optJSONArray("urls"));
        if (chosen == null) {
            throw new PayloadException(name + " " + resolved
                    + " 没有纯 Python 轮子（py3-none-any）；带 C 扩展的包需要构建期打包，运行时装不了。");
        }
        String filename = chosen.optString("filename");
        String downloadUrl = chosen.optString("url");
        String expected = chosen.optJSONObject("digests") == null ? ""
                : chosen.optJSONObject("digests").optString("sha256", "");
        log.append("下载 ").append(filename).append('\n');

        File cache = new File(site, ".wheels");
        if (!cache.isDirectory() && !cache.mkdirs()) {
            throw new PayloadException("无法创建 wheel 缓存目录");
        }
        File wheel = new File(cache, filename);
        download(downloadUrl, wheel, expected, deadline);
        int files = unzip(wheel, site);
        log.append("解开 ").append(files).append(" 个文件\n");
        // noinspection ResultOfMethodCallIgnored
        wheel.delete();
        installed.add(name + " " + resolved);

        JSONArray requires = info.optJSONArray("requires_dist");
        if (requires != null) {
            for (int i = 0; i < requires.length(); i++) {
                String requirement = requires.optString(i, "");
                if (requirement.isEmpty()) {
                    continue;
                }
                String dependency = dependencyName(requirement);
                if (dependency.isEmpty()) {
                    continue;
                }
                installOne(dependency, site, index, deadline, log, installed, skipped, visited, depth + 1);
            }
        }
    }

    private static JSONObject chooseWheel(JSONArray urls) {
        if (urls == null) {
            return null;
        }
        JSONObject fallback = null;
        for (int i = 0; i < urls.length(); i++) {
            JSONObject item = urls.optJSONObject(i);
            if (item == null || item.optBoolean("yanked", false)) {
                continue;
            }
            String filename = item.optString("filename", "").toLowerCase(Locale.ROOT);
            if (!filename.endsWith(".whl")) {
                continue;
            }
            if (filename.contains("-py3-none-any.whl") || filename.contains("-py2.py3-none-any.whl")) {
                return item;
            }
            if (fallback == null && filename.contains("none-any")) {
                fallback = item;
            }
        }
        return fallback;
    }

    /** `foo-bar (>=1.0) ; python_version < "3.9"` → `foo-bar`；不满足 marker 或只属于 extra 时返回空 */
    private static String dependencyName(String requirement) {
        String body = requirement;
        int semicolon = body.indexOf(';');
        String marker = "";
        if (semicolon >= 0) {
            marker = body.substring(semicolon + 1).trim();
            body = body.substring(0, semicolon).trim();
        }
        if (marker.contains("extra ==")) {
            return "";
        }
        if (!marker.isEmpty() && !markerMatches(marker)) {
            return "";
        }
        int cut = body.length();
        for (char symbol : new char[]{'[', '(', '<', '>', '=', '!', '~', ' '}) {
            int at = body.indexOf(symbol);
            if (at >= 0 && at < cut) {
                cut = at;
            }
        }
        String name = body.substring(0, cut).trim();
        if (name.isEmpty()) {
            return "";
        }
        String version = "";
        int eq = body.indexOf("==");
        if (eq >= 0) {
            version = body.substring(eq + 2).trim();
            int next = version.indexOf(';');
            if (next >= 0) {
                version = version.substring(0, next).trim();
            }
            if (!version.isEmpty() && Character.isDigit(version.charAt(0))) {
                return name + "==" + version;
            }
        }
        return name;
    }

    /** 极简 marker 求值：支持 ==/!=/>=/<=/>/<、and/or；未知标记按「满足」处理 */
    private static boolean markerMatches(String marker) {
        for (String orPart : splitTop(marker, " or ")) {
            boolean all = true;
            for (String andPart : splitTop(orPart, " and ")) {
                if (!comparison(andPart.trim())) {
                    all = false;
                    break;
                }
            }
            if (all) {
                return true;
            }
        }
        return false;
    }

    private static List<String> splitTop(String text, String separator) {
        List<String> parts = new ArrayList<>();
        int start = 0;
        while (true) {
            int at = text.indexOf(separator, start);
            if (at < 0) {
                parts.add(text.substring(start));
                return parts;
            }
            parts.add(text.substring(start, at));
            start = at + separator.length();
        }
    }

    private static boolean comparison(String expression) {
        String cleaned = expression.replace("(", "").replace(")", "").trim();
        String[] operators = {">=", "<=", "==", "!=", ">", "<"};
        for (String operator : operators) {
            int at = cleaned.indexOf(operator);
            if (at <= 0) {
                continue;
            }
            String left = cleaned.substring(0, at).trim();
            String right = cleaned.substring(at + operator.length()).trim().replace("\"", "").replace("'", "");
            String actual = markerValue(left);
            if (actual == null) {
                return true;
            }
            int compare = compareVersion(actual, right);
            switch (operator) {
                case ">=":
                    return compare >= 0;
                case "<=":
                    return compare <= 0;
                case "==":
                    return compare == 0;
                case "!=":
                    return compare != 0;
                case ">":
                    return compare > 0;
                case "<":
                    return compare < 0;
                default:
                    return true;
            }
        }
        return true;
    }

    private static String markerValue(String key) {
        switch (key) {
            case "python_version":
                return "3.12";
            case "python_full_version":
                return "3.12.0";
            case "sys_platform":
            case "platform_system":
            case "os_name":
                return "linux";
            case "platform_machine":
                return "aarch64";
            default:
                return null;
        }
    }

    private static int compareVersion(String left, String right) {
        String[] a = left.split("[.\\-+]");
        String[] b = right.split("[.\\-+]");
        int count = Math.max(a.length, b.length);
        for (int i = 0; i < count; i++) {
            int x = i < a.length ? number(a[i]) : 0;
            int y = i < b.length ? number(b[i]) : 0;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return 0;
    }

    private static int number(String value) {
        try {
            return Integer.parseInt(value.replaceAll("[^0-9].*$", ""));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static void download(String url, File target, String expectedSha256, long deadline) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(20_000);
        connection.setReadTimeout(60_000);
        connection.setRequestProperty("User-Agent", "DLA-Android/26.11 (phone_pip)");
        connection.setInstanceFollowRedirects(true);
        try {
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new PayloadException("下载失败 HTTP " + code + "：" + url);
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = connection.getInputStream();
                 FileOutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[64 * 1024];
                long total = 0;
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    out.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    total += read;
                    if (System.currentTimeMillis() > deadline) {
                        throw new PayloadException("下载超时");
                    }
                    if (total > 80L * 1024 * 1024) {
                        throw new PayloadException("包太大（> 80 MB），已放弃");
                    }
                }
            }
            if (!expectedSha256.isEmpty()) {
                String actual = hex(digest.digest());
                if (!actual.equalsIgnoreCase(expectedSha256)) {
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                    throw new PayloadException("SHA-256 校验失败：" + url);
                }
            }
        } finally {
            connection.disconnect();
        }
    }

    private static JSONObject getJson(String url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(20_000);
        connection.setReadTimeout(45_000);
        connection.setRequestProperty("User-Agent", "DLA-Android/26.11 (phone_pip)");
        connection.setRequestProperty("Accept", "application/json");
        try {
            int code = connection.getResponseCode();
            if (code == 404) {
                throw new PayloadException("PyPI 上没有这个包（404）：" + url);
            }
            if (code < 200 || code >= 300) {
                throw new PayloadException("PyPI 返回 HTTP " + code);
            }
            try (InputStream in = connection.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    out.write(buffer, 0, read);
                    if (out.size() > 8 * 1024 * 1024) {
                        throw new PayloadException("PyPI 响应过大");
                    }
                }
                return new JSONObject(new String(out.toByteArray(), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
        }
    }

    private static int unzip(File wheel, File site) throws Exception {
        String sitePath = site.getCanonicalPath();
        int count = 0;
        try (ZipFile zip = new ZipFile(wheel)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (name.endsWith("/")) {
                    continue;
                }
                File target = new File(sitePath, name);
                String targetPath = target.getCanonicalPath();
                if (!targetPath.startsWith(sitePath + File.separator)) {
                    continue;
                }
                File parent = target.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new PayloadException("无法创建目录：" + parent);
                }
                try (InputStream in = zip.getInputStream(entry);
                     FileOutputStream out = new FileOutputStream(target)) {
                    byte[] buffer = new byte[32 * 1024];
                    int read;
                    while ((read = in.read(buffer)) >= 0) {
                        out.write(buffer, 0, read);
                    }
                }
                count++;
            }
        }
        return count;
    }

    private static String list(Context context) throws Exception {
        File site = RuntimeEnv.pySite(context);
        File[] children = site.listFiles();
        List<String> lines = new ArrayList<>();
        if (children != null) {
            for (File child : children) {
                if (!child.isDirectory() || !child.getName().endsWith(".dist-info")) {
                    continue;
                }
                String name = child.getName().substring(0, child.getName().length() - ".dist-info".length());
                lines.add(name);
            }
        }
        java.util.Collections.sort(lines);
        StringBuilder text = new StringBuilder();
        text.append("files/py：").append(lines.size()).append(" 个包（sys.path 已包含）\n");
        if (lines.isEmpty()) {
            text.append("还没有装包。用 phone_pip action=install 安装纯 Python 包。");
            return text.toString();
        }
        for (String line : lines) {
            text.append("- ").append(line).append('\n');
        }
        return text.toString();
    }

    private static McpClient.ToolResult remove(Context context, String name) throws Exception {
        if (name.isEmpty()) {
            return new McpClient.ToolResult("请给出要卸载的包名。", true);
        }
        File site = RuntimeEnv.pySite(context);
        String normalized = normalize(name);
        File chosen = null;
        File[] children = site.listFiles();
        if (children != null) {
            for (File child : children) {
                if (!child.isDirectory() || !child.getName().endsWith(".dist-info")) {
                    continue;
                }
                String base = child.getName().substring(0, child.getName().length() - ".dist-info".length());
                int dash = base.indexOf('-');
                String packageName = dash > 0 ? base.substring(0, dash) : base;
                if (normalize(packageName).equals(normalized)) {
                    chosen = child;
                    break;
                }
            }
        }
        if (chosen == null) {
            return new McpClient.ToolResult("没有找到已安装的包：" + name, true);
        }
        int removed = 0;
        File record = new File(chosen, "RECORD");
        if (record.isFile()) {
            String sitePath = site.getCanonicalPath();
            for (String line : Files.readAllLines(record.toPath(), StandardCharsets.UTF_8)) {
                String path = line.split(",")[0].trim();
                if (path.isEmpty()) {
                    continue;
                }
                File file = new File(sitePath, path);
                String canonical = file.getCanonicalPath();
                if (!canonical.startsWith(sitePath + File.separator)) {
                    continue;
                }
                if (file.isFile() && file.delete()) {
                    removed++;
                }
            }
        }
        deleteDir(chosen);
        writeManifest(site, installedSnapshot(site));
        return new McpClient.ToolResult("已卸载 " + name + "（删除 " + removed + " 个文件）", false);
    }

    private static void deleteDir(File dir) {
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory()) {
                    deleteDir(child);
                } else {
                    //noinspection ResultOfMethodCallIgnored
                    child.delete();
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        dir.delete();
    }

    private static boolean isInstalled(File site, String normalized) {
        File[] children = site.listFiles();
        if (children == null) {
            return false;
        }
        for (File child : children) {
            if (!child.isDirectory() || !child.getName().endsWith(".dist-info")) {
                continue;
            }
            String base = child.getName().substring(0, child.getName().length() - ".dist-info".length());
            int dash = base.indexOf('-');
            String packageName = dash > 0 ? base.substring(0, dash) : base;
            if (normalize(packageName).equals(normalized)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> installedSnapshot(File site) {
        List<String> result = new ArrayList<>();
        File[] children = site.listFiles();
        if (children == null) {
            return result;
        }
        for (File child : children) {
            if (child.isDirectory() && child.getName().endsWith(".dist-info")) {
                result.add(child.getName().substring(0, child.getName().length() - ".dist-info".length()));
            }
        }
        java.util.Collections.sort(result);
        return result;
    }

    private static void writeManifest(File site, List<String> packages) {
        try {
            JSONObject json = new JSONObject();
            json.put("updated", System.currentTimeMillis());
            JSONArray array = new JSONArray();
            for (String item : packages) {
                array.put(item);
            }
            json.put("packages", array);
            Files.write(new File(site, ".dla-pip.json").toPath(),
                    json.toString(2).getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {
            // manifest 只是给人看的，失败不影响安装
        }
    }

    private static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("[-_.]+", "-");
    }

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            text.append(String.format(Locale.ROOT, "%02x", value));
        }
        return text.toString();
    }

    /** 业务失败：当作可读错误返回，不打印堆栈 */
    private static final class PayloadException extends Exception {
        PayloadException(String message) {
            super(message);
        }
    }
}
