package com.xingyuyinyue.core.utils.network;

import com.xingyuyinyue.core.download.ComponentStorage;
import com.xingyuyinyue.core.download.ComponentTransfers;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;

/** Pinned component transfers. One response at a time with shared resume data across mirrors. */
public final class HttpDownloadRace {

    /** 单路连接超时（与各下载器旧值一致）。 */
    static final int CONNECT_TIMEOUT_MILLIS = 20_000;
    /** 多路竞速时单条镜像的连接探测超时：死源 6 秒就淘汰，不让整轮陪等 20 秒。 */
    static final int PROBE_CONNECT_TIMEOUT_MILLIS = 6_000;
    /** 单路读空闲超时（与各下载器旧值一致）：60 秒一个字节都没到才算这路挂了。 */
    static final int READ_TIMEOUT_MILLIS = 60_000;
    /** 竞速并发上限，防止自定义镜像太多时把连接数打爆。 */
    private static final int MAX_RACERS = 6;
    /** 跨重试轮次的网络恢复退避上限。 */
    static final long MAX_RETRY_BACKOFF_MILLIS = 5L * 60L * 1_000L;
    /** 最多跟 6 跳重定向（镜像会 30x 到 CDN）。 */
    private static final int MAX_REDIRECTS = 6;
    /** 临时文件后缀 + 槽位：{@code <目标>.race<N>}。 */
    static final String PART_SUFFIX = ".race";

    public static final String PROP_ENABLED = "xingyu.downloadRace";
    /** 显式 false 退回「逐个镜像串行」；同主机镜像列表始终走串行，不浪费带宽重复请求。 */
    public static final String PROP_PARALLEL = "xingyu.downloadRace.parallel";
    /** 兼容旧属性名称，串行传输不再使用分批时间。 */
    public static final String PROP_STAGE_MILLIS = "xingyu.downloadStageMillis";

    /** 竞速线程的连接超时覆盖；常规路径仍走 {@link #CONNECT_TIMEOUT_MILLIS}。 */
    private static final ThreadLocal<Integer> CONNECT_TIMEOUT_OVERRIDE =
            ThreadLocal.withInitial(() -> CONNECT_TIMEOUT_MILLIS);
    /** 分块下载时的精确 Range 头；常规路径仍走 {@code bytes=<rangeFrom>-}。 */
    private static final ThreadLocal<String> RANGE_HEADER_OVERRIDE = ThreadLocal.withInitial(() -> null);
    /** 分块大小与并发上限：慢速单连接镜像靠多路 Range 并行提速。 */
    private static final long CHUNK_SIZE = 512L * 1024L;
    private static final int MAX_CHUNKS = 8;

    private HttpDownloadRace() {
    }

    /** 是否使用统一串行下载器。显式 false 只选择组件原有串行实现。 */
    public static boolean enabled() {
        String value = System.getProperty(PROP_ENABLED);
        return value == null || value.isBlank() || !"false".equalsIgnoreCase(value.trim());
    }

    public record Winner(String url, long bytes) {
    }

    /**
     * 按顺序下载一个文件。
     *
     * @param urls           完整 URL 列表（镜像前缀 + 文件名，调用方拼好）
     * @param expectedBytes  钉死的字节数；Content-Length 前缀、越界与终验都按它
     * @param expectedSha256 钉死的 64 位十六进制 sha256
     * @param target         正式落点；临时文件是 {@code target.race<N>}，校验后发布
     * @param onProgress     进度回调，参数是 0~100 的全局领先百分比；可为 null。
     *                       回调在当前下载工作线程执行，实现方自行保证线程安全（灵动岛接口本来就是）。
     * @return 成功的来源与校验字节数，日志用
     * @throws IOException 全部路都失败（或入参不合法）时；每路错误已逐行打进日志
     */
    public static Winner fetch(List<String> urls, long expectedBytes, String expectedSha256,
                               File target, IntConsumer onProgress) throws IOException {
        return fetch("other", urls, expectedBytes, expectedSha256, target, onProgress);
    }

