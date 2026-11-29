using System.Text.Json;
using System.Security.Cryptography;

namespace Nearlink.Native;

/// <summary>
/// Owns durable transfer history and file storage. Writes are serialized and committed by
/// same-volume rename so a crash cannot expose a partial file or partially-written index.
/// </summary>
public sealed class TransferStore
{
    private const int CurrentSchema = 3;
    private const long JournalCompactThreshold = 1024 * 1024;
    private const long MaxFileSize = 1024L * 1024 * 1024;
    private static readonly JsonSerializerOptions JsonOptions = new(JsonSerializerDefaults.Web);
    private readonly string _root;
    private readonly string _indexPath;
    private readonly string _journalPath;
    private readonly Func<DateTime> _utcNow;
    private readonly TimeSpan _resumeMaintenanceInterval;
    private readonly object _resumeMaintenanceLock = new();
    private DateTime _lastResumeMaintenanceUtc = DateTime.MinValue;
    private readonly SemaphoreSlim[] _transferLocks = Enumerable.Range(0, 64).Select(_ => new SemaphoreSlim(1, 1)).ToArray();
    private readonly SemaphoreSlim _writeLock = new(1, 1);
    private readonly object _stateLock = new();
    private List<Entry> _history = [];

    public TransferStore(string root) : this(root, () => DateTime.UtcNow, TimeSpan.FromHours(1)) { }

    internal TransferStore(string root, Func<DateTime> utcNow, TimeSpan resumeMaintenanceInterval)
    {
        if (resumeMaintenanceInterval <= TimeSpan.Zero) throw new ArgumentOutOfRangeException(nameof(resumeMaintenanceInterval));
        _root = root;
        _indexPath = Path.Combine(root, "index.json");
        _journalPath = Path.Combine(root, "messages.jsonl");
        _utcNow = utcNow;
        _resumeMaintenanceInterval = resumeMaintenanceInterval;
    }

    public void Initialize()
    {
        Directory.CreateDirectory(_root);
        LoadIndex();
        foreach (var pattern in new[] { ".upload-*", ".index-*.tmp", ".journal-*.tmp", ".resume-*.tmp", ".entry-*.tmp" })
        {
            foreach (var pending in Directory.EnumerateFiles(_root, pattern))
                try { File.Delete(pending); } catch { }
        }
        var initializedAt = _utcNow();
        PruneExpiredResumeData(initializedAt, acquireTransferLocks: false);
        _lastResumeMaintenanceUtc = initializedAt;
        RecoverFileHistoryFromMetadata();
        RepairJournalTail();
        ReplayJournal();
    }

    private void PruneExpiredResumeDataIfDue()
    {
        lock (_resumeMaintenanceLock)
        {
            var now = _utcNow();
            if (now - _lastResumeMaintenanceUtc < _resumeMaintenanceInterval) return;
            _lastResumeMaintenanceUtc = now;
            PruneExpiredResumeData(now, acquireTransferLocks: true);
        }
    }

