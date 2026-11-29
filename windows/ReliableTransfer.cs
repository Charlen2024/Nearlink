using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using Microsoft.Extensions.Logging;

namespace Nearlink.Native;

internal interface IOutgoingTransferJournal
{
    string GetOrCreate(string key, string legacyKey);
    void Remove(string key, string transferId);
}

/// <summary>
/// Reliable file-transfer operations shared by the local host and paired desktop sessions.
/// Retries reuse one transfer id, so a lost response cannot create duplicate history entries.
/// </summary>
internal static class ReliableTransfer
{
    private const int MaxAttempts = 8;
    private const int ChunkSize = 4 * 1024 * 1024;
    private const long MaxFileSize = 1024L * 1024 * 1024;
    private const string ProtocolHeader = "X-Nearlink-Transfer-Protocol";
    private static readonly ILogger Logger = NearlinkLog.CreateLogger("Nearlink.Native.ReliableTransfer");
    // Downloads can be triggered from several device sessions at once. Bound disk
    // hashing and network streams across those sessions, not just within one batch.
    private static readonly SemaphoreSlim DownloadSlots = new(3, 3);
    // Uploads allocate a 4 MiB chunk buffer each. Bound work across device sessions
    // so a large batch cannot grow memory and open network streams without limit.
    private static readonly SemaphoreSlim UploadSlots = new(3, 3);
    // Protect shared partial files and transfer IDs while keeping unrelated transfers concurrent.
    private static readonly SemaphoreSlim[] OperationLocks = Enumerable.Range(0, 64)
        .Select(_ => new SemaphoreSlim(1, 1)).ToArray();

    public static Task UploadFileAsync(HttpClient client, string path, string url,
        IProgress<double>? progress = null, CancellationToken cancellationToken = default) =>
        UploadFileAsync(client, path, () => url, url, progress, cancellationToken);

