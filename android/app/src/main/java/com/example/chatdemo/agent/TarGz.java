package com.example.chatdemo.agent;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * 最小 tar.gz 解包器（内置 npm 用）。
 *
 * 只支持 busybox/tar 也会遇到的那几种头：ustar、GNU 长文件名、PAX 扩展头；
 * 不处理权限位、硬链接、稀疏文件——npm 包里用不到。
 * 解包前会拒绝 ../ 逃逸，避免包内容写到目标目录之外。
 */
final class TarGz {

    private TarGz() {}

    /**
     * @param tgz             tar.gz 文件
     * @param dest            目标目录
     * @param stripComponents 去掉路径前 N 段（npm 包是 package/…，传 1）
     * @return 写出的文件数
     */
    static int extract(File tgz, File dest, int stripComponents) throws IOException {
        if (!dest.isDirectory() && !dest.mkdirs()) {
            throw new IOException("无法创建目录：" + dest);
        }
        String destPath = dest.getCanonicalPath();
        int written = 0;
        String paxPath = null;
        String longName = null;
        try (InputStream raw = new FileInputStream(tgz);
             InputStream in = new GZIPInputStream(raw, 64 * 1024)) {
            byte[] header = new byte[512];
            while (true) {
                if (!readFully(in, header)) {
                    break;
                }
                if (isZero(header)) {
                    break;
                }
                String name = readString(header, 0, 100);
                String prefix = readString(header, 345, 155);
                if (!prefix.isEmpty()) {
                    name = prefix + "/" + name;
                }
                long size = readOctal(header, 124, 12);
                char type = (char) (header[156] & 0xFF);
                if (type == 'x' || type == 'g' || type == 'L') {
                    byte[] payload = readPayload(in, size);
                    if (type == 'L') {
                        longName = new String(payload, StandardCharsets.UTF_8).trim();
                    } else if (type == 'x') {
                        Map<String, String> pax = parsePax(payload);
                        if (pax.containsKey("path")) {
                            paxPath = pax.get("path");
                        }
                    }
                    continue;
                }
                String effective = longName != null ? longName : (paxPath != null ? paxPath : name);
                longName = null;
                paxPath = null;

                if (type == '5') {
                    File dir = resolve(destPath, strip(effective, stripComponents));
                    if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
                        throw new IOException("无法创建目录：" + dir);
                    }
                    continue;
                }
                if (type != '0' && type != '\0' && type != '7') {
                    skipFully(in, size);
                    continue;
                }
                String relative = strip(effective, stripComponents);
                File target = resolve(destPath, relative);
                if (target == null) {
                    skipFully(in, size);
                    continue;
                }
                File parent = target.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException("无法创建目录：" + parent);
                }
                copy(in, target, size);
                written++;
            }
        }
        return written;
    }

    private static File resolve(String destPath, String relative) throws IOException {
        if (relative == null || relative.isEmpty()) {
            return null;
        }
        File file = new File(destPath, relative);
        String path = file.getCanonicalPath();
        if (!path.equals(destPath) && !path.startsWith(destPath + File.separator)) {
            throw new IOException("tar 条目越界：" + relative);
        }
        return file;
    }

    private static String strip(String name, int components) {
        String value = name;
        while (value.startsWith("./")) {
            value = value.substring(2);
        }
        for (int i = 0; i < components; i++) {
            int slash = value.indexOf('/');
            if (slash < 0) {
                return "";
            }
            value = value.substring(slash + 1);
        }
        return value;
    }

    private static Map<String, String> parsePax(byte[] payload) {
        Map<String, String> map = new HashMap<>();
        int offset = 0;
        while (offset < payload.length) {
            int space = -1;
            for (int i = offset; i < payload.length && i < offset + 12; i++) {
                if (payload[i] == ' ') {
                    space = i;
                    break;
                }
            }
            if (space < 0) {
                break;
            }
            int length;
            try {
                length = Integer.parseInt(new String(payload, offset, space - offset, StandardCharsets.US_ASCII).trim());
            } catch (NumberFormatException error) {
                break;
            }
            if (length <= 0 || offset + length > payload.length) {
                break;
            }
            String record = new String(payload, space + 1, offset + length - space - 2, StandardCharsets.UTF_8);
            int eq = record.indexOf('=');
            if (eq > 0) {
                map.put(record.substring(0, eq), record.substring(eq + 1));
            }
            offset += length;
        }
        return map;
    }

    private static void copy(InputStream in, File target, long size) throws IOException {
        try (OutputStream out = new FileOutputStream(target)) {
            byte[] buffer = new byte[64 * 1024];
            long remaining = size;
            while (remaining > 0) {
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) {
                    throw new IOException("tar 内容提前结束：" + target);
                }
                out.write(buffer, 0, read);
                remaining -= read;
            }
        }
        long padded = (size + 511) / 512 * 512;
        skipFully(in, padded - size);
    }

    private static byte[] readPayload(InputStream in, long size) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long remaining = size;
        byte[] buffer = new byte[8 * 1024];
        while (remaining > 0) {
            int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read < 0) {
                throw new IOException("tar 头内容提前结束");
            }
            out.write(buffer, 0, read);
            remaining -= read;
        }
        long padded = (size + 511) / 512 * 512;
        skipFully(in, padded - size);
        return out.toByteArray();
    }

    private static boolean readFully(InputStream in, byte[] buffer) throws IOException {
        int offset = 0;
        while (offset < buffer.length) {
            int read = in.read(buffer, offset, buffer.length - offset);
            if (read < 0) {
                return offset > 0;
            }
            offset += read;
        }
        return true;
    }

    private static void skipFully(InputStream in, long count) throws IOException {
        long remaining = count;
        byte[] buffer = new byte[8 * 1024];
        while (remaining > 0) {
            int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (read < 0) {
                throw new IOException("tar 内容提前结束");
            }
            remaining -= read;
        }
    }

    private static boolean isZero(byte[] header) {
        for (byte value : header) {
            if (value != 0) {
                return false;
            }
        }
        return true;
    }

    private static String readString(byte[] header, int offset, int length) {
        int end = offset;
        while (end < offset + length && header[end] != 0) {
            end++;
        }
        return new String(header, offset, end - offset, StandardCharsets.UTF_8).trim();
    }

    private static long readOctal(byte[] header, int offset, int length) {
        long value = 0;
        for (int i = offset; i < offset + length; i++) {
            int digit = header[i] & 0xFF;
            if (digit == 0 || digit == ' ') {
                continue;
            }
            if (digit < '0' || digit > '7') {
                return 0;
            }
            value = value * 8 + (digit - '0');
        }
        return value;
    }

    /** 便于复用：把 assets 里的流写到临时文件再解 */
    static int extractFromStream(InputStream stream, File dest, int stripComponents) throws IOException {
        File temp = File.createTempFile("dla-tar-", ".gz");
        try {
            Files.copy(stream, temp.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return extract(temp, dest, stripComponents);
        } finally {
            //noinspection ResultOfMethodCallIgnored
            temp.delete();
        }
    }
}
