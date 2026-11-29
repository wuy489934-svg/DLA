package com.example.chatdemo.agent;

import android.content.Context;
import android.util.Log;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ClientChannel;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.keyprovider.FileKeyPairProvider;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.util.EnumSet;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * phone_ssh：内置 Apache MINA sshd 的 SSH / SFTP 客户端（纯 Java，不依赖 Termux）。
 *
 * 支持：密码或私钥登录、执行单条命令、上传、下载、列目录。
 * 每次调用新建连接、跑完即关，不做长连接（Agent 场景够用，也不会漏掉后台会话）。
 *
 * 边界：不做交互式 shell（没有终端）；主机密钥默认接受（方便但无法防中间人，
 * 只在可信网络里用）；私钥需要 OpenSSH 格式（PEM/PKCS#8）。
 */
public final class SshTool {

    public static final String NAME = "phone_ssh";
    private static final String TAG = "DlaSsh";
    private static final int DEFAULT_TIMEOUT_S = 30;
    private static final int MAX_TIMEOUT_S = 300;

    private SshTool() {}

    public static boolean isSsh(String name) {
        return NAME.equals(name);
    }

    public static JSONObject spec() throws Exception {
        JSONObject properties = new JSONObject();
        properties.put("action", new JSONObject()
                .put("type", "string")
                .put("enum", new JSONArray().put("exec").put("upload").put("download").put("ls"))
                .put("description", "exec=执行命令；upload=上传；download=下载；ls=列目录"));
        properties.put("host", new JSONObject().put("type", "string").put("description", "主机名或 IP"));
        properties.put("port", new JSONObject().put("type", "number").put("description", "端口，默认 22"));
        properties.put("user", new JSONObject().put("type", "string").put("description", "用户名"));
        properties.put("password", new JSONObject().put("type", "string").put("description", "密码（与 key 二选一）"));
        properties.put("key", new JSONObject()
                .put("type", "string")
                .put("description", "私钥文件路径（OpenSSH/PEM，与 password 二选一）"));
        properties.put("passphrase", new JSONObject()
                .put("type", "string").put("description", "私钥口令（没有就不传）"));
        properties.put("command", new JSONObject()
                .put("type", "string").put("description", "exec 要执行的命令，例如 `uname -a`"));
        properties.put("local", new JSONObject()
                .put("type", "string").put("description", "upload/download 的本机路径（相对路径按 DLA 的 home 解析）"));
        properties.put("remote", new JSONObject()
                .put("type", "string").put("description", "upload/download/ls 的远端路径"));
        properties.put("timeout_s", new JSONObject()
                .put("type", "number").put("description", "超时秒数，默认 30，最大 300"));

        return new JSONObject()
                .put("name", NAME)
                .put("description",
                        "用内置 SSH 客户端连服务器：执行命令、上传/下载文件、列目录（不依赖 Termux）。"
                                + "认证用 password，或 key（私钥文件路径）+ passphrase。"
                                + "exec 返回退出码、stdout、stderr；upload/download 用 local + remote。"
                                + "不是交互式终端，一次只跑一条命令；主机密钥默认接受（可信网络使用）。"
                                + "需要开长服务或交互会话时，说明这是限制，改用 nohup 之类的单命令写法。")
                .put("input_schema", new JSONObject()
                        .put("type", "object")
                        .put("properties", properties)
                        .put("required", new JSONArray().put("action").put("host").put("user")));
    }

    public static McpClient.ToolResult execute(Context context, JSONObject arguments) {
        int timeout = Math.max(5, Math.min(arguments.optInt("timeout_s", DEFAULT_TIMEOUT_S), MAX_TIMEOUT_S));
        // 整次调用再包一层硬超时：DNS / TCP 握手不受 sshd 自己的 verify 时间约束时也不会挂住整轮
        return ToolTimeout.run(timeout * 1000L + 25_000L,
                () -> executeInner(context, arguments), "SSH");
    }