    public static async Task UploadFileAsync(HttpClient client, string path, Func<string> urlProvider,
        string destinationIdentity, IProgress<double>? progress = null, CancellationToken cancellationToken = default,
        Func<CancellationToken>? routeChangeTokenProvider = null, IOutgoingTransferJournal? journal = null)
    {
        var info = new FileInfo(path);
        if (!info.Exists) throw new FileNotFoundException("找不到要发送的文件", path);
        if (info.Length > MaxFileSize)
            throw new InvalidDataException("文件不能超过 1 GB");

        await UploadSlots.WaitAsync(cancellationToken);
        try
        {
            await using var hashStream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read,
                128 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan);
            var expectedHash = Convert.ToHexString(await SHA256.HashDataAsync(hashStream, cancellationToken));
            var initialUrl = urlProvider();
            var transferJournal = journal ?? PersistentTransferJournal.Instance;
            var transferKey = BuildTransferKey(destinationIdentity, info, expectedHash);
            var operationLock = GetOperationLock("upload\n" + transferKey);
            await operationLock.WaitAsync(cancellationToken);
            try
            {
                var legacyTransferKey = BuildLegacyTransferKey(initialUrl, info, expectedHash);
                var transferId = transferJournal.GetOrCreate(transferKey, legacyTransferKey);
                var metadata = new UploadMetadata(transferId, info.Name, info.Length, expectedHash);
                var status = await GetUploadStatusAsync(client, urlProvider, metadata, cancellationToken, routeChangeTokenProvider);
                Logger.LogInformation("Upload started: transfer {TransferId}, {Size} bytes, resume offset {Offset}", transferId, info.Length, status.Offset);
                if (status.Completed)
                {
                    transferJournal.Remove(transferKey, transferId);
                    progress?.Report(1d);
                    return;
                }
                if (status.Offset < 0 || status.Offset > info.Length)
                    throw new InvalidDataException("服务端返回了无效的断点位置");

                await using var input = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read,
                    128 * 1024, FileOptions.Asynchronous | FileOptions.RandomAccess);
                var buffer = new byte[ChunkSize];
                var offset = status.Offset;
                while (offset < info.Length)
                {
                    cancellationToken.ThrowIfCancellationRequested();
                    var count = (int)Math.Min(buffer.Length, info.Length - offset);
                    input.Position = offset;
                    await input.ReadExactlyAsync(buffer.AsMemory(0, count), cancellationToken);
                    Exception? lastError = null;
                    var advanced = false;

                    var retryBudget = new RouteAwareRetryBudget(routeChangeTokenProvider);
                    while (retryBudget.TryBegin(out var attempt))
                    {
                        var retryDelayApplied = false;
                        try
                        {
                            using var content = new ByteArrayContent(buffer, 0, count);
                            using var attemptCancellation = CreateAttemptCancellation(cancellationToken, routeChangeTokenProvider);
                            // A bounded chunk timeout makes a dead Wi-Fi route retryable instead of hanging for hours.
                            attemptCancellation.CancelAfter(TimeSpan.FromMinutes(3));
                            using var request = CreateProtocolRequest(HttpMethod.Put, BuildUploadUrl(urlProvider(), metadata, "chunk", offset), content);
                            using var response = await client.SendAsync(request, attemptCancellation.Token);
                            if (IsTransient(response.StatusCode))
                            {
                                lastError = new HttpRequestException($"临时传输错误：HTTP {(int)response.StatusCode}");
                                Logger.LogWarning("Upload chunk got transient HTTP {StatusCode}; attempt {Attempt}/{MaxAttempts}, offset {Offset}", (int)response.StatusCode, attempt, MaxAttempts, offset);
                                if (attempt < MaxAttempts)
                                {
                                    await retryBudget.DelayAsync(GetRetryDelay(response, attempt), cancellationToken);
                                    retryDelayApplied = true;
                                }
                            }
                            else
                            {
                                response.EnsureSuccessStatusCode();
                                EnsureSupportedProtocol(response);
                                offset = await ReadOffsetAsync(response, attemptCancellation.Token);
                                if (offset <= status.Offset || offset > status.Offset + count || offset > info.Length)
                                    throw new InvalidDataException("服务端返回了无效的断点位置");
                                advanced = offset > status.Offset;
                                if (!advanced) throw new IOException("服务端尚未确认数据块");
                            }
                        }
                        catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested) { throw; }
                        catch (OperationCanceledException ex)
                        {
                            lastError = ex;
                            if (attempt < MaxAttempts && !retryDelayApplied)
                                await retryBudget.DelayAsync(Backoff(attempt), cancellationToken);
                        }
                        catch (Exception ex) when (IsRetryable(ex))
                        {
                            lastError = ex;
                            Logger.LogWarning(ex, "Upload chunk retry {Attempt}/{MaxAttempts} at offset {Offset}", attempt, MaxAttempts, offset);
                            if (attempt < MaxAttempts && !retryDelayApplied)
                                await retryBudget.DelayAsync(Backoff(attempt), cancellationToken);
                        }

                        if (!advanced)
                        {
                            UploadStatus current;
                            try
                            {
                                current = await GetUploadStatusAsync(client, urlProvider, metadata, cancellationToken, routeChangeTokenProvider);
                            }
                            catch (Exception ex) when (IsRetryable(ex))
                            {
                                // A failed status read does not make replaying this exact
                                // chunk unsafe: the receiver serializes offsets and treats
                                // identical duplicate bytes as idempotent. Keep the same
                                // transfer ID and let the next attempt reconcile via the
                                // chunk acknowledgement instead of aborting early.
                                lastError = ex;
                                continue;
                            }
                            if (current.Completed)
                            {
                                transferJournal.Remove(transferKey, transferId);
                                progress?.Report(1d);
                                return;
                            }
                            if (current.Offset < offset)
                                throw new InvalidDataException("服务端断点位置回退，无法安全继续传输");
                            if (current.Offset > offset + count)
                                throw new InvalidDataException("服务端返回了超出当前数据块的断点位置");
                            if (current.Offset != offset)
                            {
                                offset = current.Offset;
                                advanced = true;
                            }
                        }
                        if (advanced) break;
                    }

                    if (!advanced) throw new IOException($"数据块在 {MaxAttempts} 次尝试后仍未确认", lastError);
                    status = new UploadStatus(offset, Completed: false);
                    progress?.Report(Math.Min(0.99, (double)offset / info.Length));
                }

                // The source may have changed while the chunks were being uploaded. Do not
                // ask the receiver to commit data whose bytes no longer match the immutable
                // metadata (and leave a resumable partial behind for the user to retry).
                var finalInfo = new FileInfo(path);
                if (!finalInfo.Exists || finalInfo.Length != info.Length || finalInfo.LastWriteTimeUtc != info.LastWriteTimeUtc ||
                    !string.Equals(await HashFileAsync(path, cancellationToken), expectedHash, StringComparison.OrdinalIgnoreCase))
                    throw new InvalidDataException("发送期间源文件发生变化；接收端未提交该文件，请重新发送");