    private void PruneExpiredResumeData(DateTime now, bool acquireTransferLocks)
    {
        var expiredBefore = now.AddDays(-7);
        var orphanGraceBefore = now.AddDays(-1);
        var resumeManifests = Directory.EnumerateFiles(_root, ".resume-*.json").ToArray();
        var knownResumeIds = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var manifest in resumeManifests)
        {
            var transferId = Path.GetFileName(manifest)[8..^5];
            var transferLock = GetTransferLock(transferId);
            if (acquireTransferLocks) transferLock.Wait();
            try
            {
                knownResumeIds.Add(transferId);
                if (File.GetLastWriteTimeUtc(manifest) < expiredBefore)
                {
                    File.Delete(manifest);
                    TryDelete(Path.Combine(_root, $".resume-{transferId}.part"));
                    knownResumeIds.Remove(transferId);
                }
            }
            catch { }
            finally { if (acquireTransferLocks) transferLock.Release(); }
        }
        foreach (var part in Directory.EnumerateFiles(_root, ".resume-*.part"))
        {
            var transferId = Path.GetFileName(part)[8..^5];
            var transferLock = GetTransferLock(transferId);
            if (acquireTransferLocks) transferLock.Wait();
            try
            {
                if (!knownResumeIds.Contains(transferId) &&
                    File.GetLastWriteTimeUtc(part) < orphanGraceBefore)
                    File.Delete(part);
            }
            catch { }
            finally { if (acquireTransferLocks) transferLock.Release(); }
        }
    }

    public IReadOnlyList<Entry> GetHistory()
    {
        lock (_stateLock) return _history.ToArray();
    }

    public bool TryGetFile(string id, out Entry? entry)
    {
        entry = null;
        if (!IsSafeId(id)) return false;
        lock (_stateLock)
            entry = _history.LastOrDefault(item => item.Kind == "file" && item.Id == id);
        return entry is not null && File.Exists(GetFilePath(id));
    }

    public async Task<bool> VerifyStoredFileAsync(Entry entry, CancellationToken cancellationToken = default)
    {
        if (entry.Kind != "file" || !IsSafeId(entry.Id)) return false;
        var path = GetFilePath(entry.Id);
        if (!TryGetCompletedFileStamp(path, out var stamp) || stamp.Length != entry.Size)
        {
            await RemoveInvalidStoredFileAsync(entry, path, cancellationToken);
            return false;
        }

        // Older index versions did not store digests. Their caller computes a
        // digest from the bytes it is about to serve; size is still mandatory.
        if (string.IsNullOrWhiteSpace(entry.Sha256) || entry.Sha256.Length != 64 || !entry.Sha256.All(Uri.IsHexDigit))
            return true;
        string actualHash;
        try
        {
            await using var source = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read,
                128 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan);
            actualHash = Convert.ToHexString(await SHA256.HashDataAsync(source, cancellationToken));
        }
        catch (FileNotFoundException)
        {
            await RemoveInvalidStoredFileAsync(entry, path, cancellationToken);
            return false;
        }
        catch (DirectoryNotFoundException)
        {
            await RemoveInvalidStoredFileAsync(entry, path, cancellationToken);
            return false;
        }

        var valid = string.Equals(actualHash, entry.Sha256, StringComparison.OrdinalIgnoreCase) &&
                    TryGetCompletedFileStamp(path, out var after) && after == stamp;
        if (valid)
        {
            return true;
        }

        await RemoveInvalidStoredFileAsync(entry, path, cancellationToken);
        return false;
    }

    public async Task<VerifiedStoredFile?> OpenVerifiedStoredFileAsync(Entry entry,
        CancellationToken cancellationToken = default)
    {
        if (entry.Kind != "file" || !IsSafeId(entry.Id)) return null;
        var path = GetFilePath(entry.Id);
        FileStream source;
        try
        {
            // Keep the same handle open through the HTTP response. FileShare.Read
            // prevents a writer or rename from swapping bytes after verification.
            source = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read,
                128 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan);
        }
        catch (FileNotFoundException)
        {
            await RemoveInvalidStoredFileAsync(entry, path, cancellationToken);
            return null;
        }
        catch (DirectoryNotFoundException)
        {
            await RemoveInvalidStoredFileAsync(entry, path, cancellationToken);
            return null;
        }

        try
        {
            if (source.Length != entry.Size)
            {
                await source.DisposeAsync();
                await RemoveInvalidStoredFileAsync(entry, path, cancellationToken);
                return null;
            }
            var actualHash = Convert.ToHexString(await SHA256.HashDataAsync(source, cancellationToken));
            var hasRecordedHash = !string.IsNullOrWhiteSpace(entry.Sha256) && entry.Sha256.Length == 64 &&
                                  entry.Sha256.All(Uri.IsHexDigit);
            if (hasRecordedHash && !string.Equals(actualHash, entry.Sha256, StringComparison.OrdinalIgnoreCase))
            {
                await source.DisposeAsync();
                await RemoveInvalidStoredFileAsync(entry, path, cancellationToken);
                return null;
            }
            source.Position = 0;
            return new VerifiedStoredFile(source, actualHash);
        }
        catch
        {
            await source.DisposeAsync();
            throw;
        }
    }

    private async Task RemoveInvalidStoredFileAsync(Entry entry, string path, CancellationToken cancellationToken)
    {
        await _writeLock.WaitAsync(cancellationToken);
        try
        {
            List<Entry> previousHistory;
            List<Entry> updated;
            lock (_stateLock)
            {
                previousHistory = _history;
                updated = previousHistory.Where(item => item.Kind != "file" || item.Id != entry.Id).ToList();
                _history = updated;
            }
            TryDelete(GetFileMetadataPath(entry.Id));
            try { await WriteIndexAsync(updated, cancellationToken); }
            catch
            {
                lock (_stateLock) _history = previousHistory;
                throw;
            }
            DeleteFileOrThrow(path, "损坏的已完成文件无法清理");
        }
        finally { _writeLock.Release(); }
    }

    public string GetFilePath(string id)
    {
        if (!IsSafeId(id)) throw new ArgumentException("Invalid file id", nameof(id));
        return Path.Combine(_root, id);
    }

    public async Task<ResumableUploadState> GetResumableUploadStateAsync(ResumableUpload upload,
        CancellationToken cancellationToken = default)
    {
        ValidateResumableUpload(upload);
        PruneExpiredResumeDataIfDue();
        var transferLock = GetTransferLock(upload.TransferId);
        await transferLock.WaitAsync(cancellationToken);
        try
        {
            Entry? completed;
            var verified = await TryGetVerifiedCompletedUploadAsync(upload, cancellationToken);
            completed = verified.Entry;
            if (verified.Found) return new ResumableUploadState(upload.Size, verified.Entry!);
            var manifestPath = GetResumeManifestPath(upload.TransferId);
            var partPath = GetResumePartPath(upload.TransferId);
            if (File.Exists(manifestPath))
            {
                ResumableUpload stored;
                try
                {
                    stored = await ReadResumeManifestAsync(manifestPath, cancellationToken);
                }
                catch (Exception ex) when (ex is JsonException or InvalidDataException)
                {
                    // A crash can leave a truncated manifest. Recover a moved
                    // payload only when its size and SHA-256 match the request;
                    // otherwise discard unowned partial bytes and restart cleanly.
                    await _writeLock.WaitAsync(cancellationToken);
                    try
                    {
                        if (TryGetCompletedUpload(upload, out completed))
                            return new ResumableUploadState(upload.Size, completed!);
                        if (await TryRecoverMovedUploadAsync(upload, manifestPath, cancellationToken,
                                allowRequestMetadataWhenManifestIsCorrupt: true))
                            return new ResumableUploadState(upload.Size, FindCompletedUpload(upload)!);
                        ResetInvalidPartial(partPath);
                        TryDelete(manifestPath);
                        await WriteResumeManifestAsync(upload, manifestPath, cancellationToken);
                        return new ResumableUploadState(0, null);
                    }
                    finally { _writeLock.Release(); }
                }
                EnsureSameUpload(stored, upload);
                if (!File.Exists(partPath))
                {
                    await _writeLock.WaitAsync(cancellationToken);
                    try
                    {
                        if (TryGetCompletedUpload(upload, out completed))
                            return new ResumableUploadState(upload.Size, completed!);
                        if (await TryRecoverMovedUploadAsync(upload, manifestPath, cancellationToken))
                            return new ResumableUploadState(upload.Size, FindCompletedUpload(upload)!);
                    }
                    finally { _writeLock.Release(); }
                }
            }
            else
            {
                ResetInvalidPartial(partPath);
                await WriteResumeManifestAsync(upload, manifestPath, cancellationToken);
            }
            if (!File.Exists(manifestPath))
                await WriteResumeManifestAsync(upload, manifestPath, cancellationToken);
            if (upload.Size == 0 && !File.Exists(partPath))
            {
                await using var emptyPart = new FileStream(partPath, FileMode.CreateNew, FileAccess.Write, FileShare.Read,
                    1, FileOptions.Asynchronous | FileOptions.WriteThrough);
                await emptyPart.FlushAsync(cancellationToken);
                emptyPart.Flush(flushToDisk: true);
            }
            var offset = File.Exists(partPath) ? new FileInfo(partPath).Length : 0;
            if (offset > upload.Size)
            {
                ResetInvalidPartial(partPath);
                offset = 0;
            }
            return new ResumableUploadState(offset, null);
        }
        finally { transferLock.Release(); }
    }

    public async Task<long> AppendResumableChunkAsync(ResumableUpload upload, long offset,
        ReadOnlyMemory<byte> chunk, CancellationToken cancellationToken = default)
    {
        ValidateResumableUpload(upload);
        if (chunk.Length is <= 0 or > 4 * 1024 * 1024) throw new InvalidDataException("数据块大小无效");
        if (offset < 0 || offset > upload.Size - chunk.Length)
            throw new InvalidDataException("数据块位置超出文件范围");

        var transferLock = GetTransferLock(upload.TransferId);
        await transferLock.WaitAsync(cancellationToken);
        try
        {
            if (TryGetCompletedUpload(upload, out _)) return upload.Size;
            var manifestPath = GetResumeManifestPath(upload.TransferId);
            if (!File.Exists(manifestPath)) throw new InvalidDataException("未初始化此文件的断点传输");
            EnsureSameUpload(await ReadResumeManifestAsync(manifestPath, cancellationToken), upload);
            var partPath = GetResumePartPath(upload.TransferId);
            var currentOffset = File.Exists(partPath) ? new FileInfo(partPath).Length : 0;
            if (currentOffset > upload.Size)
            {
                ResetInvalidPartial(partPath);
                throw new InvalidDataException("断点数据超出文件大小，已清除；请重新查询断点");
            }

            if (offset < currentOffset)
            {
                if (offset + chunk.Length > currentOffset)
                    throw new InvalidDataException("数据块与已确认断点重叠");
                await using var existing = new FileStream(partPath, FileMode.Open, FileAccess.Read, FileShare.Read,
                    64 * 1024, FileOptions.Asynchronous | FileOptions.RandomAccess);
                existing.Position = offset;
                var comparison = new byte[chunk.Length];
                await existing.ReadExactlyAsync(comparison, cancellationToken);
                if (!comparison.AsSpan().SequenceEqual(chunk.Span))
                    throw new InvalidDataException("重试数据块与已保存内容不一致");
                return currentOffset;
            }
            if (offset != currentOffset) throw new InvalidDataException("数据块未按顺序到达");

            await using (var output = new FileStream(partPath, FileMode.OpenOrCreate, FileAccess.Write, FileShare.Read,
                128 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan))
            {
                output.Position = currentOffset;
                await output.WriteAsync(chunk, cancellationToken);
                await output.FlushAsync(cancellationToken);
                output.Flush(flushToDisk: true);
            }
            try { File.SetLastWriteTimeUtc(manifestPath, DateTime.UtcNow); } catch { }
            return currentOffset + chunk.Length;
        }
        finally { transferLock.Release(); }
    }

    public async Task<StoreResult> CompleteResumableUploadAsync(ResumableUpload upload,
        CancellationToken cancellationToken = default)
    {
        ValidateResumableUpload(upload);
        var partPath = GetResumePartPath(upload.TransferId);
        var transferLock = GetTransferLock(upload.TransferId);
        await transferLock.WaitAsync(cancellationToken);
        try
        {
            Entry? completed;
            var verified = await TryGetVerifiedCompletedUploadAsync(upload, cancellationToken);
            completed = verified.Entry;
            if (verified.Found) return new StoreResult(verified.Entry!, Created: false);
            var manifestPath = GetResumeManifestPath(upload.TransferId);
            if (!File.Exists(manifestPath)) throw new FileNotFoundException("找不到此文件的断点数据");
            var storedUpload = await ReadResumeManifestAsync(manifestPath, cancellationToken);
            EnsureSameUpload(storedUpload, upload);
            var length = File.Exists(partPath) ? new FileInfo(partPath).Length : 0;
            if (length != upload.Size) throw new InvalidDataException("文件尚未全部接收");
            string actualHash;
            await using (var source = new FileStream(partPath, FileMode.Open, FileAccess.Read, FileShare.Read,
                128 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan))
                actualHash = Convert.ToHexString(await SHA256.HashDataAsync(source, cancellationToken));
            if (!string.Equals(actualHash, upload.Sha256, StringComparison.OrdinalIgnoreCase))
                throw new InvalidDataException("文件完整性校验失败，断点数据已清除");

            var safeName = CleanFileName(upload.Name);
            var extension = Path.GetExtension(safeName);
            if (extension.Length > 16) extension = extension[..16];
            var id = $"{upload.TransferId}{extension}";
            var finalPath = GetFilePath(id);
            var item = new Entry(id, "file", storedUpload.From, upload.FromId, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                null, safeName, length, upload.ContentType, actualHash, upload.TransferId);
            await _writeLock.WaitAsync(cancellationToken);
            try
            {
                if (TryGetCompletedUpload(upload, out completed)) return new StoreResult(completed!, Created: false);
                await WriteFileMetadataAsync(item, cancellationToken);
                File.Move(partPath, finalPath);
                await AddEntryCoreAsync(item, cancellationToken);
                TryDelete(manifestPath);
                return new StoreResult(item, Created: true);
            }
            catch
            {
                try { if (File.Exists(finalPath)) File.Move(finalPath, partPath, overwrite: true); } catch { }
                // If the payload was moved back, the sidecar no longer describes
                // a committed file. Keep it only when rollback itself failed so
                // startup recovery can finish a commit whose final file survived.
                if (!File.Exists(finalPath)) TryDelete(GetFileMetadataPath(id));
                throw;
            }
            finally { _writeLock.Release(); }
        }
        catch (InvalidDataException ex) when (ex.Message.Contains("完整性校验失败", StringComparison.Ordinal))
        {
            ResetInvalidPartial(partPath);
            TryDelete(GetResumeManifestPath(upload.TransferId));
            throw;
        }
        finally { transferLock.Release(); }
    }

    private SemaphoreSlim GetTransferLock(string transferId) =>
        _transferLocks[(StringComparer.Ordinal.GetHashCode(transferId) & int.MaxValue) % _transferLocks.Length];

    private bool TryGetCompletedUpload(ResumableUpload upload, out Entry? entry)
    {
        lock (_stateLock) entry = _history.LastOrDefault(item => item.TransferId == upload.TransferId);
        if (entry is null) return false;
        EnsureSameUpload(entry, upload);
        return true;
    }

    private async Task<(bool Found, Entry? Entry)> TryGetVerifiedCompletedUploadAsync(ResumableUpload upload,
        CancellationToken cancellationToken)
    {
        if (!TryGetCompletedUpload(upload, out var completed)) return (false, null);
        return await VerifyStoredFileAsync(completed!, cancellationToken)
            ? (true, completed)
            : (false, null);
    }

    private static bool TryGetCompletedFileStamp(string path, out CompletedFileStamp stamp)
    {
        try
        {
            var info = new FileInfo(path);
            if (!info.Exists) { stamp = default; return false; }
            stamp = new CompletedFileStamp(info.Length, info.LastWriteTimeUtc.Ticks);
            return true;
        }
        catch (FileNotFoundException) { stamp = default; return false; }
        catch (DirectoryNotFoundException) { stamp = default; return false; }
    }

    private readonly record struct CompletedFileStamp(long Length, long LastWriteUtcTicks);

    private Entry? FindCompletedUpload(ResumableUpload upload)
    {
        lock (_stateLock) return _history.LastOrDefault(item => item.TransferId == upload.TransferId);
    }

    private async Task<bool> TryRecoverMovedUploadAsync(ResumableUpload upload, string manifestPath,
        CancellationToken cancellationToken, bool allowRequestMetadataWhenManifestIsCorrupt = false)
    {
        ResumableUpload storedUpload;
        try
        {
            storedUpload = await ReadResumeManifestAsync(manifestPath, cancellationToken);
        }
        catch (Exception ex) when (allowRequestMetadataWhenManifestIsCorrupt &&
                                  ex is JsonException or InvalidDataException)
        {
            storedUpload = upload;
        }
        EnsureSameUpload(storedUpload, upload);
        var extension = Path.GetExtension(CleanFileName(upload.Name));
        if (extension.Length > 16) extension = extension[..16];
        var id = $"{upload.TransferId}{extension}";
        var finalPath = GetFilePath(id);
        if (!File.Exists(finalPath)) return false;

        var info = new FileInfo(finalPath);
        string hash;
        await using (var file = new FileStream(finalPath, FileMode.Open, FileAccess.Read, FileShare.Read,
            128 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan))
            hash = Convert.ToHexString(await SHA256.HashDataAsync(file, cancellationToken));
        if (info.Length != upload.Size || !string.Equals(hash, upload.Sha256, StringComparison.OrdinalIgnoreCase))
        {
            DeleteFileOrThrow(finalPath, "损坏的提交文件无法清理");
            DeleteFileOrThrow(manifestPath, "损坏的传输记录无法清理");
            DeleteFileOrThrow(GetFileMetadataPath(id), "损坏的文件历史记录无法清理");
            return false;
        }

        var item = new Entry(id, "file", storedUpload.From, upload.FromId, new DateTimeOffset(info.LastWriteTimeUtc).ToUnixTimeMilliseconds(),
            null, CleanFileName(upload.Name), upload.Size, upload.ContentType, hash, upload.TransferId);
        await WriteFileMetadataAsync(item, cancellationToken);
        await AddEntryCoreAsync(item, cancellationToken);
        TryDelete(manifestPath);
        TryDelete(GetResumePartPath(upload.TransferId));
        return true;
    }

    private static void EnsureSameUpload(ResumableUpload existing, ResumableUpload requested)
    {
        if (existing.TransferId != requested.TransferId || existing.FromId != requested.FromId ||
            existing.Name != requested.Name || existing.Size != requested.Size ||
            !string.Equals(existing.ContentType, requested.ContentType, StringComparison.OrdinalIgnoreCase) ||
            !string.Equals(existing.Sha256, requested.Sha256, StringComparison.OrdinalIgnoreCase))
            throw new InvalidDataException("传输编号已用于其他文件");
    }

    private static void EnsureSameUpload(Entry existing, ResumableUpload requested)
    {
        if (existing.FromId != requested.FromId || existing.Name != requested.Name ||
            existing.Size != requested.Size ||
            !string.Equals(existing.ContentType, requested.ContentType, StringComparison.OrdinalIgnoreCase) ||
            !string.Equals(existing.Sha256, requested.Sha256, StringComparison.OrdinalIgnoreCase))
            throw new InvalidDataException("传输编号已用于其他文件");
    }

    private static void ValidateResumableUpload(ResumableUpload upload)
    {
        if (!Guid.TryParseExact(upload.TransferId, "N", out _) || upload.Size < 0 || upload.Size > MaxFileSize ||
            upload.Sha256.Length != 64 || !upload.Sha256.All(Uri.IsHexDigit) ||
            string.IsNullOrWhiteSpace(upload.Name) || string.IsNullOrWhiteSpace(upload.From) || string.IsNullOrWhiteSpace(upload.FromId))
            throw new InvalidDataException("断点传输信息无效");
    }

    private string GetResumePartPath(string transferId) => Path.Combine(_root, $".resume-{transferId}.part");
    private string GetResumeManifestPath(string transferId) => Path.Combine(_root, $".resume-{transferId}.json");

    private static void ResetInvalidPartial(string partPath)
    {
        try { if (File.Exists(partPath)) File.Delete(partPath); }
        catch (Exception error) { throw new InvalidDataException("损坏的断点数据无法清理", error); }
        if (File.Exists(partPath)) throw new InvalidDataException("损坏的断点数据无法清理");
    }

    private static void DeleteFileOrThrow(string path, string message)
    {
        try { if (File.Exists(path)) File.Delete(path); }
        catch (Exception error) { throw new InvalidDataException(message, error); }
        if (File.Exists(path)) throw new InvalidDataException(message);
    }

    private async Task WriteResumeManifestAsync(ResumableUpload upload, string path, CancellationToken cancellationToken)
    {
        var tempPath = Path.Combine(_root, $".resume-{upload.TransferId}-{Guid.NewGuid():N}.tmp");
        try
        {
            await using (var stream = new FileStream(tempPath, FileMode.CreateNew, FileAccess.Write, FileShare.None,
                16 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan))
            {
                await JsonSerializer.SerializeAsync(stream, upload, JsonOptions, cancellationToken);
                await stream.FlushAsync(cancellationToken);
                stream.Flush(flushToDisk: true);
            }
            File.Move(tempPath, path, overwrite: true);
        }
        finally { TryDelete(tempPath); }
    }

    private static async Task<ResumableUpload> ReadResumeManifestAsync(string path, CancellationToken cancellationToken)
    {
        await using var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read,
            16 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan);
        return await JsonSerializer.DeserializeAsync<ResumableUpload>(stream, JsonOptions, cancellationToken)
            ?? throw new InvalidDataException("断点传输记录损坏");
    }

    public async Task<Entry> AddMessageAsync(string text, string from, string fromId, CancellationToken cancellationToken = default)
    {
        var item = new Entry(Guid.NewGuid().ToString("N"), "message", from, fromId,
            DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(), text, null, 0, null);
        await AppendMessageAsync(item, cancellationToken);
        return item;
    }

    public async Task<StoreResult> StoreFileAsync(Stream source, string originalName, long declaredLength,
        string from, string fromId, string? contentType, string? transferId = null, string? expectedSha256 = null,
        CancellationToken cancellationToken = default)
    {
        if (declaredLength < 0 || declaredLength > MaxFileSize)
            throw new InvalidDataException("单个文件不能超过 1 GB");
        if (!string.IsNullOrWhiteSpace(transferId) && !Guid.TryParseExact(transferId, "N", out _))
            throw new InvalidDataException("传输编号无效");
        if (!string.IsNullOrWhiteSpace(expectedSha256) &&
            (expectedSha256.Length != 64 || !expectedSha256.All(Uri.IsHexDigit)))
            throw new InvalidDataException("文件校验值无效");

        var safeName = CleanFileName(originalName);
        var normalizedContentType = string.IsNullOrWhiteSpace(contentType) ? "application/octet-stream" : contentType;
        var extension = Path.GetExtension(safeName);
        if (extension.Length > 16) extension = extension[..16];
        var id = $"{DateTimeOffset.UtcNow.ToUnixTimeMilliseconds()}-{Guid.NewGuid():N}{extension}";
        var finalPath = GetFilePath(id);
        var tempPath = Path.Combine(_root, $".upload-{Guid.NewGuid():N}");
        long actualLength = 0;

        await _writeLock.WaitAsync(cancellationToken);
        try
        {
            // A legacy request without a digest must be streamed and hashed before
            // it can be treated as an idempotent retry.
            var existing = string.IsNullOrWhiteSpace(expectedSha256) ? null : FindExistingTransfer(expectedSha256);
            if (existing is not null) return existing;
        }
        finally { _writeLock.Release(); }

        try
        {
            using var hasher = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            await using (var output = new FileStream(tempPath, FileMode.CreateNew, FileAccess.Write, FileShare.None,
                128 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan))
            {
                var buffer = new byte[128 * 1024];
                int read;
                while ((read = await source.ReadAsync(buffer, cancellationToken)) > 0)
                {
                    actualLength += read;
                    if (actualLength > MaxFileSize || actualLength > declaredLength)
                        throw new InvalidDataException("上传内容超过声明大小或 1 GB 限制");
                    hasher.AppendData(buffer, 0, read);
                    await output.WriteAsync(buffer.AsMemory(0, read), cancellationToken);
                }
                await output.FlushAsync(cancellationToken);
                output.Flush(flushToDisk: true);
            }

            if (actualLength != declaredLength) throw new EndOfStreamException("上传内容长度与声明不一致");
            var actualHash = Convert.ToHexString(hasher.GetHashAndReset());
            if (!string.IsNullOrWhiteSpace(expectedSha256) &&
                !string.Equals(actualHash, expectedSha256, StringComparison.OrdinalIgnoreCase))
                throw new InvalidDataException("上传文件校验失败");
            var item = new Entry(id, "file", from, fromId, DateTimeOffset.UtcNow.ToUnixTimeMilliseconds(),
                null, safeName, actualLength, normalizedContentType,
                actualHash, transferId);

            await _writeLock.WaitAsync(cancellationToken);
            try
            {
                // A duplicate may have completed while this request was streaming.
                var existing = FindExistingTransfer(actualHash);
                if (existing is not null)
                {
                    TryDelete(tempPath);
                    return existing;
                }
                await WriteFileMetadataAsync(item, cancellationToken);
                File.Move(tempPath, finalPath);
                await AddEntryCoreAsync(item, cancellationToken);
                return new StoreResult(item, Created: true);
            }
            finally { _writeLock.Release(); }
        }
        catch
        {
            TryDelete(tempPath);
            TryDelete(finalPath);
            TryDelete(GetFileMetadataPath(id));
            throw;
        }

        StoreResult? FindExistingTransfer(string hashToCompare)
        {
            if (string.IsNullOrWhiteSpace(transferId)) return null;
            Entry? existing;
            lock (_stateLock) existing = _history.LastOrDefault(item => item.TransferId == transferId);
            if (existing is null) return null;
            if (existing.FromId != fromId || existing.Name != safeName || existing.Size != declaredLength ||
                !string.Equals(existing.ContentType, normalizedContentType, StringComparison.OrdinalIgnoreCase) ||
                !string.Equals(existing.Sha256, hashToCompare, StringComparison.OrdinalIgnoreCase))
                throw new InvalidDataException("传输编号已用于其他文件");
            return new StoreResult(existing, Created: false);
        }
    }

    private async Task AppendMessageAsync(Entry item, CancellationToken cancellationToken)
    {
        await _writeLock.WaitAsync(cancellationToken);
        try
        {
            await AppendJournalEntryAsync(item, cancellationToken);
            lock (_stateLock) _history = [.. _history, item];
            try
            {
                if (new FileInfo(_journalPath).Length >= JournalCompactThreshold)
                {
                    await WriteIndexAsync(GetHistorySnapshot(), cancellationToken);
                    await ResetJournalAsync(cancellationToken);
                }
            }
            catch { /* The flushed journal remains the durable source if compaction fails. */ }
        }
        finally { _writeLock.Release(); }
    }

    private async Task AddEntryCoreAsync(Entry item, CancellationToken cancellationToken)
    {
        List<Entry> before;
        List<Entry> updated;
        lock (_stateLock)
        {
            before = _history;
            updated = [.. before, item];
            _history = updated;
        }

        try
        {
            await WriteIndexAsync(updated, cancellationToken);
            try { await ResetJournalAsync(cancellationToken); } catch { }
        }
        catch
        {
            lock (_stateLock) _history = before;
            throw;
        }
    }

    private async Task WriteIndexAsync(List<Entry> entries, CancellationToken cancellationToken)
    {
        var tempPath = Path.Combine(_root, $".index-{Guid.NewGuid():N}.tmp");
        try
        {
            await using (var stream = new FileStream(tempPath, FileMode.CreateNew, FileAccess.Write, FileShare.None,
                32 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan))
            {
                await JsonSerializer.SerializeAsync(stream, new IndexDocument(CurrentSchema, entries), JsonOptions, cancellationToken);
                await stream.FlushAsync(cancellationToken);
                stream.Flush(flushToDisk: true);
            }
            File.Move(tempPath, _indexPath, overwrite: true);
        }
        finally { TryDelete(tempPath); }
    }

    private string GetFileMetadataPath(string id) => Path.Combine(_root, $".entry-{id}.json");

    private async Task WriteFileMetadataAsync(Entry entry, CancellationToken cancellationToken)
    {
        var path = GetFileMetadataPath(entry.Id);
        var tempPath = Path.Combine(_root, $".entry-{entry.Id}-{Guid.NewGuid():N}.tmp");
        try
        {
            var bytes = JsonSerializer.SerializeToUtf8Bytes(entry, JsonOptions);
            await using (var stream = new FileStream(tempPath, FileMode.CreateNew, FileAccess.Write, FileShare.None,
                16 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan))
            {
                await stream.WriteAsync(bytes, cancellationToken);
                await stream.FlushAsync(cancellationToken);
                stream.Flush(flushToDisk: true);
            }
            File.Move(tempPath, path, overwrite: true);
        }
        finally { TryDelete(tempPath); }
    }

    private void RecoverFileHistoryFromMetadata()
    {
        var known = new HashSet<string>(GetHistorySnapshot().Where(item => item.Kind == "file")
            .Select(item => item.Id), StringComparer.Ordinal);
        var recovered = false;
        foreach (var path in Directory.EnumerateFiles(_root, ".entry-*.json"))
        {
            var fileName = Path.GetFileName(path);
            var id = fileName.Length > 12 ? fileName[7..^5] : "";
            try
            {
                if (!IsSafeId(id)) { TryDelete(path); continue; }
                var entry = JsonSerializer.Deserialize<Entry>(File.ReadAllText(path), JsonOptions);
                if (entry is null || entry.Id != id || !IsValidEntry(entry))
                {
                    // The regular index can refresh a bad sidecar. If neither has
                    // valid metadata, it is safer to leave the file unlisted.
                    if (!known.Contains(id)) TryDelete(path);
                    continue;
                }
                if (known.Add(id))
                {
                    lock (_stateLock) _history.Add(entry);
                    recovered = true;
                }
            }
            catch
            {
                if (!known.Contains(id)) TryDelete(path);
            }
        }

        var history = GetHistorySnapshot();
        foreach (var entry in history.Where(item => item.Kind == "file" && File.Exists(GetFilePath(item.Id))))
        {
            var path = GetFileMetadataPath(entry.Id);
            var matches = false;
            try
            {
                var saved = JsonSerializer.Deserialize<Entry>(File.ReadAllText(path), JsonOptions);
                matches = saved == entry;
            }
            catch { }
            if (matches) continue;
            try { WriteFileMetadataSynchronously(entry, path); } catch { }
        }

        if (!recovered) return;
        lock (_stateLock) _history = _history.OrderBy(item => item.Time).ToList();
        try { WriteIndexSynchronously(GetHistorySnapshot()); } catch { }
    }

    private void WriteFileMetadataSynchronously(Entry entry, string path)
    {
        var tempPath = Path.Combine(_root, $".entry-{entry.Id}-{Guid.NewGuid():N}.tmp");
        try
        {
            var bytes = JsonSerializer.SerializeToUtf8Bytes(entry, JsonOptions);
            using (var stream = new FileStream(tempPath, FileMode.CreateNew, FileAccess.Write, FileShare.None))
            {
                stream.Write(bytes);
                stream.Flush(flushToDisk: true);
            }
            File.Move(tempPath, path, overwrite: true);
        }
        finally { TryDelete(tempPath); }
    }

    private void WriteIndexSynchronously(List<Entry> entries)
    {
        var tempPath = Path.Combine(_root, $".index-{Guid.NewGuid():N}.tmp");
        try
        {
            var bytes = JsonSerializer.SerializeToUtf8Bytes(new IndexDocument(CurrentSchema, entries), JsonOptions);
            using (var stream = new FileStream(tempPath, FileMode.CreateNew, FileAccess.Write, FileShare.None))
            {
                stream.Write(bytes);
                stream.Flush(flushToDisk: true);
            }
            File.Move(tempPath, _indexPath, overwrite: true);
        }
        finally { TryDelete(tempPath); }
    }

    private async Task AppendJournalEntryAsync(Entry item, CancellationToken cancellationToken)
    {
        var bytes = JsonSerializer.SerializeToUtf8Bytes(item, JsonOptions);
        var previousLength = File.Exists(_journalPath) ? new FileInfo(_journalPath).Length : 0;
        try
        {
            await using var stream = new FileStream(_journalPath, FileMode.Append, FileAccess.Write, FileShare.Read,
                16 * 1024, FileOptions.Asynchronous | FileOptions.SequentialScan);
            await stream.WriteAsync(bytes, cancellationToken);
            await stream.WriteAsync("\n"u8.ToArray(), cancellationToken);
            await stream.FlushAsync(cancellationToken);
            stream.Flush(flushToDisk: true);
        }
        catch
        {
            try
            {
                await using var stream = new FileStream(_journalPath, FileMode.OpenOrCreate, FileAccess.Write, FileShare.Read);
                stream.SetLength(previousLength);
                stream.Flush(flushToDisk: true);
            }
            catch { }
            throw;
        }
    }

    private async Task ResetJournalAsync(CancellationToken cancellationToken)
    {
        var tempPath = Path.Combine(_root, $".journal-{Guid.NewGuid():N}.tmp");
        try
        {
            await using (var stream = new FileStream(tempPath, FileMode.CreateNew, FileAccess.Write, FileShare.None,
                4096, FileOptions.Asynchronous))
            {
                await stream.FlushAsync(cancellationToken);
                stream.Flush(flushToDisk: true);
            }
            File.Move(tempPath, _journalPath, overwrite: true);
        }
        finally { TryDelete(tempPath); }
    }

    private List<Entry> GetHistorySnapshot()
    {
        lock (_stateLock) return [.. _history];
    }

    private void RepairJournalTail()
    {
        if (!File.Exists(_journalPath)) return;
        try
        {
            using var stream = new FileStream(_journalPath, FileMode.Open, FileAccess.ReadWrite, FileShare.Read);
            var lastByte = -1;
            for (long index = stream.Length - 1; index >= 0; index--)
            {
                stream.Position = index;
                lastByte = stream.ReadByte();
                if (lastByte == '\n') { stream.SetLength(index + 1); return; }
            }
            stream.SetLength(0);
        }
        catch { }
    }

    private void ReplayJournal()
    {
        if (!File.Exists(_journalPath)) return;
        try
        {
            var known = new HashSet<string>(GetHistorySnapshot().Select(item => item.Id), StringComparer.Ordinal);
            foreach (var line in File.ReadLines(_journalPath))
            {
                try
                {
                    var item = JsonSerializer.Deserialize<Entry>(line, JsonOptions);
                    if (item is not null && item.Kind == "message" && !string.IsNullOrWhiteSpace(item.Text) && known.Add(item.Id))
                        lock (_stateLock) _history.Add(item);
                }
                catch { }
            }
            lock (_stateLock) _history = _history.OrderBy(item => item.Time).ToList();
        }
        catch { }
    }

    private void LoadIndex()
    {
        if (!File.Exists(_indexPath)) return;
        try
        {
            using var document = JsonDocument.Parse(File.ReadAllText(_indexPath));
            List<Entry> entries;
            if (document.RootElement.ValueKind == JsonValueKind.Array)
            {
                // Migrate the original file-only index format.
                entries = (JsonSerializer.Deserialize<List<LegacyFileRecord>>(document.RootElement.GetRawText(), JsonOptions) ?? [])
                    .Where(file => IsSafeId(file.Id) && File.Exists(GetFilePath(file.Id)))
                    .Select(file => new Entry(file.Id, "file", file.From, file.FromId, file.Time, null,
                        CleanFileName(file.Name), file.Size, file.ContentType)).ToList();
            }
            else
            {
                var index = document.RootElement.Deserialize<IndexDocument>(JsonOptions);
                entries = index is { Schema: >= 1 and <= CurrentSchema } ? index.Items ?? [] : [];
                entries = entries.Where(IsValidEntry).ToList();
            }
            lock (_stateLock) _history = entries.OrderBy(item => item.Time).ToList();
        }
        catch
        {
            // A corrupt index must not prevent the receiver from starting; intact files remain on disk.
            lock (_stateLock) _history = [];
        }
    }

    private bool IsValidEntry(Entry item) => item is not null
        && !string.IsNullOrWhiteSpace(item.Id)
        && (item.Kind == "message" || item.Kind == "file" && IsSafeId(item.Id) && File.Exists(GetFilePath(item.Id)) &&
            item.Size >= 0 && !string.IsNullOrWhiteSpace(item.Name) && !string.IsNullOrWhiteSpace(item.From) &&
            !string.IsNullOrWhiteSpace(item.FromId) &&
            (string.IsNullOrWhiteSpace(item.Sha256) || item.Sha256.Length == 64 && item.Sha256.All(Uri.IsHexDigit)))
        && (item.Kind != "message" || !string.IsNullOrWhiteSpace(item.Text));

    private static bool IsSafeId(string? id) => !string.IsNullOrWhiteSpace(id)
        && id.Length <= 255 && Path.GetFileName(id) == id && id is not "." and not ".."
        && !id.Contains(Path.DirectorySeparatorChar) && !id.Contains(Path.AltDirectorySeparatorChar);

    private static string CleanFileName(string? name)
    {
        var value = (name ?? "文件").Replace('\\', '/');
        value = value[(value.LastIndexOf('/') + 1)..];
        value = new string(value.Where(ch => !char.IsControl(ch) && ch is not '<' and not '>').ToArray()).Trim();
        if (string.IsNullOrWhiteSpace(value)) value = "文件";
        return value.Length > 240 ? value[..240] : value;
    }

    private static void TryDelete(string path)
    {
        try { if (File.Exists(path)) File.Delete(path); } catch { }
    }

    private sealed class IndexDocument
    {
        public int Schema { get; set; }
        public List<Entry> Items { get; set; } = [];
        public IndexDocument() { }
        public IndexDocument(int schema, List<Entry> items) { Schema = schema; Items = items; }
    }

    private sealed class LegacyFileRecord
    {
        public string Id { get; set; } = "";
        public string Name { get; set; } = "";
        public long Size { get; set; }
        public long Time { get; set; }
        public string From { get; set; } = "";
        public string FromId { get; set; } = "";
        public string ContentType { get; set; } = "application/octet-stream";
    }

    public sealed record StoreResult(Entry Entry, bool Created);
    public sealed record ResumableUpload(string TransferId, string Name, string From, string FromId,
        long Size, string Sha256, string ContentType);
    public sealed record ResumableUploadState(long Offset, Entry? Completed);
    public sealed record VerifiedStoredFile(FileStream Stream, string Sha256);

    public sealed record Entry(string Id, string Kind, string From, string FromId, long Time,
        string? Text, string? Name, long Size, string? ContentType, string? Sha256 = null, string? TransferId = null);
}