    private static McpClient.ToolResult executeInner(Context context, JSONObject arguments) {
        String action = arguments.optString("action", "exec").trim().toLowerCase(Locale.ROOT);
        String host = arguments.optString("host", "").trim();
        String user = arguments.optString("user", "").trim();
        int port = arguments.optInt("port", 22);
        int timeout = Math.max(5, Math.min(arguments.optInt("timeout_s", DEFAULT_TIMEOUT_S), MAX_TIMEOUT_S));
        if (host.isEmpty() || user.isEmpty()) {
            return new McpClient.ToolResult("需要 host 与 user。", true);
        }
        long timeoutMs = TimeUnit.SECONDS.toMillis(timeout);

        // sshd 的 PathUtils 在类初始化时要求 user.home 存在；Android 上这个属性是空的，
        // 不设就会 ExceptionInInitializerError（No user home folder available），换任何 host 都一样。
        System.setProperty("user.home", RuntimeEnv.home(context).getAbsolutePath());

        SshClient client = null;
        try {
            // 注意：setUpDefaultClient() 的静态初始化在 Android/R8 下也可能抛 Error，
            // 所以它必须放在 try 里，否则错误只剩一个类名、没有原因链。
            client = SshClient.setUpDefaultClient();
            client.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
            client.start();
            try (ClientSession session = client.connect(user, host, port)
                    .verify(TimeUnit.SECONDS.toMillis(15)).getSession()) {
                authenticate(context, session, arguments, timeoutMs);
                switch (action) {
                    case "exec":
                        return exec(session, arguments, timeoutMs);
                    case "upload":
                    case "download":
                        return transfer(context, session, action, arguments);
                    case "ls":
                        return list(session, arguments);
                    default:
                        return new McpClient.ToolResult("未知 action：" + action + "（exec / upload / download / ls）", true);
                }
            }
        } catch (Throwable error) {
            Log.w(TAG, "ssh failed", error);
            return new McpClient.ToolResult("SSH 失败：" + ToolTimeout.describe(error), true);
        } finally {
            if (client != null) {
                try {
                    client.stop();
                } catch (Throwable ignored) {
                    // 关闭失败不影响结果
                }
            }
        }
    }

    private static void authenticate(Context context, ClientSession session, JSONObject arguments,
                                     long timeoutMs) throws Exception {
        String password = arguments.optString("password", "");
        String key = arguments.optString("key", "").trim();
        String passphrase = arguments.optString("passphrase", "");
        if (!password.isEmpty()) {
            session.addPasswordIdentity(password);
        }
        if (!key.isEmpty()) {
            File keyFile = resolve(context, key);
            if (!keyFile.isFile()) {
                throw new IllegalArgumentException("私钥文件不存在：" + keyFile);
            }
            FileKeyPairProvider provider = new FileKeyPairProvider(keyFile.toPath());
            if (!passphrase.isEmpty()) {
                provider.setPasswordFinder(FilePasswordProvider.of(passphrase));
            }
            for (KeyPair pair : provider.loadKeys(session)) {
                session.addPublicKeyIdentity(pair);
            }
        }
        if (password.isEmpty() && key.isEmpty()) {
            throw new IllegalArgumentException("需要 password 或 key（私钥路径）");
        }
        session.auth().verify(timeoutMs);
    }