                Exception? completionError = null;
                var commitRetryBudget = new RouteAwareRetryBudget(routeChangeTokenProvider);
                while (commitRetryBudget.TryBegin(out var attempt))
                {
                    try
                    {
                        using var attemptCancellation = CreateAttemptCancellation(cancellationToken, routeChangeTokenProvider);
                        attemptCancellation.CancelAfter(TimeSpan.FromHours(5));
                        using var request = CreateProtocolRequest(HttpMethod.Post, BuildUploadUrl(urlProvider(), metadata, "complete"));
                        using var response = await client.SendAsync(request, attemptCancellation.Token);
                        if (IsTransient(response.StatusCode))
                        {
                            completionError = new HttpRequestException($"临时传输错误：HTTP {(int)response.StatusCode}");
                            Logger.LogWarning("Upload commit got transient HTTP {StatusCode}; attempt {Attempt}/{MaxAttempts}",
                                (int)response.StatusCode, attempt, MaxAttempts);
                            if (attempt < MaxAttempts)
                            {
                                await commitRetryBudget.DelayAsync(GetRetryDelay(response, attempt), cancellationToken);
                                continue;
                            }
                        }
                        response.EnsureSuccessStatusCode();
                        EnsureSupportedProtocol(response);
                        transferJournal.Remove(transferKey, transferId);
                        progress?.Report(1d);
                        Logger.LogInformation("Upload completed: transfer {TransferId}, {Size} bytes, SHA-256 verified by receiver", transferId, info.Length);
                        return;
                    }
                    catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested) { throw; }
                    catch (OperationCanceledException ex)
                    {
                        completionError = ex;
                        Logger.LogWarning(ex, "Upload commit timed out; attempt {Attempt}/{MaxAttempts}", attempt, MaxAttempts);
                        if (attempt < MaxAttempts) await commitRetryBudget.DelayAsync(Backoff(attempt), cancellationToken);
                    }
                    catch (Exception ex) when (IsRetryable(ex))
                    {
                        completionError = ex;
                        Logger.LogWarning(ex, "Upload commit failed; attempt {Attempt}/{MaxAttempts}", attempt, MaxAttempts);
                        if (attempt < MaxAttempts) await commitRetryBudget.DelayAsync(Backoff(attempt), cancellationToken);
                    }
                }
                Logger.LogError(completionError, "Upload commit exhausted {MaxAttempts} attempts", MaxAttempts);
                throw new IOException($"文件入库在 {MaxAttempts} 次尝试后仍未确认", completionError);
            }
            finally { operationLock.Release(); }
        }
        finally { UploadSlots.Release(); }
    }

    private static async Task<UploadStatus> GetUploadStatusAsync(HttpClient client, Func<string> urlProvider,
        UploadMetadata metadata, CancellationToken cancellationToken,
        Func<CancellationToken>? routeChangeTokenProvider = null)
    {
        Exception? lastError = null;
        var retryBudget = new RouteAwareRetryBudget(routeChangeTokenProvider);
        while (retryBudget.TryBegin(out var attempt))
        {
            try
            {
                using var attemptCancellation = CreateAttemptCancellation(cancellationToken, routeChangeTokenProvider);
                attemptCancellation.CancelAfter(TimeSpan.FromMinutes(2));
                using var request = CreateProtocolRequest(HttpMethod.Get, BuildUploadUrl(urlProvider(), metadata, "status"));
                using var response = await client.SendAsync(request, attemptCancellation.Token);
                if (IsTransient(response.StatusCode))
                {
                    lastError = new HttpRequestException($"临时传输错误：HTTP {(int)response.StatusCode}");
                    Logger.LogWarning("Upload status got transient HTTP {StatusCode}; attempt {Attempt}/{MaxAttempts}",
                        (int)response.StatusCode, attempt, MaxAttempts);
                    if (attempt < MaxAttempts)
                    {
                        await retryBudget.DelayAsync(GetRetryDelay(response, attempt), cancellationToken);
                        continue;
                    }
                }
                response.EnsureSuccessStatusCode();
                EnsureSupportedProtocol(response);
                using var document = await JsonDocument.ParseAsync(await response.Content.ReadAsStreamAsync(attemptCancellation.Token), cancellationToken: attemptCancellation.Token);
                var root = document.RootElement;
                var offset = root.GetProperty("offset").GetInt64();
                var completed = root.TryGetProperty("completed", out var completedElement)
                    ? completedElement.ValueKind switch
                    {
                        JsonValueKind.True => true,
                        JsonValueKind.False => false,
                        _ => throw new InvalidDataException("服务端返回了无效的完成状态")
                    }
                    // Early v2 receivers returned only the durable offset. Preserve
                    // their completion signal for non-empty files; empty files need
                    // the explicit marker because offset zero is ambiguous.
                    : metadata.Size > 0 && offset == metadata.Size;
                var status = new UploadStatus(offset, completed);
                if (status.Offset < 0 || status.Offset > metadata.Size || (status.Completed && status.Offset != metadata.Size))
                    throw new InvalidDataException("服务端返回了无效的断点状态");
                return status;
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested) { throw; }
            catch (OperationCanceledException ex)
            {
                lastError = ex;
                Logger.LogWarning(ex, "Upload status timed out; attempt {Attempt}/{MaxAttempts}", attempt, MaxAttempts);
                if (attempt < MaxAttempts) await retryBudget.DelayAsync(Backoff(attempt), cancellationToken);
            }
            catch (Exception ex) when (IsRetryable(ex))
            {
                lastError = ex;
                Logger.LogWarning(ex, "Upload status failed; attempt {Attempt}/{MaxAttempts}", attempt, MaxAttempts);
                if (attempt < MaxAttempts) await retryBudget.DelayAsync(Backoff(attempt), cancellationToken);
            }
        }
        Logger.LogError(lastError, "Upload status exhausted {MaxAttempts} attempts", MaxAttempts);
        throw new IOException($"无法读取文件断点状态（{MaxAttempts} 次尝试）", lastError);
    }

    private static async Task<long> ReadOffsetAsync(HttpResponseMessage response, CancellationToken cancellationToken)
    {
        using var document = await JsonDocument.ParseAsync(await response.Content.ReadAsStreamAsync(cancellationToken), cancellationToken: cancellationToken);
        return document.RootElement.GetProperty("offset").GetInt64();
    }

    private static string BuildUploadUrl(string baseUrl, UploadMetadata metadata, string action, long? offset = null)
    {
        var queryAt = baseUrl.IndexOf('?');
        var path = queryAt >= 0 ? baseUrl[..queryAt] : baseUrl;
        var query = queryAt >= 0 ? baseUrl[(queryAt + 1)..] : "";
        var suffix = $"/{Uri.EscapeDataString(metadata.TransferId)}/{action}";
        var metadataQuery = $"name={Uri.EscapeDataString(metadata.Name)}&size={metadata.Size}&sha256={metadata.Sha256}";
        var fullPath = path.TrimEnd('/') + suffix;
        var queryParts = string.IsNullOrWhiteSpace(query) ? metadataQuery : $"{query}&{metadataQuery}";
        if (offset is not null) queryParts += $"&offset={offset.Value}";
        return $"{fullPath}?{queryParts}";
    }

    private static HttpRequestMessage CreateProtocolRequest(HttpMethod method, string url, HttpContent? content = null)
    {
        var request = new HttpRequestMessage(method, url) { Content = content };
        request.Headers.TryAddWithoutValidation(ProtocolHeader, "2");
        return request;
    }

    private static void EnsureSupportedProtocol(HttpResponseMessage response)
    {
        if (response.Headers.TryGetValues(ProtocolHeader, out var versions) && versions.FirstOrDefault() != "2")
            throw new InvalidDataException("接收端使用了不兼容的传输协议版本");
    }

    public static Task DownloadFileAsync(HttpClient client, string url, string destination,
        IProgress<double>? progress = null, CancellationToken cancellationToken = default) =>
        DownloadFileAsync(client, () => url, url, url, destination, progress, cancellationToken);

    public static async Task DownloadFileAsync(HttpClient client, Func<string> urlProvider, string resumeIdentity,
        string legacyUrl, string destination, IProgress<double>? progress = null,
        CancellationToken cancellationToken = default, Func<CancellationToken>? routeChangeTokenProvider = null)
    {
        var directory = Path.GetDirectoryName(Path.GetFullPath(destination))!;
        Directory.CreateDirectory(directory);
        var resumeKey = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(resumeIdentity)))[..16].ToLowerInvariant();
        var tempPath = Path.Combine(directory, $".{Path.GetFileName(destination)}.nearlink-{resumeKey}.part");
        var legacyKey = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(legacyUrl)))[..16].ToLowerInvariant();
        var legacyPath = Path.Combine(directory, $".{Path.GetFileName(destination)}.nearlink-{legacyKey}.part");
        var operationLock = GetOperationLock($"download\n{resumeIdentity}\n{Path.GetFullPath(destination)}");
        await operationLock.WaitAsync(cancellationToken);
        var downloadSlotAcquired = false;
        try
        {
            await DownloadSlots.WaitAsync(cancellationToken);
            downloadSlotAcquired = true;
            if (!File.Exists(tempPath) && !string.Equals(tempPath, legacyPath, StringComparison.OrdinalIgnoreCase) && File.Exists(legacyPath))
                File.Move(legacyPath, tempPath);
            Exception? lastError = null;

            var retryBudget = new RouteAwareRetryBudget(routeChangeTokenProvider);
            while (retryBudget.TryBegin(out var attempt))
            {
                cancellationToken.ThrowIfCancellationRequested();
                try
                {
                    var offset = File.Exists(tempPath) ? new FileInfo(tempPath).Length : 0;
                    Logger.LogInformation("Download attempt {Attempt}/{MaxAttempts} at resume offset {Offset}", attempt, MaxAttempts, offset);
                    if (offset > MaxFileSize)
                    {
                        DeletePartialOrThrow(tempPath, "超出限制的下载断点无法清理");
                        throw new InvalidDataException("接收文件超过 1 GB 限制");
                    }

                    using var attemptCancellation = CreateAttemptCancellation(cancellationToken, routeChangeTokenProvider);
                    attemptCancellation.CancelAfter(TimeSpan.FromHours(5));
                    using var request = new HttpRequestMessage(HttpMethod.Get, urlProvider());
                    if (offset > 0) request.Headers.Range = new System.Net.Http.Headers.RangeHeaderValue(offset, null);
                    using var response = await client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, attemptCancellation.Token);
                    if (IsTransient(response.StatusCode))
                    {
                        lastError = new HttpRequestException($"临时传输错误：HTTP {(int)response.StatusCode}");
                        Logger.LogWarning("Download got transient HTTP {StatusCode}; attempt {Attempt}/{MaxAttempts}, resume offset {Offset}",
                            (int)response.StatusCode, attempt, MaxAttempts, offset);
                        if (attempt < MaxAttempts)
                        {
                            await retryBudget.DelayAsync(GetRetryDelay(response, attempt), cancellationToken);
                            continue;
                        }
                    }

                    if (response.StatusCode == HttpStatusCode.RequestedRangeNotSatisfiable && offset > 0)
                    {
                        var total = response.Content.Headers.ContentRange?.Length;
                        var rangeHash = response.Headers.TryGetValues("X-Nearlink-SHA256", out var hashValues) ? hashValues.FirstOrDefault() : null;
                        if (total == offset && !string.IsNullOrWhiteSpace(rangeHash) &&
                            string.Equals(await HashFileAsync(tempPath, cancellationToken), rangeHash, StringComparison.OrdinalIgnoreCase))
                        {
                            File.Move(tempPath, destination, overwrite: true);
                            progress?.Report(1d);
                            return;
                        }
                        DeletePartialOrThrow(tempPath, "服务端拒绝断点后，旧数据无法清理");
                        Logger.LogWarning("Download server rejected resume offset {Offset}; discarded partial data", offset);
                        if (attempt < MaxAttempts) continue;
                    }

                    response.EnsureSuccessStatusCode();
                    var append = offset > 0 && response.StatusCode == HttpStatusCode.PartialContent;
                    if (response.StatusCode == HttpStatusCode.PartialContent)
                    {
                        var range = response.Content.Headers.ContentRange;
                        if (range?.From != offset || range.To is null || range.Length is null ||
                            range.To < range.From || range.To != range.Length - 1 || range.Length > MaxFileSize)
                        {
                            DeletePartialOrThrow(tempPath, "无效分段响应对应的旧数据无法清理");
                            throw new InvalidDataException("服务端返回了无效或不匹配的文件分段范围");
                        }
                    }
                    if (!append) offset = 0;

                    var expectedTotal = append
                        ? response.Content.Headers.ContentRange?.Length
                        : response.Content.Headers.ContentLength;
                    if (expectedTotal is > MaxFileSize)
                    {
                        DeletePartialOrThrow(tempPath, "超出限制的下载数据无法清理");
                        throw new InvalidDataException("接收文件超过 1 GB 限制");
                    }

                    await using var source = await response.Content.ReadAsStreamAsync(attemptCancellation.Token);
                    await using (var target = new FileStream(tempPath, append ? FileMode.Append : FileMode.Create,
                        FileAccess.Write, FileShare.None, 128 * 1024,
                        FileOptions.Asynchronous | FileOptions.SequentialScan))
                    {
                        var buffer = new byte[128 * 1024];
                        long received = 0;
                        try
                        {
                            int read;
                            while (true)
                            {
                                using var readCancellation = CancellationTokenSource.CreateLinkedTokenSource(attemptCancellation.Token);
                                readCancellation.CancelAfter(TimeSpan.FromSeconds(45));
                                read = await source.ReadAsync(buffer, readCancellation.Token);
                                if (read == 0) break;
                                received += read;
                                if (offset + received > MaxFileSize) throw new InvalidDataException("接收文件超过 1 GB 限制");
                                await target.WriteAsync(buffer.AsMemory(0, read), attemptCancellation.Token);
                                if (expectedTotal is > 0)
                                    progress?.Report(Math.Min(0.99, (double)(offset + received) / expectedTotal.Value));
                            }

                            if (response.Content.Headers.ContentLength is long expectedLength && received != expectedLength)
                                throw new IOException("文件长度不完整，可安全续传");
                        }
                        finally
                        {
                            // Persist partial bytes even when the response stream breaks or the
                            // caller cancels, so the next attempt resumes from durable data.
                            await target.FlushAsync(CancellationToken.None);
                            target.Flush(flushToDisk: true);
                        }
                    }

                    var finalLength = new FileInfo(tempPath).Length;
                    if (expectedTotal is long expectedFileLength && finalLength != expectedFileLength)
                        throw new IOException("文件长度不完整，可安全续传");
                    var expectedFileHash = response.Headers.TryGetValues("X-Nearlink-SHA256", out var expectedHashes)
                        ? expectedHashes.FirstOrDefault() : null;
                    if (string.IsNullOrWhiteSpace(expectedFileHash) || expectedFileHash.Length != 64 || !expectedFileHash.All(Uri.IsHexDigit))
                    {
                        DeletePartialOrThrow(tempPath, "缺少有效校验值时，未验证数据无法清理");
                        throw new InvalidDataException("接收端未提供有效的 SHA-256，拒绝保存未验证文件");
                    }
                    if (!string.Equals(await HashFileAsync(tempPath, cancellationToken), expectedFileHash, StringComparison.OrdinalIgnoreCase))
                    {
                        DeletePartialOrThrow(tempPath, "文件校验失败后，未验证数据无法清理");
                        if (append && attempt < MaxAttempts)
                        {
                            Logger.LogWarning("Resumed download no longer matches the remote file version; restarting from byte zero");
                            continue;
                        }
                        throw new InvalidDataException("文件完整性校验失败，已丢弃未验证数据");
                    }

                    File.Move(tempPath, destination, overwrite: true);
                    progress?.Report(1d);
                    Logger.LogInformation("Download completed: {Size} bytes, SHA-256 verified", finalLength);
                    return;
                }
                catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested)
                {
                    throw;
                }
                catch (OperationCanceledException ex)
                {
                    lastError = ex;
                    Logger.LogWarning(ex, "Download attempt timed out; attempt {Attempt}/{MaxAttempts}", attempt, MaxAttempts);
                    if (attempt < MaxAttempts) await retryBudget.DelayAsync(Backoff(attempt), cancellationToken);
                }
                catch (Exception ex) when (IsRetryable(ex))
                {
                    lastError = ex;
                    Logger.LogWarning(ex, "Download retry {Attempt}/{MaxAttempts}", attempt, MaxAttempts);
                    if (attempt < MaxAttempts) await retryBudget.DelayAsync(Backoff(attempt), cancellationToken);
                }
            }

            Logger.LogError(lastError, "Download exhausted {MaxAttempts} attempts; resumable data remains on disk", MaxAttempts);
            throw new IOException($"文件接收在 {MaxAttempts} 次尝试后仍未成功；已保留已接收的数据，可稍后重试", lastError);
        }
        finally
        {
            if (downloadSlotAcquired) DownloadSlots.Release();
            operationLock.Release();
        }
    }

    private static SemaphoreSlim GetOperationLock(string identity) =>
        OperationLocks[(StringComparer.Ordinal.GetHashCode(identity) & int.MaxValue) % OperationLocks.Length];

    private sealed class RouteAwareRetryBudget(Func<CancellationToken>? routeChangeTokenProvider)
    {
        private CancellationToken _lastRouteToken = routeChangeTokenProvider?.Invoke() ?? CancellationToken.None;
        private int _attemptsUsed;

        public bool TryBegin(out int attempt)
        {
            var currentRouteToken = routeChangeTokenProvider?.Invoke() ?? CancellationToken.None;
            if (!_lastRouteToken.Equals(currentRouteToken))
            {
                _lastRouteToken = currentRouteToken;
                _attemptsUsed = 0;
            }
            if (_attemptsUsed >= MaxAttempts)
            {
                attempt = 0;
                return false;
            }
            attempt = ++_attemptsUsed;
            return true;
        }

        public async Task DelayAsync(TimeSpan delay, CancellationToken cancellationToken)
        {
            if (!_lastRouteToken.CanBeCanceled)
            {
                await Task.Delay(delay, cancellationToken);
                return;
            }

            using var linked = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken, _lastRouteToken);
            try { await Task.Delay(delay, linked.Token); }
            catch (OperationCanceledException) when (!cancellationToken.IsCancellationRequested && _lastRouteToken.IsCancellationRequested) { }
        }
    }

    private static CancellationTokenSource CreateAttemptCancellation(CancellationToken operationToken,
        Func<CancellationToken>? routeChangeTokenProvider)
    {
        var routeToken = routeChangeTokenProvider?.Invoke() ?? CancellationToken.None;
        return routeToken.CanBeCanceled
            ? CancellationTokenSource.CreateLinkedTokenSource(operationToken, routeToken)
            : CancellationTokenSource.CreateLinkedTokenSource(operationToken);
    }

    private static async Task<string> HashFileAsync(string path, CancellationToken cancellationToken)
    {
        await using var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read,
            128 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan);
        return Convert.ToHexString(await SHA256.HashDataAsync(stream, cancellationToken));
    }

    private static bool IsTransient(HttpStatusCode status) => status is HttpStatusCode.RequestTimeout
        or HttpStatusCode.TooManyRequests or HttpStatusCode.InternalServerError
        or HttpStatusCode.BadGateway or HttpStatusCode.ServiceUnavailable or HttpStatusCode.GatewayTimeout;

    private static bool IsRetryable(Exception error)
    {
        if (error is InvalidDataException) return false;
        if (error is IOException) return true;
        if (error is not HttpRequestException httpError) return false;
        return httpError.StatusCode is null || IsTransient(httpError.StatusCode.Value);
    }

    private static TimeSpan GetRetryDelay(HttpResponseMessage response, int attempt)
    {
        var retryAfter = response.Headers.RetryAfter;
        var requested = retryAfter?.Delta ?? (retryAfter?.Date - DateTimeOffset.UtcNow);
        var baseDelay = requested is { } delay && delay > TimeSpan.Zero
            ? TimeSpan.FromSeconds(Math.Min(delay.TotalSeconds, 10))
            : Backoff(attempt);
        return baseDelay + TimeSpan.FromMilliseconds(Random.Shared.Next(0, 400));
    }

    private static TimeSpan Backoff(int attempt) => TimeSpan.FromMilliseconds(
        Math.Min(15_000, 500 * Math.Pow(2, attempt - 1)) + Random.Shared.Next(0, 400));

    private static string AddQuery(string url, string key, string value) =>
        $"{url}{(url.Contains('?') ? '&' : '?')}{Uri.EscapeDataString(key)}={Uri.EscapeDataString(value)}";

    private static string BuildTransferKey(string destination, FileInfo file, string sha256)
    {
        var identity = $"{destination}\n{file.Name}\n{file.Length}\n{sha256}";
        return Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(identity)));
    }

    private static string BuildLegacyTransferKey(string destination, FileInfo file, string sha256)
    {
        var identity = $"{destination}\n{file.FullName}\n{file.Length}\n{file.LastWriteTimeUtc.Ticks}\n{sha256}";
        return Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(identity)));
    }

    private static void TryDelete(string path)
    {
        try { if (File.Exists(path)) File.Delete(path); } catch { }
    }

    private static void DeletePartialOrThrow(string path, string message)
    {
        try { if (File.Exists(path)) File.Delete(path); }
        catch (Exception error) { throw new InvalidDataException(message, error); }
        if (File.Exists(path)) throw new InvalidDataException(message);
    }

    private sealed record UploadMetadata(string TransferId, string Name, long Size, string Sha256);
    private sealed record UploadStatus(long Offset, bool Completed);

}

