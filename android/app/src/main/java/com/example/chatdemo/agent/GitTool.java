package com.example.chatdemo.agent;

import android.content.Context;
import android.util.Log;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.Status;
import org.eclipse.jgit.api.errors.GitAPIException;
import org.eclipse.jgit.diff.DiffEntry;
import org.eclipse.jgit.diff.DiffFormatter;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.CredentialsProvider;
import org.eclipse.jgit.transport.PushResult;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.RemoteRefUpdate;
import org.eclipse.jgit.transport.UsernamePasswordCredentialsProvider;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * phone_git：内置 JGit 的 git 操作（不依赖 Termux，也没有 git 可执行文件）。
 *
 * 支持本地与 http(s) 仓库：clone / status / add / commit / log / diff / branch /
 * checkout / pull / push / remote。认证用用户名 + 密码/Token。
 *
 * 边界（要在工具描述里说清，模型才不会瞎试）：
 * - 不支持 git+ssh（没有引入 JGit 的 ssh 传输包；传文件用 phone_ssh）
 * - 不支持 git-lfs、submodule 只有基础能力、hooks 不执行
 */
public final class GitTool {

    public static final String NAME = "phone_git";
    private static final String TAG = "DlaGit";
    private static final int DEFAULT_TIMEOUT_S = 60;
    private static final int MAX_TIMEOUT_S = 600;

    static {
        // JGit 会读 user.home / user.name 找全局配置；Android 上这两个通常是空的
        if (System.getProperty("user.home") == null) {
            System.setProperty("user.home", "/data/local/tmp");
        }
        if (System.getProperty("user.name") == null) {
            System.setProperty("user.name", "dla");
        }
    }

    private GitTool() {}

    public static boolean isGit(String name) {
        return NAME.equals(name);
    }

    public static JSONObject spec() throws Exception {
        JSONObject properties = new JSONObject();
        properties.put("action", new JSONObject()
                .put("type", "string")
                .put("enum", new JSONArray()
                        .put("clone").put("init").put("status").put("add").put("commit")
                        .put("log").put("diff").put("branch").put("checkout")
                        .put("pull").put("push").put("remote"))
                .put("description", "要执行的 git 操作"));
        properties.put("path", new JSONObject()
                .put("type", "string")
                .put("description", "仓库目录；相对路径按 DLA 的 home 解析。clone 时是目标目录"));
        properties.put("url", new JSONObject()
                .put("type", "string").put("description", "clone 用的仓库地址（http/https）"));
        properties.put("message", new JSONObject()
                .put("type", "string").put("description", "commit 说明"));
        properties.put("branch", new JSONObject()
                .put("type", "string").put("description", "分支名（checkout/branch/pull/push/clone 可带）"));
        properties.put("paths", new JSONObject()
                .put("type", "array")
                .put("items", new JSONObject().put("type", "string"))
                .put("description", "add 的文件；不传等于全部（.）"));
        properties.put("all", new JSONObject()
                .put("type", "boolean")
                .put("description", "commit 前先 add 全部改动（默认 false，只提交已 add 的）"));
        properties.put("create", new JSONObject()
                .put("type", "boolean")
                .put("description", "branch/checkout 时新建分支"));
        properties.put("username", new JSONObject()
                .put("type", "string").put("description", "HTTPS 用户名（GitHub/Gitee 可填任意值）"));
        properties.put("password", new JSONObject()
                .put("type", "string").put("description", "HTTPS 密码或个人访问令牌（PAT）"));
        properties.put("remote", new JSONObject()
                .put("type", "string").put("description", "远端名，默认 origin"));
        properties.put("max", new JSONObject()
                .put("type", "number").put("description", "log 返回条数，默认 10，最大 100"));
        properties.put("timeout_s", new JSONObject()
                .put("type", "number").put("description", "超时秒数，默认 60，最大 600"));

        return new JSONObject()
                .put("name", NAME)
                .put("description",
                        "用内置 JGit 做 git 操作（不依赖 Termux）。支持 clone/status/add/commit/log/diff/"
                                + "branch/checkout/pull/push/remote；HTTPS 仓库用 username + password/PAT 认证。"
                                + "不支持 git+ssh（要传文件用 phone_ssh 的 sftp），不支持 LFS，hooks 不执行。"
                                + "path 是仓库目录；clone 时 path 是目标目录（必须不存在或为空）。"
                                + "commit 需要 message；push/pull 需要已配置 remote 或传 url 克隆过。")
                .put("input_schema", new JSONObject()
                        .put("type", "object")
                        .put("properties", properties)
                        .put("required", new JSONArray().put("action")));
    }