    private static McpClient.ToolResult exec(ClientSession session, JSONObject arguments, long timeoutMs)
            throws Exception {
        String command = arguments.optString("command", "").trim();
        if (command.isEmpty()) {
            return new McpClient.ToolResult("exec 需要 command。", true);
        }
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        try (ClientChannel channel = session.createExecChannel(command)) {
            channel.setOut(stdout);
            channel.setErr(stderr);
            channel.open().verify(TimeUnit.SECONDS.toMillis(15));
            channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), timeoutMs);
            Integer exit = channel.getExitStatus();
            StringBuilder text = new StringBuilder();
            text.append("退出码 ").append(exit == null ? "未知（超时或连接断开）" : exit).append('\n');
            text.append("--- stdout ---\n").append(orEmpty(trim(stdout)));
            String error = trim(stderr);
            if (!error.isEmpty()) {
                text.append("\n--- stderr ---\n").append(error);
            }
            return new McpClient.ToolResult(text.toString(), exit == null || exit != 0);
        }
    }

    private static McpClient.ToolResult transfer(Context context, ClientSession session, String action,
                                                 JSONObject arguments) throws Exception {
        String local = arguments.optString("local", "").trim();
        String remote = arguments.optString("remote", "").trim();
        if (local.isEmpty() || remote.isEmpty()) {
            return new McpClient.ToolResult(action + " 需要 local 与 remote。", true);
        }
        File localFile = resolve(context, local);
        Path localPath = localFile.toPath();
        try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(session)) {
            if ("upload".equals(action)) {
                if (!localFile.isFile()) {
                    return new McpClient.ToolResult("本机文件不存在：" + localFile, true);
                }
                sftp.put(localPath, remote);
                return new McpClient.ToolResult("已上传 " + localFile + " → " + remote
                        + "（" + PkgTool.humanSize(localFile.length()) + "）", false);
            }
            File parent = localFile.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                return new McpClient.ToolResult("无法创建目录：" + parent, true);
            }
            try (java.io.InputStream in = sftp.read(remote)) {
                java.nio.file.Files.copy(in, localPath,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            return new McpClient.ToolResult("已下载 " + remote + " → " + localFile
                    + "（" + PkgTool.humanSize(localFile.length()) + "）", false);
        }
    }

    private static McpClient.ToolResult list(ClientSession session, JSONObject arguments) throws Exception {
        String remote = arguments.optString("remote", ".").trim();
        StringBuilder text = new StringBuilder();
        try (SftpClient sftp = SftpClientFactory.instance().createSftpClient(session)) {
            int count = 0;
            for (SftpClient.DirEntry entry : sftp.readDir(remote)) {
                if (entry.getFilename().equals(".") || entry.getFilename().equals("..")) {
                    continue;
                }
                if (count++ >= 200) {
                    text.append("…（超过 200 项，已截断）\n");
                    break;
                }
                text.append(entry.getFilename())
                        .append(entry.getAttributes().isDirectory() ? "/" : "")
                        .append("  ").append(PkgTool.humanSize(entry.getAttributes().getSize()))
                        .append('\n');
            }
            if (count == 0) {
                return new McpClient.ToolResult("目录为空或不存在：" + remote, false);
            }
            return new McpClient.ToolResult(remote + "：\n" + text.toString().trim(), false);
        }
    }

    private static File resolve(Context context, String path) {
        File file = new File(path);
        if (!file.isAbsolute()) {
            file = new File(RuntimeEnv.home(context), path);
        }
        return file;
    }

    private static String trim(ByteArrayOutputStream stream) {
        try {
            String value = stream.toString(StandardCharsets.UTF_8.name());
            if (value.length() > 16_000) {
                value = value.substring(0, 16_000) + "\n…（已截断）";
            }
            return value.trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String orEmpty(String value) {
        return value == null || value.isEmpty() ? "（无输出）" : value;
    }

    private static String describe(Throwable error) {
        StringBuilder text = new StringBuilder();
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 4) {
            if (depth > 0) {
                text.append("\n  <- ");
            }
            text.append(current.getClass().getSimpleName());
            if (current.getMessage() != null && !current.getMessage().isEmpty()) {
                text.append(": ").append(current.getMessage());
            }
            StackTraceElement[] frames = current.getStackTrace();
            for (int i = 0; i < frames.length && i < 3; i++) {
                text.append("\n     at ").append(frames[i]);
            }
            current = current.getCause();
            depth++;
        }
        String value = text.toString();
        return value.length() > 1500 ? value.substring(0, 1500) + "…" : value;
    }
}
