package com.example.chatdemo.agent;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

/**
 * 内置运行时的路径与环境。
 *
 * 全部运行时都在 APK 里，不依赖 Termux：
 * - shell：Android 自带的 /system/bin/sh + toybox（零体积）；
 * - busybox：libbusybox.so（静态 ELF，补齐 toybox 没有的 wget/unzip/xz/less/ar 等）；
 * - Node：libdshnode.so + libnode.so（nativeLibraryDir，可 exec）；
 * - ripgrep：librg.so（同上）；
 * - Python：Chaquopy 的 JNI 解释器（进程内，不产生可执行文件）。
 *
 * Android 10（API 29）起应用不能在可写目录 exec，只有 nativeLibraryDir 可以，
 * 所以二进制以 lib*.so 命名随 APK 安装，再软链到 files/bin 供 shell 按名字调用。
 * 这也是「不能运行时装 ELF」的根因：所有命令都必须先成为 APK 的一部分。
 */
public final class RuntimeEnv {

    private static final String TAG = "DlaRuntime";

    private RuntimeEnv() {}

    /**
     * 一个内置组件：nativeLibraryDir 里的一个文件 + 若干命令软链。
     *
     * commands 里第一个通常是组件自己的名字；其余是该文件按 argv[0] 分派出的 applet。
     * 只链接 toybox 没有的名字，避免把系统工具（sh/sed/grep/tar/find…）遮住。
     */
    public static final class Component {
        public final String name;
        public final String lib;
        public final String[] commands;

        Component(String name, String lib, String... commands) {
            this.name = name;
            this.lib = lib;
            this.commands = commands;
        }
    }

    /** 组件清单：顺序即 PATH 里的优先级（README 与 RuntimeStatus 共用这一份） */
    private static final Component[] COMPONENTS = {
            new Component("busybox", "libbusybox.so",
                    "busybox", "wget", "unzip", "bzip2", "bunzip2", "bzcat",
                    "xz", "unxz", "lzma", "unlzma", "lzcat",
                    "less", "telnet", "ftpget", "ftpput", "httpd", "ash"),
            new Component("node", "libdshnode.so", "node"),
            new Component("ripgrep", "librg.so", "rg"),
            new Component("curl", "libcurl.so", "curl"),
            new Component("make", "libmake.so", "make"),
            new Component("ffmpeg", "libffmpeg.so", "ffmpeg"),
            new Component("ffprobe", "libffprobe.so", "ffprobe"),
    };

    public static List<Component> components() {
        List<Component> list = new ArrayList<>();
        for (Component component : COMPONENTS) {
            list.add(component);
        }
        return list;
    }

    public static File home(Context context) {
        return ensureDir(new File(context.getFilesDir(), "home"));
    }

    public static File binDir(Context context) {
        return ensureDir(new File(context.getFilesDir(), "bin"));
    }

    public static File nodeModules(Context context) {
        return ensureDir(new File(context.getFilesDir(), "node_modules"));
    }

    /** 纯 Python 包（phone_pip 安装）放这里；dla_runner 启动时插到 sys.path */
    public static File pySite(Context context) {
        return ensureDir(new File(context.getFilesDir(), "py"));
    }

    /** 内置 npm CLI 解压后的目录（phone_npm 首次使用时从 assets 解开） */
    public static File npmDir(Context context) {
        return ensureDir(new File(context.getFilesDir(), "npm"));
    }

    public static File runDir(Context context) {
        return ensureDir(new File(context.getCacheDir(), "dla-run"));
    }

    public static File nativeDir(Context context) {
        return new File(context.getApplicationInfo().nativeLibraryDir);
    }

    public static File nodeFile(Context context) {
        return new File(nativeDir(context), "libdshnode.so");
    }

    public static File rgFile(Context context) {
        return new File(nativeDir(context), "librg.so");
    }

    public static File busyboxFile(Context context) {
        return new File(nativeDir(context), "libbusybox.so");
    }

    public static boolean nodeReady(Context context) {
        return nodeFile(context).isFile();
    }

    public static boolean rgReady(Context context) {
        return rgFile(context).isFile();
    }

    public static boolean busyboxReady(Context context) {
        return busyboxFile(context).isFile();
    }

    /** 建软链：files/bin/<命令> → nativeLibraryDir/lib<组件>.so */
    public static synchronized void ensureLinks(Context context) {
        File bin = binDir(context);
        for (Component component : COMPONENTS) {
            File target = new File(nativeDir(context), component.lib);
            if (!target.isFile()) {
                Log.w(TAG, "runtime missing: " + target);
                continue;
            }
            for (String command : component.commands) {
                link(target, new File(bin, command));
            }
        }
    }

    /** 当前真正可用的命令（软链是否存在且指向 nativeLibraryDir） */
    public static boolean commandReady(Context context, String command) {
        return new File(binDir(context), command).exists();
    }

    private static void link(File target, File link) {
        try {
            Path linkPath = link.toPath();
            Path targetPath = target.toPath();
            if (Files.isSymbolicLink(linkPath)) {
                if (Files.readSymbolicLink(linkPath).equals(targetPath)) {
                    return;
                }
                Files.delete(linkPath);
            } else if (link.exists() && !link.delete()) {
                Log.w(TAG, "cannot replace " + link);
                return;
            }
            Files.createSymbolicLink(linkPath, targetPath);
        } catch (Throwable error) {
            // 软链不可用时退化为「按绝对路径调用」，不影响工具本身
            Log.w(TAG, "link " + link.getName() + " failed: " + error);
        }
    }

    public static Map<String, String> environment(Context context) {
        Map<String, String> env = new HashMap<>();
        env.put("HOME", home(context).getAbsolutePath());
        env.put("TMPDIR", context.getCacheDir().getAbsolutePath());
        env.put("PATH", binDir(context).getAbsolutePath() + ":/system/bin:/system/xbin");
        env.put("TZ", TimeZone.getDefault().getID());
        env.put("LANG", "C.UTF-8");
        env.put("NODE_PATH", nodeModules(context).getAbsolutePath());
        env.put("NODE_NO_WARNINGS", "1");
        env.put("DLA_PY_SITE", pySite(context).getAbsolutePath());
        return env;
    }

    private static File ensureDir(File dir) {
        if (!dir.isDirectory() && !dir.mkdirs()) {
            Log.w(TAG, "mkdirs failed: " + dir);
        }
        return dir;
    }
}