/// <summary>
/// Durable sender-side transfer IDs. The previous atomic generation is retained
/// so a damaged current journal does not orphan receiver checkpoints.
/// </summary>
internal sealed class PersistentTransferJournal : IOutgoingTransferJournal
{
    public static readonly PersistentTransferJournal Instance = new(
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Nearlink"));

    private readonly object _sync = new();
    private readonly string _journalPath;
    private readonly string _backupPath;
    private Dictionary<string, JournalItem>? _items;

    internal PersistentTransferJournal(string root)
    {
        _journalPath = Path.Combine(root, "outgoing-transfers.json");
        _backupPath = _journalPath + ".bak";
    }

    public string GetOrCreate(string key, string legacyKey)
    {
        lock (_sync)
        {
            // Mutate a working copy so a failed durable write cannot leave the
            // process-local cache ahead of the journal on disk.
            var items = new Dictionary<string, JournalItem>(Load(), StringComparer.Ordinal);
            Prune(items);
            if (items.TryGetValue(key, out var existing) && IsValidTransferId(existing.TransferId))
            {
                items[key] = existing with { UpdatedUtc = DateTimeOffset.UtcNow };
                Save(items);
                return existing.TransferId;
            }
            items.Remove(key);
            if (items.Remove(legacyKey, out var legacy) && IsValidTransferId(legacy.TransferId))
            {
                items[key] = legacy with { UpdatedUtc = DateTimeOffset.UtcNow };
                Save(items);
                return legacy.TransferId;
            }
            var transferId = Guid.NewGuid().ToString("N");
            items[key] = new JournalItem(transferId, DateTimeOffset.UtcNow);
            Prune(items);
            Save(items);
            return transferId;
        }
    }

    public void Remove(string key, string transferId)
    {
        lock (_sync)
        {
            var items = new Dictionary<string, JournalItem>(Load(), StringComparer.Ordinal);
            if (items.TryGetValue(key, out var existing) && existing.TransferId == transferId)
            {
                items.Remove(key);
                try { Save(items); } catch { }
            }
        }
    }

    private Dictionary<string, JournalItem> Load()
    {
        if (_items is not null) return _items;
        if (File.Exists(_journalPath) && TryRead(_journalPath, out var current)) _items = current;
        else if (TryRead(_backupPath, out var backup)) _items = backup;
        else _items = [];
        Prune(_items);
        return _items;
    }

    private static bool TryRead(string path, out Dictionary<string, JournalItem> items)
    {
        try
        {
            items = File.Exists(path)
                ? JsonSerializer.Deserialize<Dictionary<string, JournalItem>>(File.ReadAllText(path)) ?? []
                : [];
            foreach (var key in items.Where(pair => !IsValidTransferId(pair.Value.TransferId))
                         .Select(pair => pair.Key).ToArray())
                items.Remove(key);
            return true;
        }
        catch
        {
            items = [];
            return false;
        }
    }

    private static bool IsValidTransferId(string id) => Guid.TryParseExact(id, "N", out _);

    private static void Prune(Dictionary<string, JournalItem> items)
    {
        var expiry = DateTimeOffset.UtcNow.AddDays(-7);
        foreach (var key in items.Where(pair => pair.Value.UpdatedUtc < expiry).Select(pair => pair.Key).ToArray())
            items.Remove(key);
        foreach (var key in items.OrderBy(pair => pair.Value.UpdatedUtc)
                     .Take(Math.Max(0, items.Count - 256)).Select(pair => pair.Key).ToArray())
            items.Remove(key);
    }

    private void Save(Dictionary<string, JournalItem> items)
    {
        var root = Path.GetDirectoryName(_journalPath)!;
        Directory.CreateDirectory(root);
        var tempPath = Path.Combine(root, $".outgoing-transfers-{Guid.NewGuid():N}.tmp");
        try
        {
            var bytes = JsonSerializer.SerializeToUtf8Bytes(items);
            using (var stream = new FileStream(tempPath, FileMode.CreateNew, FileAccess.Write, FileShare.None,
                16 * 1024, FileOptions.WriteThrough))
            {
                stream.Write(bytes);
                stream.Flush(flushToDisk: true);
            }
            if (File.Exists(_journalPath)) File.Replace(tempPath, _journalPath, _backupPath, ignoreMetadataErrors: true);
            else File.Move(tempPath, _journalPath);
            _items = items;
        }
        finally { try { if (File.Exists(tempPath)) File.Delete(tempPath); } catch { } }
    }

    private sealed record JournalItem(string TransferId, DateTimeOffset UpdatedUtc);
}
