package com.example.chatdemo.agent;

import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 给同步工具调用加一道硬超时。
 *
 * 有的阻塞点自己不尊重超时参数：DNS 解析、TCP 握手、第三方库的内部等待。
 * 一旦卡住，整轮 Agent 就不会返回，用户只能点停止。这里把整个调用丢到
 * 守护线程里，超时后立刻返回可读错误，不让界面永远显示「生成中」。
 */
final class ToolTimeout {

    private ToolTimeout() {}

    static McpClient.ToolResult run(long timeoutMs, Callable<McpClient.ToolResult> task, String label) {
        ExecutorService pool = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "dla-tool-timeout");
            thread.setDaemon(true);
            return thread;
        });
        Future<McpClient.ToolResult> future = pool.submit(task);
        try {
            return future.get(Math.max(1000L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (TimeoutException error) {
            future.cancel(true);
            return new McpClient.ToolResult(label + " 超过 " + (timeoutMs / 1000) + " 秒仍未返回，已放弃等待。"
                    + "常见原因：网络不通（DNS 解析失败、端口被拦、VPN 不转发该端口）或服务器不响应。"
                    + "先换一个可达的地址，或用 phone_ssh 连 127.0.0.1 之类的本地端口确认客户端本身能跑。", true);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            return new McpClient.ToolResult(label + " 失败：" + describe(cause), true);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new McpClient.ToolResult(label + " 被中断（用户停止或服务退出）", true);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 把异常链、类初始化失败的内层异常和栈帧都写出来。
     *
     * ExceptionInInitializerError 经常只带一个类名（message 为 null），
     * 真正的原因在 getException() 里；不展开就没法定位。
     */
    static String describe(Throwable error) {
        StringBuilder text = new StringBuilder();
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 5 && seen.add(current)) {
            if (depth > 0) {
                text.append("\n  caused by ");
            }
            text.append(current.getClass().getName());
            if (current.getMessage() != null && !current.getMessage().isEmpty()) {
                text.append(": ").append(current.getMessage());
            }
            StackTraceElement[] frames = current.getStackTrace();
            for (int i = 0; i < frames.length && i < 4; i++) {
                text.append("\n     at ").append(frames[i]);
            }
            Throwable next = null;
            if (current instanceof ExceptionInInitializerError) {
                next = ((ExceptionInInitializerError) current).getException();
            }
            if (next == null) {
                next = current.getCause();
            }
            current = next;
            depth++;
        }
        String value = text.toString();
        return value.length() > 2000 ? value.substring(0, 2000) + "…" : value;
    }
}