    public static McpClient.ToolResult execute(Context context, JSONObject arguments) {
        int timeout = Math.max(10, Math.min(arguments.optInt("timeout_s", DEFAULT_TIMEOUT_S), MAX_TIMEOUT_S));
        return ToolTimeout.run(timeout * 1000L + 20_000L,
                () -> executeInner(context, arguments), "git");
    }

    private static McpClient.ToolResult executeInner(Context context, JSONObject arguments) {
        // JGit 的全局配置查找同样依赖 user.home；Android 上它是空串，先指到应用目录
        System.setProperty("user.home", RuntimeEnv.home(context).getAbsolutePath());
        String action = arguments.optString("action", "").trim().toLowerCase(Locale.ROOT);
        int timeout = Math.max(10, Math.min(arguments.optInt("timeout_s", DEFAULT_TIMEOUT_S), MAX_TIMEOUT_S));
        File path = resolve(context, arguments.optString("path", "."));
        String remote = arguments.optString("remote", "origin");
        CredentialsProvider credentials = credentials(arguments);
        try {
            switch (action) {
                case "clone":
                    return cloneRepo(context, arguments, path, timeout, credentials);
                case "init":
                    return initRepo(path);
                case "status":
                    return status(path);
                case "add":
                    return add(path, arguments.optJSONArray("paths"));
                case "commit":
                    return commit(path, arguments, credentials);
                case "log":
                    return log(path, Math.max(1, Math.min(arguments.optInt("max", 10), 100)));
                case "diff":
                    return diff(path, Math.max(1, Math.min(arguments.optInt("max", 10), 100)));
                case "branch":
                    return branch(path, arguments);
                case "checkout":
                    return checkout(path, arguments);
                case "pull":
                    return pull(path, arguments, timeout, credentials, remote);
                case "push":
                    return push(path, arguments, timeout, credentials, remote);
                case "remote":
                    return remote(path, arguments);
                default:
                    return new McpClient.ToolResult("未知 action：" + action, true);
            }
        } catch (Throwable error) {
            Log.w(TAG, "git " + action + " failed", error);
            return new McpClient.ToolResult("git " + action + " 失败：" + describe(error), true);
        }
    }