    public static Winner fetch(String id, List<String> urls, long expectedBytes, String expectedSha256,
                               File target, IntConsumer onProgress) throws IOException {
        validate(urls, expectedBytes, expectedSha256, target);
        try (var ticket = ComponentTransfers.acquire(id, target.toPath())) {
            if (Files.isSymbolicLink(target.toPath())) throw new IOException("Unsafe download target");
            if (ComponentStorage.reuse(target, target, expectedBytes, expectedSha256)) {
                if (onProgress != null) onProgress.accept(100);
                return new Winner(target.toURI().toString(), expectedBytes);
            }
            return transfer(urls, expectedBytes, expectedSha256, target, onProgress);
        }
    }

    private static Winner transfer(List<String> urls, long expectedBytes, String expectedSha256,
                                   File target, IntConsumer onProgress) throws IOException {
        ACTIVE_DOWNLOADS.incrementAndGet();
        AtomicLong leaderBytes = new AtomicLong(0L);
        int retry = 0;
        try {
            while (true) {
                try {
                    boolean parallel = parallelEnabled() && distinctHosts(urls) >= 2;
                    Winner winner = parallel
                            ? parallelRound(urls, expectedBytes, expectedSha256, target, leaderBytes, onProgress)
                            : economicalRound(urls, expectedBytes, expectedSha256, target, leaderBytes, onProgress);
                    lastNetworkFailure = "";
                    return winner;
                } catch (RetryableDownloadException transientFailure) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException("下载已停止；已收数据保留供下次继续", transientFailure);
                    }
                    if (retry >= 2) throw transientFailure;
                    long delay = retryDelayMillis(retry++);
                    lastNetworkFailure = safeMessage(transientFailure);
                    ACTIVE_NETWORK_RETRIES.incrementAndGet();
                    try {
                        while (delay > 0) {
                            ComponentTransfers.check();
                            long slice = Math.min(delay, 200L);
                            Thread.sleep(slice);
                            delay -= slice;
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("下载已停止；已收数据保留供下次继续", interrupted);
                    } finally {
                        ACTIVE_NETWORK_RETRIES.decrementAndGet();
                    }
                }
            }
        } finally {
            ACTIVE_DOWNLOADS.decrementAndGet();
        }
    }

    /** A single writer keeps the longest valid prefix across mirrors. All sources share the same pinned digest. */
    private static Winner economicalRound(List<String> urls, long bytes, String sha, File target,
                                           AtomicLong leader, IntConsumer progress) throws IOException {
        var unique = new java.util.LinkedHashSet<>(urls);
        File part = partFile(target, 0);
        if (Files.isSymbolicLink(part.toPath())) throw new IOException("Unsafe download path");
        for (int i = 1; i < Math.max(8, urls.size()); i++) {
            File old = partFile(target, i);
            if (!Files.isSymbolicLink(old.toPath()) && old.isFile() && old.length() <= bytes && old.length() > part.length())
                Files.move(old.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        long missing = bytes - resumeBytes(part, bytes);
        long space = part.getAbsoluteFile().getParentFile().getUsableSpace();
        if (space > 0 && space < missing) throw new IOException("磁盘空间不足，已保留断点");
        String retry = null;
        IOException last = null;
        for (String url : unique) {
            ComponentTransfers.check();
            try {
                if (!downloadChunked(url, bytes, sha, part, leader, progress)) {
                    downloadOne(url, part, bytes, sha, leader, progress);
                }
            } catch (IOException | IllegalArgumentException failure) {
                ComponentTransfers.check();
                String reason = failure.getClass().getSimpleName() + ": " + safeMessage(failure);
                if (isRetryable(reason) && !isReservedInvalidHost(url)) retry = reason;
                last = new IOException("镜像不可用：" + hostOf(url), failure);
                continue;
            }
            ComponentTransfers.check();
            try {
                Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            for (int i = 1; i < urls.size(); i++) deleteQuietly(partFile(target, i));
            reportProgress(bytes, leader, bytes, progress);
            return new Winner(url, bytes);
        }
        if (retry != null) throw new RetryableDownloadException(retry);
        throw last == null ? new IOException("无可用镜像") : last;
    }

    /** 显式 false 可退回串行；默认多主机镜像并行竞速。 */
    private static boolean parallelEnabled() {
        String value = System.getProperty(PROP_PARALLEL);
        return value == null || value.isBlank() || !"false".equalsIgnoreCase(value.trim());
    }

    private static int distinctHosts(List<String> urls) {
        var hosts = new java.util.HashSet<String>();
        for (String url : urls) hosts.add(hostOf(url).toLowerCase(Locale.ROOT));
        return hosts.size();
    }

    /**
     * 多主机镜像并行竞速：每个不同主机一条独立连接、独立残片槽，共享 leaderBytes 进度；
     * 第一条通过 sha256 终验的镜像原子发布，其余立刻取消。同主机重复 URL 不浪费带宽。
     */
    private static Winner parallelRound(List<String> urls, long bytes, String sha, File target,
                                        AtomicLong leader, IntConsumer progress) throws IOException {
        var unique = new java.util.LinkedHashSet<>(urls);
        File part0 = partFile(target, 0);
        if (Files.isSymbolicLink(part0.toPath())) throw new IOException("Unsafe download path");
        for (int i = 1; i < Math.max(8, urls.size()); i++) {
            File old = partFile(target, i);
            if (!Files.isSymbolicLink(old.toPath()) && old.isFile() && old.length() <= bytes && old.length() > part0.length())
                Files.move(old.toPath(), part0.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        long missing = bytes - resumeBytes(part0, bytes);
        long space = part0.getAbsoluteFile().getParentFile().getUsableSpace();
        if (space > 0 && space < missing) throw new IOException("磁盘空间不足，已保留断点");

        var chosen = new java.util.ArrayList<String>();
        var seenHosts = new java.util.HashSet<String>();
        for (String url : unique) {
            if (seenHosts.add(hostOf(url).toLowerCase(Locale.ROOT))) chosen.add(url);
            if (chosen.size() >= MAX_RACERS) break;
        }
        if (chosen.size() < 2) return economicalRound(urls, bytes, sha, target, leader, progress);

        var pool = java.util.concurrent.Executors.newFixedThreadPool(chosen.size(),
                java.lang.Thread.ofPlatform().daemon(true).name("xingyu-dl-", 0).factory());
        var completion = new java.util.concurrent.ExecutorCompletionService<SlotResult>(pool);
        var futures = new java.util.ArrayList<java.util.concurrent.Future<SlotResult>>();
        byte[] seed = part0.isFile() && part0.length() > 0 && part0.length() <= 16L * 1024L * 1024L
                ? Files.readAllBytes(part0.toPath()) : null;
        try {
            for (int i = 0; i < chosen.size(); i++) {
                String url = chosen.get(i);
                File part = partFile(target, i + 1);
                if (seed != null) Files.write(part.toPath(), seed);
                else Files.deleteIfExists(part.toPath());
                futures.add(completion.submit(() -> {
                    CONNECT_TIMEOUT_OVERRIDE.set(PROBE_CONNECT_TIMEOUT_MILLIS);
                    try {
                        if (!downloadChunked(url, bytes, sha, part, leader, progress)) {
                            downloadOne(url, part, bytes, sha, leader, progress);
                        }
                        return new SlotResult(url, part, null);
                    } catch (Throwable failure) {
                        return new SlotResult(url, part, failure);
                    } finally {
                        CONNECT_TIMEOUT_OVERRIDE.remove();
                    }
                }));
            }
            int settled = 0;
            IOException last = null;
            String retry = null;
            while (settled < futures.size()) {
                ComponentTransfers.check();
                SlotResult result;
                try {
                    result = completion.take().get();
                } catch (java.util.concurrent.ExecutionException broken) {
                    throw new IOException("竞速任务异常", broken.getCause());
                }
                settled++;
                if (result.failure() == null) {
                    try {
                        Files.move(result.part().toPath(), target.toPath(),
                                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                        Files.move(result.part().toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    }
                    for (var future : futures) future.cancel(true);
                    reportProgress(bytes, leader, bytes, progress);
                    return new Winner(result.url(), bytes);
                }
                String reason = result.failure().getClass().getSimpleName() + ": " + safeMessage(result.failure());
                if (isRetryable(reason) && !isReservedInvalidHost(result.url())) retry = reason;
                last = new IOException("镜像不可用：" + hostOf(result.url()), result.failure());
            }
            promoteLongestPart(target, part0, bytes, chosen.size() + 1);
            for (int i = 1; i <= chosen.size(); i++) deleteQuietly(partFile(target, i));
            if (retry != null) throw new RetryableDownloadException(retry);
            throw last == null ? new IOException("无可用镜像") : last;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            for (var future : futures) future.cancel(true);
            throw new IOException("下载已停止；已收数据保留供下次继续", interrupted);
        } finally {
            pool.shutdownNow();
        }
    }

    private record SlotResult(String url, File part, Throwable failure) {
    }

    private static void promoteLongestPart(File target, File part0, long bytes, int slots) throws IOException {
        for (int i = 1; i < slots; i++) {
            File part = partFile(target, i);
            if (!Files.isSymbolicLink(part.toPath()) && part.isFile()
                    && part.length() <= bytes && part.length() > part0.length()) {
                Files.move(part.toPath(), part0.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static void validate(List<String> urls, long expectedBytes, String expectedSha256,
                                 File target) throws IOException {
        if (urls == null || urls.isEmpty()) {
            throw new IOException("镜像列表为空");
        }
        if (expectedBytes <= 0 || expectedSha256 == null || expectedSha256.length() != 64) {
            throw new IOException("钉死的字节数或 sha256 不合法");
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("建不了下载目录：" + parent);
        }
    }

    static File partFile(File target, int slot) {
        return new File(target.getAbsolutePath() + PART_SUFFIX + slot);
    }

    private static final AtomicInteger ACTIVE_DOWNLOADS = new AtomicInteger();
    private static final AtomicInteger ACTIVE_NETWORK_RETRIES = new AtomicInteger();
    private static volatile String lastNetworkFailure = "";

    /** 下载菜单可读取的任务与网络恢复状态。 */
    public record NetworkState(int activeTasks, int waitingTasks, String lastFailure) {
    }

    public static NetworkState networkState() {
        return new NetworkState(ACTIVE_DOWNLOADS.get(), ACTIVE_NETWORK_RETRIES.get(), lastNetworkFailure);
    }

    private static void downloadOne(String url, File part, long expectedBytes, String expectedSha256,
                                    AtomicLong leaderBytes,
                                    IntConsumer onProgress) throws IOException {
        long already = resumeBytes(part, expectedBytes);
        if (already == expectedBytes) {
            if (ComponentStorage.verified(part.toPath(), expectedBytes, expectedSha256)) return;
            Files.delete(part.toPath());
            already = 0L;
        }
        HttpURLConnection connection = openFollowing(URI.create(url).toURL(), 0, already);
        try {
            int code = connection.getResponseCode();
            if (already > 0L && code == 416) {
                try {
                    verifyCompletePart(part, expectedBytes, expectedSha256);
                    return;
                } catch (IOException invalidCompletePart) {
                    connection.disconnect();
                    deleteQuietly(part);
                    already = 0L;
                    connection = openFollowing(URI.create(url).toURL(), 0, 0L);
                    code = connection.getResponseCode();
                }
            }
            if (already > 0L && code == 200) {
                // This response already contains the full body. Truncate when opening the output.
                already = 0L;
            }
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code);
            }
            if (already > 0L && code != 206) {
                throw new IOException("续传未生效：HTTP " + code);
            }
            ComponentTransfers.check();
            long contentLength = connection.getContentLengthLong();
            if (contentLength > 0 && contentLength != expectedBytes - already) {
                throw new IOException("Content-Length 不符：得到 " + contentLength
                        + "，应为 " + (expectedBytes - already));
            }
            if (already > 0L) {
                validateContentRange(connection.getHeaderField("Content-Range"), already, expectedBytes);
            }
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (Exception broken) {
                throw new IOException("JVM 缺 SHA-256", broken);
            }
            if (already > 0L) updateDigestFromFile(digest, part);
            long done = already;
            try (InputStream input = new BufferedInputStream(connection.getInputStream());
                 FileOutputStream output = new FileOutputStream(part, already > 0L)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    ComponentTransfers.check();
                    output.write(buffer, 0, read);
                    digest.update(buffer, 0, read);
                    done += read;
                    if (done > expectedBytes) {
                        throw new IOException("下超了：已收 " + done + " 字节，应为 " + expectedBytes);
                    }
                    reportProgress(done, leaderBytes, expectedBytes, onProgress);
                }
            }
            if (done != expectedBytes) {
                throw new RetryableDownloadException("响应提前结束：收到 " + done + "，应为 " + expectedBytes);
            }
            String actual = hex(digest.digest());
            if (!actual.equalsIgnoreCase(expectedSha256)) {
                deleteQuietly(part);
                throw new IOException("sha256 不符：本路内容与发布包不一致（得到 " + actual + "）");
            }
        } finally {
            connection.disconnect();
        }
    }

    /**
     * 多连接 Range 分块下载：对支持 206 的镜像把剩余部分切成最多 {@link #MAX_CHUNKS} 块并行拉，
     * 全部收齐后再拼装并做整包 SHA-256 终验。服务端不支持 Range、文件太小或任一块失败时
     * 静默返回 false，由调用方回落到原来的单流 {@link #downloadOne}，绝不破坏已有断点。
     */
    private static boolean downloadChunked(String url, long bytes, String sha, File part,
                                           AtomicLong leader, IntConsumer progress) throws IOException {
        if (bytes < 1024L * 1024L || !rangeSupported(url, bytes)) return false;
        long already = resumeBytes(part, bytes);
        long remaining = bytes - already;
        if (remaining < 512L * 1024L) return false;
        int chunks = (int) Math.min(MAX_CHUNKS, Math.max(1, (remaining + CHUNK_SIZE - 1) / CHUNK_SIZE));
        if (chunks < 2) return false;
        long chunkSize = (remaining + chunks - 1) / chunks;
        File[] slices = new File[chunks];
        for (int i = 0; i < chunks; i++) slices[i] = new File(part.getAbsolutePath() + ".chunk" + i);
        File assembled = new File(part.getAbsolutePath() + ".assembled");
        Throwable[] errors = new Throwable[chunks];
        AtomicLong chunkDone = new AtomicLong(0L);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(chunks,
                java.lang.Thread.ofPlatform().daemon(true).name("xingyu-chunk-", 0).factory());
        try {
            for (int i = 0; i < chunks; i++) {
                long start = already + i * chunkSize;
                long end = Math.min(bytes - 1L, start + chunkSize - 1L);
                File slice = slices[i];
                final int index = i;
                pool.execute(() -> {
                    RANGE_HEADER_OVERRIDE.set("bytes=" + start + "-" + end);
                    try {
                        fetchRange(url, start, end, bytes, slice,
                                chunkDone, already + chunkDone.get(), bytes, leader, progress);
                    } catch (Throwable failure) {
                        errors[index] = failure;
                    } finally {
                        RANGE_HEADER_OVERRIDE.remove();
                    }
                });
            }
            pool.shutdown();
            try {
                while (!pool.awaitTermination(1L, java.util.concurrent.TimeUnit.SECONDS)) {
                    ComponentTransfers.check();
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException("下载已停止；已收数据保留供下次继续");
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("下载已停止；已收数据保留供下次继续", interrupted);
            }
            for (int i = 0; i < chunks; i++) {
                if (errors[i] != null) return false;
                long expected = Math.min(bytes - 1L, already + i * chunkSize + chunkSize - 1L)
                        - (already + i * chunkSize) + 1L;
                if (slices[i].length() != expected) return false;
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            if (already > 0L) updateDigestFromFile(digest, part);
            long assembledBytes = already;
            try (FileOutputStream output = new FileOutputStream(assembled)) {
                if (already > 0L) {
                    byte[] buffer = new byte[64 * 1024];
                    try (InputStream input = new BufferedInputStream(new FileInputStream(part))) {
                        int read;
                        while ((read = input.read(buffer)) >= 0) output.write(buffer, 0, read);
                    }
                }
                byte[] buffer = new byte[64 * 1024];
                for (int i = 0; i < chunks; i++) {
                    try (InputStream input = new BufferedInputStream(new FileInputStream(slices[i]))) {
                        int read;
                        while ((read = input.read(buffer)) >= 0) {
                            output.write(buffer, 0, read);
                            digest.update(buffer, 0, read);
                            assembledBytes += read;
                            if (assembledBytes > bytes) throw new IOException("下超了：已收 " + assembledBytes + " 字节");
                        }
                    }
                    reportProgress(assembledBytes, leader, bytes, progress);
                }
            }
            if (assembledBytes != bytes || !hex(digest.digest()).equalsIgnoreCase(sha)) return false;
            Files.move(assembled.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (java.security.NoSuchAlgorithmException missing) {
            return false;
        } finally {
            pool.shutdownNow();
            for (File slice : slices) deleteQuietly(slice);
            deleteQuietly(assembled);
        }
    }

    /** 先用一个字节的 Range 探测服务端是否支持 206，不支持就别浪费连接去切块。 */
    private static boolean rangeSupported(String url, long bytes) throws IOException {
        HttpURLConnection probe;
        RANGE_HEADER_OVERRIDE.set("bytes=0-0");
        try {
            probe = openFollowing(URI.create(url).toURL(), 0, 0L);
        } catch (IOException unsupported) {
            return false;
        } finally {
            RANGE_HEADER_OVERRIDE.remove();
        }
        try {
            String range = probe.getHeaderField("Content-Range");
            return probe.getResponseCode() == 206 && range != null
                    && range.trim().equalsIgnoreCase("bytes 0-0/" + bytes);
        } finally {
            probe.disconnect();
        }
    }

    private static void fetchRange(String url, long start, long end, long total, File slice,
                                   AtomicLong chunkDone, long already, long expectedBytes,
                                   AtomicLong leader, IntConsumer progress) throws IOException {
        long expected = end - start + 1L;
        for (int attempt = 0; attempt < 5; attempt++) {
            HttpURLConnection connection = null;
            try {
                connection = openFollowing(URI.create(url).toURL(), 0, 0L);
                int code = connection.getResponseCode();
                if (code != 206) throw new IOException("分块未返回 206：HTTP " + code);
                validateChunkContentRange(connection.getHeaderField("Content-Range"), start, end, total);
                try (InputStream input = new BufferedInputStream(connection.getInputStream());
                     FileOutputStream output = new FileOutputStream(slice)) {
                    byte[] buffer = new byte[64 * 1024];
                    long done = 0L;
                    int read;
                    while ((read = input.read(buffer)) >= 0) {
                        ComponentTransfers.check();
                        output.write(buffer, 0, read);
                        done += read;
                        if (done > expected) throw new IOException("分块下超了：已收 " + done);
                        reportProgress(already + done + chunkDone.get(), leader, expectedBytes, progress);
                    }
                    if (done != expected) throw new IOException("分块提前结束：" + done + " / " + expected);
                    chunkDone.addAndGet(done);
                }
                return;
            } catch (IOException failure) {
                if (attempt == 4) throw failure;
                deleteQuietly(slice);
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
    }

    /** Range 分块响应是 {@code bytes start-end/total}（不是续传到末尾的 start-(total-1)/total）。 */
    private static void validateChunkContentRange(String value, long start, long end, long total)
            throws IOException {
        if (value == null || !value.regionMatches(true, 0, "bytes ", 0, 6)) {
            throw new IOException("分块响应缺少 Content-Range");
        }
        try {
            String[] parts = value.substring(6).split("/", -1);
            String[] range = parts[0].split("-", -1);
            if (parts.length != 2 || range.length != 2
                    || Long.parseLong(range[0]) != start || Long.parseLong(range[1]) != end
                    || Long.parseLong(parts[1]) != total) {
                throw new IOException("分块 Content-Range 与请求不符：" + value);
            }
        } catch (NumberFormatException malformed) {
            throw new IOException("分块 Content-Range 格式无效：" + value, malformed);
        }
    }

    /**
     * 本槽位残片可续传的字节数：0 = 从头下。残片超过钉死字节数视为外来异物，清掉；
     * 恰好等于钉值反而可疑（上一轮已完整却没改名？），也清掉从零来——终验反正要整包算。
     */
    private static long resumeBytes(File part, long expectedBytes) {
        if (part == null || !part.isFile()) {
            return 0L;
        }
        long length = part.length();
        if (length <= 0L || length > expectedBytes) {
            deleteQuietly(part);
            return 0L;
        }
        return length;
    }

    private static void validateContentRange(String value, long expectedStart, long expectedTotal)
            throws IOException {
        if (value == null || !value.regionMatches(true, 0, "bytes ", 0, 6)) {
            throw new IOException("续传响应缺少有效 Content-Range");
        }
        try {
            String[] rangeAndTotal = value.substring(6).split("/", -1);
            String[] startAndEnd = rangeAndTotal[0].split("-", -1);
            if (rangeAndTotal.length != 2 || startAndEnd.length != 2
                    || Long.parseLong(startAndEnd[0]) != expectedStart
                    || Long.parseLong(rangeAndTotal[1]) != expectedTotal) {
                throw new IOException("Content-Range 与本地断点或目标大小不符：" + value);
            }
            long end = Long.parseLong(startAndEnd[1]);
            if (end < expectedStart || end != expectedTotal - 1L) {
                throw new IOException("Content-Range 未覆盖到目标末尾：" + value);
            }
        } catch (NumberFormatException malformed) {
            throw new IOException("Content-Range 格式无效：" + value, malformed);
        }
    }

    private static void updateDigestFromFile(MessageDigest digest, File file) throws IOException {
        try (InputStream input = new BufferedInputStream(new FileInputStream(file))) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) digest.update(buffer, 0, read);
        }
    }

    private static void verifyCompletePart(File part, long expectedBytes, String expectedSha256)
            throws IOException {
        if (!part.isFile() || part.length() != expectedBytes
                || !sha256(part).equalsIgnoreCase(expectedSha256)) {
            deleteQuietly(part);
            throw new IOException("完整临时文件校验失败，已清除并重新下载");
        }
    }

    private static String sha256(File file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            updateDigestFromFile(digest, file);
            return hex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IOException("JVM 缺 SHA-256", unavailable);
        }
    }

    private static boolean isRetryable(String failure) {
        if (failure == null) return false;
        if (failure.contains("HTTP 408") || failure.contains("HTTP 425")
                || failure.contains("HTTP 429") || failure.matches("(?s).*HTTP 5\\d\\d.*")) {
            return true;
        }
        return failure.contains("SocketTimeoutException") || failure.contains("UnknownHostException")
                || failure.contains("ConnectException") || failure.contains("NoRouteToHostException")
                || failure.contains("Connection reset") || failure.contains("Connection refused")
                || failure.contains("Premature EOF") || failure.contains("Unexpected end")
                || failure.contains("响应提前结束") || failure.contains("Read timed out") || failure.contains("Connection timed out")
                || failure.contains("全部已启动");
    }

    private static boolean isTerminal(String failure) {
        return failure != null && (failure.contains("HTTP 401") || failure.contains("HTTP 403")
                || failure.contains("HTTP 404") || failure.contains("HTTP 410")
                || failure.contains("sha256 不符") || failure.contains("Content-Range 与本地断点"));
    }

    private static boolean isReservedInvalidHost(String url) {
        try {
            String host = URI.create(url).getHost();
            return host != null && (host.endsWith(".invalid") || host.endsWith(".example"));
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    private static long retryDelayMillis(int retry) {
        int shift = Math.min(8, Math.max(0, retry));
        long base = Math.min(MAX_RETRY_BACKOFF_MILLIS, 2_000L << shift);
        long jitter = ThreadLocalRandom.current().nextLong(Math.max(1L, base / 5L));
        return Math.min(MAX_RETRY_BACKOFF_MILLIS, base + jitter);
    }

    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    private static final class RetryableDownloadException extends IOException {
        private RetryableDownloadException(String message) {
            super(message);
        }
    }

    /**
     * 进度上报：本路字节尝试刷新 {@code leaderBytes}（只增不减），刷新成功（＝自己此刻
     * 就是全局领先者）才推一次回调。落后路到这里原样返回，进度永不回跳。
     */
    private static void reportProgress(long done, AtomicLong leaderBytes,
                                       long expectedBytes, IntConsumer onProgress) {
        if (onProgress == null) {
            return;
        }
        long current = leaderBytes.get();
        while (done > current) {
            if (leaderBytes.compareAndSet(current, done)) {
                onProgress.accept((int) Math.min(100L, done * 100L / expectedBytes));
                return;
            }
            current = leaderBytes.get();
        }
    }

    /** 建连接并自己跟重定向（镜像会 30x 到 CDN），超时与各下载器旧值一致。 */
    private static HttpURLConnection openFollowing(URL url, int depth) throws IOException {
        return openFollowing(url, depth, 0L);
    }

    /** rangeFrom &gt; 0 时挂 {@code Range} 续传头（服务端须回 206，由调用方核对）。 */
    private static HttpURLConnection openFollowing(URL url, int depth, long rangeFrom) throws IOException {
        if (depth > MAX_REDIRECTS) {
            throw new IOException("重定向过多");
        }
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(CONNECT_TIMEOUT_OVERRIDE.get());
        connection.setReadTimeout(READ_TIMEOUT_MILLIS);
        connection.setRequestProperty("User-Agent", "XingyuYinyue-DownloadRace/1.0");
        String exactRange = RANGE_HEADER_OVERRIDE.get();
        if (exactRange != null) {
            connection.setRequestProperty("Range", exactRange);
        } else if (rangeFrom > 0L) {
            connection.setRequestProperty("Range", "bytes=" + rangeFrom + "-");
        }
        try {
            int code = connection.getResponseCode();
            if (code >= 300 && code < 400) {
                String location = connection.getHeaderField("Location");
                connection.disconnect();
                if (location == null) {
                    throw new IOException("重定向没有 Location");
                }
                return openFollowing(new URL(url, location), depth + 1, rangeFrom);
            }
            return connection;
        } catch (IOException failure) {
            connection.disconnect();
            throw failure;
        }
    }

    private static String hostOf(String url) {
        try {
            return URI.create(url).getHost();
        } catch (Exception broken) {
            return url;
        }
    }

    private static void deleteQuietly(File file) {
        try {
            Files.deleteIfExists(file.toPath());
        } catch (Throwable ignored) {
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            out.append(String.format(Locale.ROOT, "%02x", value & 0xff));
        }
        return out.toString();
    }
}
