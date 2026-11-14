package com.cosine.stock.infrastructure.provider.fuyao;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Optional;

/**
 * dump 预签名下载（票13，endpoints-market-dumps.md 3 步流程的第 2 步）。
 * 预签名 URL 有效期约 5 分钟 → 即取即用，绝不缓存；
 * 下载遇 403（过期指示，契约避错要点）→ 自动重签一次再下载。
 * 下载为绝对 URL 的普通 HTTP GET（S3 域，非 fuyao base-url）。
 */
public class DumpDownloadService {

    private final FuyaoClient client;
    private final HttpClient httpClient;

    public DumpDownloadService(FuyaoClient client) {
        this(client, HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build());
    }

    DumpDownloadService(FuyaoClient client, HttpClient httpClient) {
        this.client = client;
        this.httpClient = httpClient;
    }

    /**
     * 签出预签名 URL 并下载 Parquet dump 到 {@code targetFile}。
     * 首次下载 403（URL 过期）时重签一次再试；仍失败则抛出。
     */
    public Path download(String apiKey, FuyaoClient.DumpType type, Path targetFile) {
        FuyaoClient.PresignedDump first = sign(apiKey, type);
        if (tryDownload(first, targetFile)) {
            return targetFile;
        }
        // 403 = 预签名过期：重新签名一次（契约：不要缓存 URL）
        FuyaoClient.PresignedDump fresh = sign(apiKey, type);
        if (tryDownload(fresh, targetFile)) {
            return targetFile;
        }
        throw failure("presigned download failed after re-sign", fresh.url());
    }

    private FuyaoClient.PresignedDump sign(String apiKey, FuyaoClient.DumpType type) {
        return client.presignedDumpUrl(apiKey, type).orElseThrow(() ->
                failure("dump not ready (4040): " + type.wire(), null));
    }

    /** 2xx/3xx → true（文件已落盘）；403 → false（触发重签）；其它 → 抛错。 */
    private boolean tryDownload(FuyaoClient.PresignedDump presigned, Path targetFile) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(presigned.url()))
                .GET()
                .build();
        Path tmp;
        HttpResponse<Path> response;
        try {
            if (targetFile.getParent() != null) {
                Files.createDirectories(targetFile.getParent());
            }
            tmp = targetFile.resolveSibling(
                    targetFile.getFileName() + "." + System.nanoTime() + ".tmp");
            response = httpClient.send(request, HttpResponse.BodyHandlers.ofFile(tmp));
        } catch (IOException e) {
            throw failure("dump download io error: " + e.getMessage(), presigned.url());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw failure("dump download interrupted", presigned.url());
        }
        if (response.statusCode() == 403) {
            return false;
        }
        if (response.statusCode() >= 400) {
            throw failure("dump download http " + response.statusCode(), presigned.url());
        }
        moveAtomically(tmp, targetFile);
        return true;
    }

    private static void moveAtomically(Path from, Path to) {
        try {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            try {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException io) {
                throw failure("dump download move failed: " + io.getMessage(), null);
            }
        } catch (IOException e) {
            throw failure("dump download move failed: " + e.getMessage(), null);
        }
    }

    private static FuyaoException failure(String message, String url) {
        return new FuyaoException("dump download failed: " + message + " (url=" + url + ")",
                -1, false, null);
    }
}