    private static McpClient.ToolResult cloneRepo(Context context, JSONObject arguments, File dir,
                                                  int timeout, CredentialsProvider credentials) throws Exception {
        String url = arguments.optString("url", "").trim();
        if (url.isEmpty()) {
            return new McpClient.ToolResult("clone 需要 url。", true);
        }
        if (dir.exists() && (dir.list() != null && dir.list().length > 0)) {
            return new McpClient.ToolResult("目标目录非空：" + dir, true);
        }
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return new McpClient.ToolResult("无法创建目录：" + dir, true);
        }
        org.eclipse.jgit.api.CloneCommand command = Git.cloneRepository()
                .setURI(url)
                .setDirectory(dir)
                .setTimeout(timeout);
        if (credentials != null) {
            command.setCredentialsProvider(credentials);
        }
        String branch = arguments.optString("branch", "").trim();
        if (!branch.isEmpty()) {
            command.setBranch(branch);
        }
        int depth = arguments.optInt("depth", 0);
        if (depth > 0) {
            command.setDepth(depth);
        }
        try (Git ignored = command.call()) {
            return new McpClient.ToolResult("已克隆 " + url + " → " + dir, false);
        }
    }

    private static McpClient.ToolResult initRepo(File dir) throws Exception {
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return new McpClient.ToolResult("无法创建目录：" + dir, true);
        }
        try (Git ignored = Git.init().setDirectory(dir).call()) {
            return new McpClient.ToolResult("已初始化仓库：" + dir, false);
        }
    }

    private static McpClient.ToolResult status(File dir) throws Exception {
        try (Git git = open(dir)) {
            Status status = git.status().call();
            StringBuilder text = new StringBuilder();
            text.append("分支 ").append(git.getRepository().getBranch())
                    .append(status.isClean() ? " · 干净" : " · 有改动").append('\n');
            appendList(text, "新增(staged)", status.getAdded(), 40);
            appendList(text, "修改(staged)", status.getChanged(), 40);
            appendList(text, "修改(未staged)", status.getModified(), 40);
            appendList(text, "删除(staged)", status.getRemoved(), 40);
            appendList(text, "缺失", status.getMissing(), 40);
            appendList(text, "未跟踪", status.getUntracked(), 40);
            appendList(text, "冲突", status.getConflicting(), 40);
            return new McpClient.ToolResult(text.toString().trim(), false);
        }
    }

    private static McpClient.ToolResult add(File dir, JSONArray paths) throws Exception {
        try (Git git = open(dir)) {
            List<String> list = new ArrayList<>();
            if (paths != null && paths.length() > 0) {
                for (int i = 0; i < paths.length(); i++) {
                    list.add(paths.optString(i));
                }
            } else {
                list.add(".");
            }
            for (String pattern : list) {
                git.add().addFilepattern(pattern).call();
                git.add().setUpdate(true).addFilepattern(pattern).call();
            }
            return new McpClient.ToolResult("已 add：" + String.join(", ", list), false);
        }
    }

    private static McpClient.ToolResult commit(File dir, JSONObject arguments,
                                               CredentialsProvider ignored) throws Exception {
        String message = arguments.optString("message", "").trim();
        if (message.isEmpty()) {
            return new McpClient.ToolResult("commit 需要 message。", true);
        }
        try (Git git = open(dir)) {
            if (arguments.optBoolean("all", false)) {
                git.add().addFilepattern(".").call();
                git.add().setUpdate(true).addFilepattern(".").call();
            }
            String name = arguments.optString("author_name", "DLA");
            String email = arguments.optString("author_email", "dla@localhost");
            PersonIdent author = new PersonIdent(name, email);
            RevCommit commit = git.commit().setMessage(message).setAuthor(author).setCommitter(author).call();
            return new McpClient.ToolResult("已提交 " + commit.abbreviate(8).name()
                    + " · " + message + "\n分支 " + git.getRepository().getBranch(), false);
        }
    }

    private static McpClient.ToolResult log(File dir, int max) throws Exception {
        try (Git git = open(dir)) {
            StringBuilder text = new StringBuilder();
            int count = 0;
            for (RevCommit commit : git.log().setMaxCount(max).call()) {
                text.append(commit.abbreviate(8).name()).append(' ')
                        .append(commit.getAuthorIdent().getName()).append(" · ")
                        .append(commit.getShortMessage()).append('\n');
                count++;
            }
            if (count == 0) {
                return new McpClient.ToolResult("仓库还没有提交。", false);
            }
            return new McpClient.ToolResult(text.toString().trim(), false);
        }
    }

    private static McpClient.ToolResult diff(File dir, int max) throws Exception {
        try (Git git = open(dir)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (DiffFormatter formatter = new DiffFormatter(out)) {
                formatter.setRepository(git.getRepository());
                List<DiffEntry> entries = git.diff().call();
                if (entries.isEmpty()) {
                    return new McpClient.ToolResult("工作区没有未提交的改动。", false);
                }
                if (entries.size() > max) {
                    entries = entries.subList(0, max);
                }
                for (DiffEntry entry : entries) {
                    formatter.format(entry);
                }
            }
            String text = out.toString(StandardCharsets.UTF_8.name());
            if (text.length() > 12_000) {
                text = text.substring(0, 12_000) + "\n…（diff 已截断）";
            }
            return new McpClient.ToolResult(text.trim(), false);
        }
    }

    private static McpClient.ToolResult branch(File dir, JSONObject arguments) throws Exception {
        try (Git git = open(dir)) {
            String name = arguments.optString("branch", "").trim();
            boolean create = arguments.optBoolean("create", false);
            if (!name.isEmpty() && create) {
                git.branchCreate().setName(name).call();
                return new McpClient.ToolResult("已创建分支 " + name, false);
            }
            if (!name.isEmpty() && arguments.optBoolean("delete", false)) {
                git.branchDelete().setBranchNames(name).setForce(true).call();
                return new McpClient.ToolResult("已删除分支 " + name, false);
            }
            String current = git.getRepository().getBranch();
            StringBuilder text = new StringBuilder("分支：\n");
            for (Ref ref : git.branchList().call()) {
                String branch = Repository.shortenRefName(ref.getName());
                text.append(branch.equals(current) ? "* " : "  ").append(branch).append('\n');
            }
            return new McpClient.ToolResult(text.toString().trim(), false);
        }
    }

    private static McpClient.ToolResult checkout(File dir, JSONObject arguments) throws Exception {
        String name = arguments.optString("branch", "").trim();
        if (name.isEmpty()) {
            return new McpClient.ToolResult("checkout 需要 branch。", true);
        }
        try (Git git = open(dir)) {
            var command = git.checkout().setName(name);
            if (arguments.optBoolean("create", false)) {
                command.setCreateBranch(true);
            }
            command.call();
            return new McpClient.ToolResult("已切换到 " + name, false);
        }
    }

    private static McpClient.ToolResult pull(File dir, JSONObject arguments, int timeout,
                                             CredentialsProvider credentials, String remote) throws Exception {
        try (Git git = open(dir)) {
            var command = git.pull().setTimeout(timeout).setRemote(remote);
            if (credentials != null) {
                command.setCredentialsProvider(credentials);
            }
            String branch = arguments.optString("branch", "").trim();
            if (!branch.isEmpty()) {
                command.setRemoteBranchName(branch);
            }
            var result = command.call();
            return new McpClient.ToolResult("pull " + (result.isSuccessful() ? "成功" : "未成功"),
                    !result.isSuccessful());
        }
    }

    private static McpClient.ToolResult push(File dir, JSONObject arguments, int timeout,
                                             CredentialsProvider credentials, String remote) throws Exception {
        try (Git git = open(dir)) {
            var command = git.push().setTimeout(timeout).setRemote(remote);
            if (credentials != null) {
                command.setCredentialsProvider(credentials);
            }
            String branch = arguments.optString("branch", "").trim();
            if (!branch.isEmpty()) {
                command.setRefSpecs(new RefSpec("refs/heads/" + branch + ":refs/heads/" + branch));
            }
            StringBuilder text = new StringBuilder();
            boolean ok = true;
            for (PushResult result : command.call()) {
                for (RemoteRefUpdate update : result.getRemoteUpdates()) {
                    text.append(update.getRemoteName()).append(": ").append(update.getStatus()).append('\n');
                    if (update.getStatus() != RemoteRefUpdate.Status.OK
                            && update.getStatus() != RemoteRefUpdate.Status.UP_TO_DATE) {
                        ok = false;
                        if (update.getMessage() != null) {
                            text.append("  ").append(update.getMessage()).append('\n');
                        }
                    }
                }
            }
            return new McpClient.ToolResult(text.toString().trim(), !ok);
        }
    }

    private static McpClient.ToolResult remote(File dir, JSONObject arguments) throws Exception {
        try (Git git = open(dir)) {
            String name = arguments.optString("remote", "").trim();
            String url = arguments.optString("url", "").trim();
            if (!name.isEmpty() && !url.isEmpty()) {
                git.remoteAdd().setName(name).setUri(new org.eclipse.jgit.transport.URIish(url)).call();
                return new McpClient.ToolResult("已添加远端 " + name + " → " + url, false);
            }
            StringBuilder text = new StringBuilder("远端：\n");
            var remotes = git.remoteList().call();
            if (remotes.isEmpty()) {
                return new McpClient.ToolResult("没有配置远端。", false);
            }
            for (var item : remotes) {
                text.append(item.getName()).append(" → ").append(item.getURIs()).append('\n');
            }
            return new McpClient.ToolResult(text.toString().trim(), false);
        }
    }

    private static Git open(File dir) throws Exception {
        if (!dir.isDirectory()) {
            throw new IllegalArgumentException("目录不存在：" + dir);
        }
        Repository repository = new FileRepositoryBuilder().findGitDir(dir).build();
        if (repository.getDirectory() == null) {
            throw new IllegalArgumentException("不是 git 仓库（没有 .git）：" + dir);
        }
        return new Git(repository);
    }

    private static CredentialsProvider credentials(JSONObject arguments) {
        String username = arguments.optString("username", "").trim();
        String password = arguments.optString("password", "");
        if (username.isEmpty() && password.isEmpty()) {
            return null;
        }
        return new UsernamePasswordCredentialsProvider(username, password);
    }

    private static File resolve(Context context, String path) {
        String value = path == null || path.trim().isEmpty() ? "." : path.trim();
        File file = new File(value);
        if (!file.isAbsolute()) {
            file = new File(RuntimeEnv.home(context), value);
        }
        return file;
    }

    private static void appendList(StringBuilder text, String label, java.util.Set<String> items, int max) {
        if (items == null || items.isEmpty()) {
            return;
        }
        text.append(label).append("（").append(items.size()).append("）：");
        int count = 0;
        for (String item : items) {
            if (count >= max) {
                text.append(" …");
                break;
            }
            if (count > 0) {
                text.append(", ");
            }
            text.append(item);
            count++;
        }
        text.append('\n');
    }

    private static String describe(Throwable error) {
        String message = error.getMessage();
        if (message == null || message.isEmpty()) {
            message = error.getClass().getSimpleName();
        }
        if (message.length() > 800) {
            message = message.substring(0, 800) + "…";
        }
        if (error instanceof GitAPIException) {
            return message;
        }
        return message;
    }
}
