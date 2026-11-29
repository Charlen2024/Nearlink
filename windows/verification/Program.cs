using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Net.Sockets;
using Nearlink.Native;

internal static class Program
{
    private static async Task<int> Main(string[] args)
    {
        var checks = new (string Name, Func<Task> Run)[]
        {
            ("corrupt manifest resets safely", CorruptManifestResetsSafelyAsync),
            ("committed payload recovery cleans stale part", CommittedPayloadRecoveryAsync),
            ("failed history commit rolls back cleanly and can be retried", FailedHistoryCommitCanBeRetriedAsync),
            ("corrupt moved payload resets and can be retransmitted", CorruptMovedPayloadResetsSafelyAsync),
            ("corrupt completed payload is removed from history and can be retransmitted", CorruptCompletedPayloadCanBeRetriedAsync),
            ("file history recovers from metadata after index corruption", FileHistoryRecoversFromMetadataAsync),
            ("corrupt recovered payload cannot be resurrected", CorruptRecoveredPayloadCannotBeResurrectedAsync),
            ("metadata conflict preserves partial bytes", MetadataConflictPreservesPartialAsync),
            ("presentation metadata changes preserve a resumable upload", PresentationMetadataChangesPreserveResumeAsync),
            ("hash mismatch discards partial and allows clean retransmission", HashMismatchAllowsCleanRetryAsync),
            ("oversized partial checkpoints reset safely", OversizedPartialResetAsync),
            ("follows shared protocol v2 conformance vector", SharedProtocolV2ConformanceVectorAsync),
            ("orphan pruning preserves live resume data", OrphanPruningIsSafeAsync),
            ("runtime maintenance prunes expired resume data without deleting recent transfers", RuntimeResumeMaintenanceAsync),
            ("independent uploads complete concurrently", ConcurrentUploadsRemainIsolatedAsync),
            ("outgoing uploads are bounded across concurrent callers", OutgoingUploadConcurrencyIsBoundedAsync),
            ("concurrent downloads are bounded and preserve every payload", DownloadConcurrencyIsBoundedAsync),
            ("concurrent duplicate chunks are committed once", ConcurrentDuplicateChunksAreIdempotentAsync),
            ("download resumes after route change", DownloadResumesAfterRouteChangeAsync),
            ("download retry budget resets across repeated route changes", DownloadRetriesAcrossRepeatedRouteChangesAsync),
            ("download resumes persisted partial in a new operation", DownloadResumesAcrossOperationsAsync),
            ("download restarts from zero when a server ignores Range", DownloadRestartsWhenServerIgnoresRangeAsync),
            ("download restarts when a resumed range belongs to a new file version", DownloadRestartsAfterRemoteVersionChangeAsync),
            ("rejects partial HTTP range that stops before the object end", RejectsIncompleteDownloadRangeAsync),
            ("upload resumes after lost chunk acknowledgement and route change", UploadResumesAfterRouteChangeAsync),
            ("upload reconciles a lost acknowledgement on the final chunk attempt", UploadReconcilesFinalLostChunkAcknowledgementAsync),
            ("upload retries an idempotent chunk when status reconciliation is temporarily unavailable", UploadRetriesChunkWhenStatusIsUnavailableAsync),
            ("upload retry budget resets across repeated route changes", UploadRetriesAcrossRepeatedRouteChangesAsync),
            ("rejects invalid server resume offsets", RejectsInvalidUploadOffsetsAsync),
            ("accepts legacy upload status without completed marker", AcceptsLegacyUploadStatusAsync),
            ("rejects server offset regression after a lost chunk acknowledgement", RejectsRegressingUploadOffsetAsync),
            ("upload retries a lost completion acknowledgement idempotently", UploadRetriesLostCompletionAcknowledgementAsync),
            ("upload commit remains idempotent across repeated route changes", UploadCommitSurvivesRepeatedRouteChangesAsync),
            ("sender journal recovers IDs from its previous valid generation", SenderJournalRecoversPreviousGenerationAsync),
            ("sender journal recovers when the current generation is missing", SenderJournalRecoversMissingGenerationAsync),
            ("sender journal replaces malformed transfer IDs", SenderJournalReplacesMalformedTransferIdsAsync),
            ("Windows HTTP receiver follows shared protocol v2 conformance vector", WindowsHttpReceiverFollowsSharedProtocolV2ConformanceVectorAsync),
            ("sender and real Windows HTTP receiver interoperate", SenderAndWindowsReceiverInteroperateAsync),
            ("production sender resumes after real receiver commits a chunk but its ACK is lost", ProductionHttpTransferRecoversLostChunkAcknowledgementAsync),
            ("Android phone upload approval and ticket protocol interoperate", AndroidPhoneUploadGrantInteroperatesAsync),
            ("paired desktop session follows a refreshed route during upload", PairedDesktopSessionFollowsRefreshedRouteAsync),
            ("paired Windows hosts transfer concurrently in both directions and resume lost acknowledgements", PairedWindowsHostsExchangeFilesAsync)
        };

        var failures = 0;
        foreach (var (name, run) in checks)
        {
            try
            {
                await run();
                Console.WriteLine($"PASS {name}");
            }
            catch (Exception error)
            {
                failures++;
                Console.Error.WriteLine($"FAIL {name}: {error}");
            }
        }

        Console.WriteLine($"{checks.Length - failures}/{checks.Length} checks passed");
        return failures == 0 ? 0 : 1;
    }

    private static async Task CorruptManifestResetsSafelyAsync()
    {
        await WithStoreAsync(async (store, root) =>
        {
            var bytes = Payload(32 * 1024 + 11, 17);
            var upload = CreateUpload(bytes);
            await store.GetResumableUploadStateAsync(upload);
            await store.AppendResumableChunkAsync(upload, 0, bytes.AsMemory(0, 4096));
            await File.WriteAllTextAsync(ManifestPath(root, upload), "{ damaged");

            var reset = await store.GetResumableUploadStateAsync(upload);
            Equal(0L, reset.Offset, "damaged checkpoint must restart at zero");
            False(File.Exists(PartPath(root, upload)), "unverifiable bytes should be deleted");

            await store.AppendResumableChunkAsync(upload, 0, bytes);
            var completed = await store.CompleteResumableUploadAsync(upload);
            BytesEqual(bytes, await File.ReadAllBytesAsync(store.GetFilePath(completed.Entry.Id)));
        });
    }

    private static async Task FailedHistoryCommitCanBeRetriedAsync()
    {
        await WithStoreAsync(async (store, root) =>
        {
            var bytes = Payload(48 * 1024 + 19, 23);
            var upload = CreateUpload(bytes, "history-retry.bin");
            await store.GetResumableUploadStateAsync(upload);
            await store.AppendResumableChunkAsync(upload, 0, bytes);

            // Make the atomic index replacement fail after the payload and its
            // metadata have been staged, exercising the real rollback path.
            var indexPath = Path.Combine(root, "index.json");
            Directory.CreateDirectory(indexPath);
            try
            {
                await store.CompleteResumableUploadAsync(upload);
                throw new InvalidOperationException("history commit should fail while index.json is a directory");
            }
            catch (Exception error) when (error is IOException or UnauthorizedAccessException) { }

            BytesEqual(bytes, await File.ReadAllBytesAsync(PartPath(root, upload)),
                "failed history commit must restore the durable partial payload");
            True(File.Exists(ManifestPath(root, upload)), "failed history commit must retain the resume manifest");
            False(Directory.EnumerateFiles(root, ".entry-*.json").Any(),
                "rolled-back payload must not leave committed-file metadata behind");
            Equal(0, store.GetHistory().Count, "failed commit must not publish a history entry");

            Directory.Delete(indexPath);
            var completed = await store.CompleteResumableUploadAsync(upload);
            BytesEqual(bytes, await File.ReadAllBytesAsync(store.GetFilePath(completed.Entry.Id)),
                "the retained upload should complete when history storage recovers");
            Equal(1, store.GetHistory().Count, "successful retry must publish exactly one history entry");
        });
    }

    private static async Task CommittedPayloadRecoveryAsync()
    {
        await WithStoreAsync(async (store, root) =>
        {
            var bytes = Payload(24 * 1024 + 3, 23);
            var upload = CreateUpload(bytes, "recovered.bin");
            await File.WriteAllTextAsync(ManifestPath(root, upload), "not-json");
            await File.WriteAllBytesAsync(store.GetFilePath(upload.TransferId + ".bin"), bytes);
            await File.WriteAllBytesAsync(PartPath(root, upload), bytes.AsMemory(0, 128).ToArray());

            var recovered = await store.GetResumableUploadStateAsync(upload);
            Equal((long)bytes.Length, recovered.Offset, "verified final file should be reported complete");
            True(recovered.Completed is not null, "completion record should be rebuilt");
            False(File.Exists(PartPath(root, upload)), "stale partial must be removed after recovery");
        });
    }

    private static async Task CorruptMovedPayloadResetsSafelyAsync()
    {
        await WithStoreAsync(async (store, root) =>
        {
            var bytes = Payload(20 * 1024 + 9, 29);
            var upload = CreateUpload(bytes, "corrupt-moved.bin");
            await store.GetResumableUploadStateAsync(upload);
            await store.AppendResumableChunkAsync(upload, 0, bytes);
            var finalPath = store.GetFilePath(upload.TransferId + ".bin");
            File.Move(PartPath(root, upload), finalPath);
            var corrupt = bytes.ToArray();
            corrupt[corrupt.Length / 2] ^= 0xff;
            await File.WriteAllBytesAsync(finalPath, corrupt);

            var reset = await store.GetResumableUploadStateAsync(upload);
            Equal(0L, reset.Offset, "invalid moved payload must restart at zero");
            False(File.Exists(finalPath), "invalid moved payload must be discarded before retry");

            await store.AppendResumableChunkAsync(upload, 0, bytes);
            var completed = await store.CompleteResumableUploadAsync(upload);
            BytesEqual(bytes, await File.ReadAllBytesAsync(store.GetFilePath(completed.Entry.Id)));
        });
    }

    private static async Task CorruptCompletedPayloadCanBeRetriedAsync()
    {
        await WithStoreAsync(async (store, _) =>
        {
            var bytes = Payload(24 * 1024 + 13, 31);
            var upload = CreateUpload(bytes, "completed-corrupt.bin");
            await store.GetResumableUploadStateAsync(upload);
            await store.AppendResumableChunkAsync(upload, 0, bytes);
            var first = await store.CompleteResumableUploadAsync(upload);
            var finalPath = store.GetFilePath(first.Entry.Id);

            var verified = await store.GetResumableUploadStateAsync(upload);
            Equal(bytes.Length, verified.Offset, "verified completion should report the full durable offset");
            True(verified.Completed is not null, "completed payload should be cached after verification");
            var originalWriteTime = File.GetLastWriteTimeUtc(finalPath);

            var corrupted = bytes.ToArray();
            corrupted[corrupted.Length / 2] ^= 0xff;
            await File.WriteAllBytesAsync(finalPath, corrupted);
            File.SetLastWriteTimeUtc(finalPath, originalWriteTime);

            var reset = await store.GetResumableUploadStateAsync(upload);
            Equal(0L, reset.Offset, "corrupt completed payload must be treated as a fresh transfer");
            False(File.Exists(finalPath), "corrupt completed payload must be removed");
            Equal(0, store.GetHistory().Count(item => item.TransferId == upload.TransferId),
                "stale completion entry must be removed");

            await store.AppendResumableChunkAsync(upload, 0, bytes);
            var retried = await store.CompleteResumableUploadAsync(upload);
            BytesEqual(bytes, await File.ReadAllBytesAsync(store.GetFilePath(retried.Entry.Id)));
            Equal(1, store.GetHistory().Count(item => item.TransferId == upload.TransferId),
                "retry must leave exactly one completion entry");
        });
    }

    private static async Task FileHistoryRecoversFromMetadataAsync()
    {
        await WithStoreAsync(async (store, root) =>
        {
            var bytes = Payload(64 * 1024 + 7, 41);
            var upload = CreateUpload(bytes, "index-recovery.bin");
            await store.GetResumableUploadStateAsync(upload);
            await store.AppendResumableChunkAsync(upload, 0, bytes);
            var completed = await store.CompleteResumableUploadAsync(upload);
            var metadataPath = Path.Combine(root, $".entry-{completed.Entry.Id}.json");
            True(File.Exists(metadataPath), "completed file should have durable metadata sidecar");

            await File.WriteAllTextAsync(Path.Combine(root, "index.json"), "{ damaged");
            var restarted = new TransferStore(root);
            restarted.Initialize();

            var history = restarted.GetHistory().Where(item => item.Kind == "file").ToArray();
            Equal(1, history.Length, "valid file metadata should restore history after index corruption");
            Equal(completed.Entry.Id, history[0].Id, "recovered entry should refer to committed payload");
            Equal(completed.Entry.Name, history[0].Name, "recovered entry should preserve the file name");
            True(await restarted.VerifyStoredFileAsync(history[0]), "recovered payload should pass SHA-256 verification");
            BytesEqual(bytes, await File.ReadAllBytesAsync(restarted.GetFilePath(history[0].Id)));
        });
    }

    private static async Task CorruptRecoveredPayloadCannotBeResurrectedAsync()
    {
        await WithStoreAsync(async (store, root) =>
        {
            var bytes = Payload(32 * 1024 + 17, 43);
            var upload = CreateUpload(bytes, "corrupt-recovered.bin");
            await store.GetResumableUploadStateAsync(upload);
            await store.AppendResumableChunkAsync(upload, 0, bytes);
            var completed = await store.CompleteResumableUploadAsync(upload);
            var payloadPath = store.GetFilePath(completed.Entry.Id);
            var corrupted = bytes.ToArray();
            corrupted[corrupted.Length / 2] ^= 0xff;
            await File.WriteAllBytesAsync(payloadPath, corrupted);
            await File.WriteAllTextAsync(Path.Combine(root, "index.json"), "{ damaged");

            var restarted = new TransferStore(root);
            restarted.Initialize();
            var recovered = restarted.GetHistory().Single(item => item.Kind == "file");
            False(await restarted.VerifyStoredFileAsync(recovered), "same-length payload with the wrong digest must be rejected");
            False(File.Exists(payloadPath), "invalid recovered payload should be removed");
            False(File.Exists(Path.Combine(root, $".entry-{completed.Entry.Id}.json")),
                "invalid recovered history sidecar should be removed with the payload");

            var restartedAgain = new TransferStore(root);
            restartedAgain.Initialize();
            False(restartedAgain.GetHistory().Any(item => item.Id == completed.Entry.Id),
                "removed corrupt payload must not reappear from metadata on the next start");
        });
    }

    private static async Task MetadataConflictPreservesPartialAsync()
    {
        await WithStoreAsync(async (store, root) =>
        {
            var bytes = Payload(8192, 31);
            var upload = CreateUpload(bytes, "original.bin");
            await store.GetResumableUploadStateAsync(upload);
            await store.AppendResumableChunkAsync(upload, 0, bytes.AsMemory(0, 1024));

            await ThrowsAsync<InvalidDataException>(() =>
                store.GetResumableUploadStateAsync(upload with { Name = "different.bin" }));
            Equal(1024L, new FileInfo(PartPath(root, upload)).Length,
                "metadata conflict must not erase another transfer's checkpoint");
        });
    }

    private static async Task PresentationMetadataChangesPreserveResumeAsync()
    {
        await WithStoreAsync(async (store, _) =>
        {
            var bytes = Payload(12 * 1024 + 19, 43);
            var original = CreateUpload(bytes, "presentation-metadata.bin");
            await store.GetResumableUploadStateAsync(original);
            var split = 4096;
            await store.AppendResumableChunkAsync(original, 0, bytes.AsMemory(0, split));

            // Display names and casing are presentation details. A reconnect may
            // report them differently while the durable transfer identity stays fixed.
            var resumed = original with
            {
                From = "Renamed sender",
                Sha256 = original.Sha256.ToLowerInvariant(),
                ContentType = original.ContentType.ToUpperInvariant()
            };
            var state = await store.GetResumableUploadStateAsync(resumed);
            Equal((long)split, state.Offset, "presentation-only changes must keep the checkpoint");
            await store.AppendResumableChunkAsync(resumed, split, bytes.AsMemory(split));
            var completed = await store.CompleteResumableUploadAsync(resumed);

            Equal(original.From, completed.Entry.From, "history keeps the first observed sender label");
            Equal(original.TransferId, completed.Entry.TransferId, "resume must preserve the transfer ID");
            BytesEqual(bytes, await File.ReadAllBytesAsync(store.GetFilePath(completed.Entry.Id)));
        });
    }

    private static async Task HashMismatchAllowsCleanRetryAsync()
    {
        await WithStoreAsync(async (store, root) =>
        {
            var bytes = Payload(24 * 1024 + 17, 37);
            var upload = CreateUpload(bytes, "hash-retry.bin");
            var corrupted = bytes.ToArray();
            corrupted[corrupted.Length / 2] ^= 0xff;

            await store.GetResumableUploadStateAsync(upload);
            await store.AppendResumableChunkAsync(upload, 0, corrupted);
            await ThrowsAsync<InvalidDataException>(() => store.CompleteResumableUploadAsync(upload));
            False(File.Exists(PartPath(root, upload)), "hash mismatch must discard corrupt partial bytes");

            var retry = await store.GetResumableUploadStateAsync(upload);
            Equal(0L, retry.Offset, "retry must restart from a clean offset");
            await store.AppendResumableChunkAsync(upload, 0, bytes);
            var completed = await store.CompleteResumableUploadAsync(upload);
            BytesEqual(bytes, await File.ReadAllBytesAsync(store.GetFilePath(completed.Entry.Id)),
                "clean retransmission must commit the original payload");
        });
    }

    private static async Task SharedProtocolV2ConformanceVectorAsync()
    {
        var vectorPath = Path.Combine(AppContext.BaseDirectory, "transfer-protocol-v2-vectors.json");
        using var document = JsonDocument.Parse(await File.ReadAllTextAsync(vectorPath));
        var vector = document.RootElement;
        var bytes = Convert.FromBase64String(vector.GetProperty("payloadBase64").GetString()!);
        var sha256 = Convert.ToHexString(SHA256.HashData(bytes));
        Equal(vector.GetProperty("sha256").GetString(), sha256, "shared payload digest");
        var upload = new TransferStore.ResumableUpload(
            vector.GetProperty("id").GetString()!, vector.GetProperty("name").GetString()!,
            vector.GetProperty("senderId").GetString()!, vector.GetProperty("senderId").GetString()!,
            bytes.Length, vector.GetProperty("sha256").GetString()!, vector.GetProperty("contentType").GetString()!);

        var malformedDigestUpload = upload with
        {
            TransferId = vector.GetProperty("malformedDigestTransferId").GetString()!,
            Sha256 = vector.GetProperty("malformedSha256").GetString()!
        };

        await WithStoreAsync(async (store, root) =>
        {
            await ThrowsAsync<InvalidDataException>(() => store.GetResumableUploadStateAsync(malformedDigestUpload));
            False(File.Exists(ManifestPath(root, malformedDigestUpload)),
                "malformed digest must be rejected before creating a checkpoint");
            False(File.Exists(PartPath(root, malformedDigestUpload)),
                "malformed digest must not create a partial file");
            Equal(0L, (await store.GetResumableUploadStateAsync(upload)).Offset, "shared vector starts at zero");
            var renamedSender = upload with { From = vector.GetProperty("renamedSenderName").GetString()! };
            Equal(0L, (await store.GetResumableUploadStateAsync(renamedSender)).Offset,
                "sender display name changes must not invalidate a resumable transfer");
            await ThrowsAsync<InvalidDataException>(() => store.AppendResumableChunkAsync(upload,
                long.MaxValue, new byte[] { 1 }));
            var chunks = vector.GetProperty("chunks").EnumerateArray().ToArray();
            for (var index = 0; index < 2; index++)
            {
                var chunk = chunks[index];
                var offset = chunk.GetProperty("offset").GetInt32();
                var length = chunk.GetProperty("length").GetInt32();
                var nextOffset = await store.AppendResumableChunkAsync(upload, offset, bytes.AsMemory(offset, length));
                Equal(chunk.GetProperty("nextOffset").GetInt64(), nextOffset, $"shared chunk {index} acknowledgement");
            }

            var conflict = upload with { Name = vector.GetProperty("conflictingName").GetString()! };
            await ThrowsAsync<InvalidDataException>(() => store.GetResumableUploadStateAsync(conflict));
            var incompleteOffset = vector.GetProperty("incompleteCompletionOffset").GetInt64();
            Equal(chunks[1].GetProperty("nextOffset").GetInt64(), incompleteOffset,
                "shared incomplete-completion offset must follow the second chunk");
            Equal(incompleteOffset, (await store.GetResumableUploadStateAsync(upload)).Offset,
                "conflicting immutable metadata must preserve the valid checkpoint");
            await ThrowsAsync<InvalidDataException>(() => store.CompleteResumableUploadAsync(upload));
            Equal(incompleteOffset, (await store.GetResumableUploadStateAsync(upload)).Offset,
                "incomplete completion must preserve resumable bytes");

            var duplicateIndex = vector.GetProperty("duplicateChunkIndex").GetInt32();
            var duplicate = chunks[duplicateIndex];
            var duplicateOffset = duplicate.GetProperty("offset").GetInt32();
            var duplicateLength = duplicate.GetProperty("length").GetInt32();
            var replayOffset = await store.AppendResumableChunkAsync(upload, duplicateOffset,
                bytes.AsMemory(duplicateOffset, duplicateLength));
            Equal(vector.GetProperty("duplicateAckOffset").GetInt64(), replayOffset, "exact replay returns durable offset");

            var conflictingReplay = Convert.FromBase64String(vector.GetProperty("mismatchedReplayBase64").GetString()!);
            await ThrowsAsync<InvalidDataException>(() => store.AppendResumableChunkAsync(upload, duplicateOffset, conflictingReplay));
            var gap = Convert.FromBase64String(vector.GetProperty("gapChunkBase64").GetString()!);
            await ThrowsAsync<InvalidDataException>(() => store.AppendResumableChunkAsync(upload,
                vector.GetProperty("gapOffset").GetInt64(), gap));

            var last = chunks[^1];
            var lastOffset = last.GetProperty("offset").GetInt32();
            var finalOffset = await store.AppendResumableChunkAsync(upload, lastOffset, bytes.AsMemory(lastOffset));
            Equal(last.GetProperty("nextOffset").GetInt64(), finalOffset, "shared vector final offset");
            var completed = await store.CompleteResumableUploadAsync(upload);
            BytesEqual(bytes, await File.ReadAllBytesAsync(store.GetFilePath(completed.Entry.Id)), "shared vector committed bytes");

            var invalidDigestUpload = upload with
            {
                TransferId = vector.GetProperty("invalidDigestTransferId").GetString()!,
                Sha256 = vector.GetProperty("invalidSha256").GetString()!
            };
            Equal(0L, (await store.GetResumableUploadStateAsync(invalidDigestUpload)).Offset,
                "invalid-digest scenario starts cleanly");
            await store.AppendResumableChunkAsync(invalidDigestUpload, 0, bytes);
            await ThrowsAsync<InvalidDataException>(() => store.CompleteResumableUploadAsync(invalidDigestUpload));
            Equal(0L, (await store.GetResumableUploadStateAsync(invalidDigestUpload)).Offset,
                "digest mismatch must discard unverified bytes and allow retry");

            var emptyUpload = upload with
            {
                TransferId = vector.GetProperty("emptyFileTransferId").GetString()!,
                Name = "empty.bin",
                Size = 0,
                Sha256 = vector.GetProperty("emptyFileSha256").GetString()!
            };
            Equal(0L, (await store.GetResumableUploadStateAsync(emptyUpload)).Offset,
                "empty files start at offset zero");
            var emptyCompleted = await store.CompleteResumableUploadAsync(emptyUpload);
            Equal(0L, emptyCompleted.Entry.Size, "empty file completes without a chunk");
            BytesEqual([], await File.ReadAllBytesAsync(store.GetFilePath(emptyCompleted.Entry.Id)),
                "empty file payload is committed intact");
            var restarted = new TransferStore(root);
            restarted.Initialize();
            True(restarted.GetHistory().Any(entry => entry.TransferId == emptyUpload.TransferId),
                "committed empty-file history survives store restart");
            var recoveredEmpty = await restarted.GetResumableUploadStateAsync(emptyUpload);
            True(recoveredEmpty.Completed is not null,
                "committed empty-file transfer is recognized after store restart");
        });
    }

    private static async Task OversizedPartialResetAsync()
    {
        await WithStoreAsync(async (store, root) =>
        {
            var bytes = Payload(16 * 1024 + 7, 47);
            var upload = CreateUpload(bytes, "oversized.bin");
            await store.GetResumableUploadStateAsync(upload);
            await File.WriteAllBytesAsync(PartPath(root, upload), new byte[bytes.Length + 1]);

            var reset = await store.GetResumableUploadStateAsync(upload);
            Equal(0L, reset.Offset, "oversized part must not be reported as a valid resume offset");
            False(File.Exists(PartPath(root, upload)), "oversized partial data should be discarded");

            await store.AppendResumableChunkAsync(upload, 0, bytes);
            var completed = await store.CompleteResumableUploadAsync(upload);
            BytesEqual(bytes, await File.ReadAllBytesAsync(store.GetFilePath(completed.Entry.Id)));
        });
    }

    private static async Task OrphanPruningIsSafeAsync()
    {
        await WithStoreAsync(async (store, root) =>
        {
            var bytes = Payload(4096, 41);
            var active = CreateUpload(bytes, "active.bin");
            var stalePart = Path.Combine(root, $".resume-{Guid.NewGuid():N}.part");
            var freshPart = Path.Combine(root, $".resume-{Guid.NewGuid():N}.part");
            var activePart = PartPath(root, active);
            await File.WriteAllBytesAsync(stalePart, bytes);
            await File.WriteAllBytesAsync(freshPart, bytes);
            await File.WriteAllBytesAsync(activePart, bytes);
            await File.WriteAllTextAsync(ManifestPath(root, active),
                JsonSerializer.Serialize(active, new JsonSerializerOptions(JsonSerializerDefaults.Web)));
            File.SetLastWriteTimeUtc(stalePart, DateTime.UtcNow.AddDays(-2));
            File.SetLastWriteTimeUtc(freshPart, DateTime.UtcNow.AddHours(-2));

            store.Initialize();
            False(File.Exists(stalePart), "old orphan should be removed");
            True(File.Exists(freshPart), "recent orphan should survive the grace period");
            True(File.Exists(activePart), "part with a valid manifest should survive startup");
        });
    }

    private static async Task RuntimeResumeMaintenanceAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-runtime-prune-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        try
        {
            var now = DateTime.UtcNow;
            var store = new TransferStore(root, () => now, TimeSpan.FromHours(1));
            store.Initialize();
            var bytes = Payload(64, 23);
            var expired = CreateUpload(bytes, "expired.bin");
            var recent = CreateUpload(bytes, "recent.bin");
            await store.GetResumableUploadStateAsync(expired);
            await store.AppendResumableChunkAsync(expired, 0, bytes.AsMemory(0, 8));
            await store.GetResumableUploadStateAsync(recent);
            await store.AppendResumableChunkAsync(recent, 0, bytes.AsMemory(0, 8));
            File.SetLastWriteTimeUtc(ManifestPath(root, expired), now.AddDays(-8));

            now = now.AddMinutes(30);
            var trigger = CreateUpload(bytes, "trigger.bin");
            await store.GetResumableUploadStateAsync(trigger);
            True(File.Exists(ManifestPath(root, expired)), "runtime sweep must respect its maintenance interval");

            now = now.AddHours(2);
            var secondTrigger = CreateUpload(bytes, "second-trigger.bin");
            await store.GetResumableUploadStateAsync(secondTrigger);

            False(File.Exists(ManifestPath(root, expired)), "runtime sweep must remove an expired manifest");
            False(File.Exists(PartPath(root, expired)), "runtime sweep must remove expired partial bytes");
            True(File.Exists(ManifestPath(root, recent)), "runtime sweep must preserve a recent manifest");
            True(File.Exists(PartPath(root, recent)), "runtime sweep must preserve recent partial bytes");
            True(File.Exists(ManifestPath(root, trigger)), "runtime sweep must retain the first triggering transfer");
            True(File.Exists(ManifestPath(root, secondTrigger)), "runtime sweep must retain the transfer that triggered cleanup");
        }
        finally { try { Directory.Delete(root, recursive: true); } catch { } }
    }

    private static async Task ConcurrentUploadsRemainIsolatedAsync()
    {
        await WithStoreAsync(async (store, _) =>
        {
            var payloads = Enumerable.Range(0, 8)
                .Select(index => Payload(256 * 1024 + index * 19, index + 7)).ToArray();
            var completed = await Task.WhenAll(payloads.Select(async (bytes, index) =>
            {
                var upload = CreateUpload(bytes, $"parallel-{index}.bin");
                Equal(0L, (await store.GetResumableUploadStateAsync(upload)).Offset, "initial offset");
                for (var offset = 0; offset < bytes.Length;)
                {
                    var count = Math.Min(16 * 1024, bytes.Length - offset);
                    await store.AppendResumableChunkAsync(upload, offset, bytes.AsMemory(offset, count));
                    offset += count;
                }
                var result = await store.CompleteResumableUploadAsync(upload);
                return (index, path: store.GetFilePath(result.Entry.Id));
            }));

            foreach (var (index, path) in completed)
                BytesEqual(payloads[index], await File.ReadAllBytesAsync(path), $"parallel payload {index}");
        });
    }

    private static async Task OutgoingUploadConcurrencyIsBoundedAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-upload-concurrency-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var active = 0;
        var maximumActive = 0;
        using var client = new HttpClient(new RouteSwitchHandler(async (request, cancellationToken) =>
        {
            var nowActive = Interlocked.Increment(ref active);
            UpdateMaximum(ref maximumActive, nowActive);
            try
            {
                // Keep status requests overlapping long enough to observe the
                // limiter without depending on transfer-lock stripe distribution.
                await Task.Delay(80, cancellationToken);
                var size = request.RequestUri!.Query.TrimStart('?').Split('&')
                    .Single(part => part.StartsWith("size=", StringComparison.Ordinal))[5..];
                return ProtocolJson(new { offset = long.Parse(size), completed = true });
            }
            finally { Interlocked.Decrement(ref active); }
        }))
        { Timeout = Timeout.InfiniteTimeSpan };

        try
        {
            var paths = Enumerable.Range(0, 12).Select(index => Path.Combine(root, $"parallel-{index}.bin")).ToArray();
            foreach (var (path, index) in paths.Select((path, index) => (path, index)))
                await File.WriteAllBytesAsync(path, Payload(32 * 1024 + index, index + 19));

            await Task.WhenAll(paths.Select(path => ReliableTransfer.UploadFileAsync(client, path,
                () => "http://upload-concurrency.invalid/api/upload", "upload-concurrency-verification",
                cancellationToken: CancellationToken.None, journal: new MemoryTransferJournal())));

            Equal(3, maximumActive, "no more than three outgoing transfers should hold active network requests at once");
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task DownloadConcurrencyIsBoundedAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-download-concurrency-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var active = 0;
        var maximumActive = 0;
        var payload = Payload(128 * 1024 + 29, 97);
        var hash = Convert.ToHexString(SHA256.HashData(payload));
        using var client = new HttpClient(new RouteSwitchHandler((_, _) =>
        {
            UpdateMaximum(ref maximumActive, Interlocked.Increment(ref active));
            var content = new StreamContent(new TrackingReadStream(payload, () => Interlocked.Decrement(ref active)));
            content.Headers.ContentLength = payload.Length;
            var response = new HttpResponseMessage(HttpStatusCode.OK) { Content = content };
            response.Headers.TryAddWithoutValidation("X-Nearlink-SHA256", hash);
            return Task.FromResult(response);
        })) { Timeout = Timeout.InfiniteTimeSpan };

        try
        {
            var destinations = Enumerable.Range(0, 12)
                .Select(index => Path.Combine(root, $"parallel-download-{index}.bin")).ToArray();
            await Task.WhenAll(destinations.Select((destination, index) => ReliableTransfer.DownloadFileAsync(client,
                $"http://download-concurrency-{index}.invalid/file", destination)));

            Equal(3, maximumActive, "download work should be bounded across independent destinations");
            foreach (var destination in destinations)
                BytesEqual(payload, await File.ReadAllBytesAsync(destination), $"parallel download payload {Path.GetFileName(destination)}");
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static void UpdateMaximum(ref int maximum, int value)
    {
        while (true)
        {
            var current = Volatile.Read(ref maximum);
            if (value <= current || Interlocked.CompareExchange(ref maximum, value, current) == current) return;
        }
    }

    private static async Task ConcurrentDuplicateChunksAreIdempotentAsync()
    {
        await WithStoreAsync(async (store, _) =>
        {
            var bytes = Payload(256 * 1024 + 31, 53);
            var upload = CreateUpload(bytes, "concurrent-duplicate.bin");
            var split = 128 * 1024;
            var firstChunk = bytes.AsMemory(0, split).ToArray();
            const int workerCount = 8;
            using var ready = new CountdownEvent(workerCount);
            var start = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);

            Equal(0L, (await store.GetResumableUploadStateAsync(upload)).Offset, "initial offset");
            var acknowledgements = Enumerable.Range(0, workerCount).Select(_ => Task.Run(async () =>
            {
                ready.Signal();
                await start.Task;
                return await store.AppendResumableChunkAsync(upload, 0, firstChunk);
            })).ToArray();
            True(ready.Wait(TimeSpan.FromSeconds(5)), "all duplicate sends should reach the barrier");
            start.SetResult();
            var offsets = await Task.WhenAll(acknowledgements);
            foreach (var offset in offsets)
                Equal((long)split, offset, "duplicate requests must report the durable next offset");

            Equal((long)bytes.Length, await store.AppendResumableChunkAsync(upload, split, bytes.AsMemory(split)),
                "tail chunk should append after concurrent duplicate acknowledgements");
            var completed = await store.CompleteResumableUploadAsync(upload);
            BytesEqual(bytes, await File.ReadAllBytesAsync(store.GetFilePath(completed.Entry.Id)));
        });
    }

    private static async Task DownloadResumesAfterRouteChangeAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-download-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var bytes = Payload(512 * 1024 + 37, 53);
        var hash = Convert.ToHexString(SHA256.HashData(bytes));
        var requests = new List<(string Host, string? Range)>();
        var currentUrl = "http://old-route.invalid/file";
        var routeToken = new CancellationTokenSource();
        var prefixLength = 64 * 1024;

        using var handler = new RouteSwitchHandler((request, _) =>
        {
            var range = request.Headers.Range?.Ranges.FirstOrDefault();
            requests.Add((request.RequestUri!.Host, range?.From is long from ? $"bytes={from}-" : null));
            if (requests.Count == 1)
            {
                var response = new HttpResponseMessage(HttpStatusCode.OK)
                {
                    Content = new StreamContent(new SwitchAfterPrefixStream(bytes, prefixLength, () =>
                    {
                        Volatile.Write(ref currentUrl, "http://new-route.invalid/file");
                        var previous = Interlocked.Exchange(ref routeToken, new CancellationTokenSource());
                        previous.Cancel();
                        previous.Dispose();
                    }))
                };
                response.Content.Headers.ContentLength = bytes.Length;
                response.Headers.TryAddWithoutValidation("X-Nearlink-SHA256", hash);
                return Task.FromResult(response);
            }

            if (range?.From is not long offset || offset <= 0 || offset >= bytes.Length)
                throw new InvalidOperationException("retry should request the persisted partial offset");
            var content = new ByteArrayContent(bytes, (int)offset, bytes.Length - (int)offset);
            content.Headers.ContentRange = new ContentRangeHeaderValue(offset, bytes.Length - 1, bytes.Length);
            var resumed = new HttpResponseMessage(HttpStatusCode.PartialContent) { Content = content };
            resumed.Headers.TryAddWithoutValidation("X-Nearlink-SHA256", hash);
            return Task.FromResult(resumed);
        });
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        var destination = Path.Combine(root, "route-resume.bin");
        try
        {
            await ReliableTransfer.DownloadFileAsync(client, () => Volatile.Read(ref currentUrl),
                "windows-route-switch-verification", "http://old-route.invalid/file", destination,
                cancellationToken: CancellationToken.None, routeChangeTokenProvider: () => Volatile.Read(ref routeToken).Token);

            Equal(2, requests.Count, "one old-route request and one resumed request expected");
            Equal("old-route.invalid", requests[0].Host, "first route");
            Equal("new-route.invalid", requests[1].Host, "retry should use refreshed route");
            Equal($"bytes={prefixLength}-", requests[1].Range, "retry should resume at saved bytes");
            BytesEqual(bytes, await File.ReadAllBytesAsync(destination));
        }
        finally
        {
            routeToken.Cancel();
            routeToken.Dispose();
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task DownloadRetriesAcrossRepeatedRouteChangesAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-download-repeated-routes-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var bytes = Payload(96 * 1024 + 11, 71);
        var hash = Convert.ToHexString(SHA256.HashData(bytes));
        var requests = 0;
        var routeToken = new CancellationTokenSource();
        using var handler = new RouteSwitchHandler((_, _) =>
        {
            var attempt = Interlocked.Increment(ref requests);
            if (attempt <= 9)
            {
                // A completed transient response is followed by a new LAN route
                // during the retry wait, as happens when Wi-Fi roaming finishes.
                var previous = Interlocked.Exchange(ref routeToken, new CancellationTokenSource());
                previous.Dispose();
                return Task.FromResult(new HttpResponseMessage(HttpStatusCode.ServiceUnavailable));
            }

            var response = new HttpResponseMessage(HttpStatusCode.OK) { Content = new ByteArrayContent(bytes) };
            response.Headers.TryAddWithoutValidation("X-Nearlink-SHA256", hash);
            return Task.FromResult(response);
        });
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        var destination = Path.Combine(root, "download-after-repeated-routes.bin");
        try
        {
            await ReliableTransfer.DownloadFileAsync(client, () => "http://route-generation.invalid/file",
                "windows-repeated-route-retry-verification", "http://route-generation.invalid/file", destination,
                cancellationToken: CancellationToken.None, routeChangeTokenProvider: () => Volatile.Read(ref routeToken).Token);

            Equal(10, requests, "download should continue past eight total attempts when each route is replaced");
            BytesEqual(bytes, await File.ReadAllBytesAsync(destination));
        }
        finally
        {
            routeToken.Dispose();
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task DownloadResumesAcrossOperationsAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-download-relaunch-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var bytes = Payload(384 * 1024 + 29, 61);
        var hash = Convert.ToHexString(SHA256.HashData(bytes));
        var identity = "windows-download-relaunch-verification";
        var destination = Path.Combine(root, "relaunch-resume.bin");
        var partialKey = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(identity)))[..16].ToLowerInvariant();
        var partialPath = Path.Combine(root, $".{Path.GetFileName(destination)}.nearlink-{partialKey}.part");
        var cancellation = new CancellationTokenSource();
        var requests = new List<string?>();
        var prefixLength = 32 * 1024;

        using var handler = new RouteSwitchHandler((request, _) =>
        {
            var range = request.Headers.Range?.Ranges.FirstOrDefault();
            requests.Add(range?.From is long from ? $"bytes={from}-" : null);
            if (requests.Count == 1)
            {
                var response = new HttpResponseMessage(HttpStatusCode.OK)
                {
                    Content = new StreamContent(new SwitchAfterPrefixStream(bytes, prefixLength,
                        () => cancellation.Cancel()))
                };
                response.Content.Headers.ContentLength = bytes.Length;
                response.Headers.TryAddWithoutValidation("X-Nearlink-SHA256", hash);
                return Task.FromResult(response);
            }

            if (range?.From is not long offset || offset <= 0 || offset >= bytes.Length)
                throw new InvalidOperationException("new operation should request the persisted partial offset");
            var content = new ByteArrayContent(bytes, (int)offset, bytes.Length - (int)offset);
            content.Headers.ContentRange = new ContentRangeHeaderValue(offset, bytes.Length - 1, bytes.Length);
            var resumed = new HttpResponseMessage(HttpStatusCode.PartialContent) { Content = content };
            resumed.Headers.TryAddWithoutValidation("X-Nearlink-SHA256", hash);
            return Task.FromResult(resumed);
        });
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };

        try
        {
            await ThrowsAsync<OperationCanceledException>(() => ReliableTransfer.DownloadFileAsync(client,
                () => "http://relaunch-route.invalid/file", identity,
                "http://relaunch-route.invalid/file", destination, cancellationToken: cancellation.Token));
            True(File.Exists(partialPath), "caller cancellation should preserve a resumable partial file");
            Equal((long)prefixLength, new FileInfo(partialPath).Length, "durable prefix after interrupted operation");

            await ReliableTransfer.DownloadFileAsync(client, () => "http://relaunch-route.invalid/file", identity,
                "http://relaunch-route.invalid/file", destination, cancellationToken: CancellationToken.None);

            Equal(2, requests.Count, "new operation should complete with one resumed request");
            Equal($"bytes={prefixLength}-", requests[1], "new operation should resume at the persisted offset");
            BytesEqual(bytes, await File.ReadAllBytesAsync(destination));
            False(File.Exists(partialPath), "completed download should remove the checkpoint");
        }
        finally
        {
            cancellation.Dispose();
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task DownloadRestartsAfterRemoteVersionChangeAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-download-version-switch-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var oldBytes = Payload(96 * 1024 + 17, 37);
        var newBytes = Payload(oldBytes.Length, 83);
        var newHash = Convert.ToHexString(SHA256.HashData(newBytes));
        var identity = "windows-download-version-switch-verification";
        var key = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(identity)))[..16].ToLowerInvariant();
        var destination = Path.Combine(root, "current-version.bin");
        var partialPath = Path.Combine(root, $".{Path.GetFileName(destination)}.nearlink-{key}.part");
        const int offset = 8192;
        await File.WriteAllBytesAsync(partialPath, oldBytes.AsMemory(0, offset).ToArray());
        var ranges = new List<string?>();
        using var handler = new RouteSwitchHandler((request, _) =>
        {
            ranges.Add(request.Headers.Range?.ToString());
            if (ranges.Count == 1)
            {
                var content = new ByteArrayContent(newBytes, offset, newBytes.Length - offset);
                content.Headers.ContentRange = new ContentRangeHeaderValue(offset, newBytes.Length - 1, newBytes.Length);
                var response = new HttpResponseMessage(HttpStatusCode.PartialContent) { Content = content };
                response.Headers.TryAddWithoutValidation("X-Nearlink-SHA256", newHash);
                return Task.FromResult(response);
            }

            var full = new HttpResponseMessage(HttpStatusCode.OK) { Content = new ByteArrayContent(newBytes) };
            full.Headers.TryAddWithoutValidation("X-Nearlink-SHA256", newHash);
            return Task.FromResult(full);
        });
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        try
        {
            await ReliableTransfer.DownloadFileAsync(client, () => "http://version-switch.invalid/file", identity,
                "http://version-switch.invalid/file", destination, cancellationToken: CancellationToken.None);

            Equal(2, ranges.Count, "a resumed version mismatch should cause one clean full request");
            Equal($"bytes={offset}-", ranges[0], "first request resumes the saved prefix");
            Equal<string?>(null, ranges[1], "retry must start from byte zero");
            BytesEqual(newBytes, await File.ReadAllBytesAsync(destination));
            False(File.Exists(partialPath), "successful full retry should remove the stale checkpoint");
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task DownloadRestartsWhenServerIgnoresRangeAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-download-ignore-range-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var bytes = Payload(128 * 1024 + 37, 97);
        var staleBytes = Payload(8192, 13);
        var hash = Convert.ToHexString(SHA256.HashData(bytes));
        var identity = "windows-download-ignored-range-verification";
        var destination = Path.Combine(root, "ignored-range.bin");
        var resumeKey = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(identity)))[..16].ToLowerInvariant();
        var partialPath = Path.Combine(root, $".{Path.GetFileName(destination)}.nearlink-{resumeKey}.part");
        await File.WriteAllBytesAsync(partialPath, staleBytes);
        string? requestedRange = null;

        using var handler = new RouteSwitchHandler((request, _) =>
        {
            requestedRange = request.Headers.Range?.ToString();
            // Older or generic HTTP servers may ignore Range and return the
            // complete object with 200. The client must truncate the stale
            // checkpoint instead of appending the full body to it.
            var response = new HttpResponseMessage(HttpStatusCode.OK)
            {
                Content = new ByteArrayContent(bytes)
            };
            response.Headers.TryAddWithoutValidation("X-Nearlink-SHA256", hash);
            return Task.FromResult(response);
        });
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        try
        {
            await ReliableTransfer.DownloadFileAsync(client, () => "http://legacy-range.invalid/file", identity,
                "http://legacy-range.invalid/file", destination, cancellationToken: CancellationToken.None);

            Equal("bytes=8192-", requestedRange, "client should request continuation from the persisted prefix");
            BytesEqual(bytes, await File.ReadAllBytesAsync(destination),
                "a full 200 response must replace the partial file without stale prefix bytes");
            False(File.Exists(partialPath), "successful full response should remove the checkpoint");
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task RejectsIncompleteDownloadRangeAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-download-range-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var bytes = Payload(32 * 1024 + 5, 43);
        var partialBytes = bytes.AsSpan(0, 1024).ToArray();
        var partialHash = Convert.ToHexString(SHA256.HashData(partialBytes));
        var destination = Path.Combine(root, "must-not-save-range.bin");
        var identity = "incomplete-range-download-verification";
        var resumeKey = Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(identity)))[..16].ToLowerInvariant();
        var partialPath = Path.Combine(root, $".{Path.GetFileName(destination)}.nearlink-{resumeKey}.part");

        using var handler = new RouteSwitchHandler((_, _) =>
        {
            var content = new ByteArrayContent(partialBytes);
            content.Headers.ContentRange = new ContentRangeHeaderValue(0, partialBytes.Length - 1, bytes.Length);
            var response = new HttpResponseMessage(HttpStatusCode.PartialContent) { Content = content };
            response.Headers.TryAddWithoutValidation("X-Nearlink-SHA256", partialHash);
            return Task.FromResult(response);
        });
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        try
        {
            await ThrowsAsync<InvalidDataException>(() => ReliableTransfer.DownloadFileAsync(client,
                () => "http://incomplete-range.invalid/file", identity,
                "http://incomplete-range.invalid/file", destination, cancellationToken: CancellationToken.None));
            False(File.Exists(destination), "a truncated range must never be committed as the full file");
            False(File.Exists(partialPath), "invalid range data must be discarded");
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task UploadResumesAfterRouteChangeAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-upload-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var sourceBytes = Payload(128 * 1024 + 73, 59);
        var sourcePath = Path.Combine(root, "send.bin");
        await File.WriteAllBytesAsync(sourcePath, sourceBytes);
        var currentUrl = "http://old-upload-route.invalid/api/upload?code=verification";
        var routeToken = new CancellationTokenSource();
        byte[]? acceptedBytes = null;
        var completed = false;
        var requests = new List<(HttpMethod Method, string Host, string Path)>();
        using var handler = new RouteSwitchHandler(async (request, cancellationToken) =>
        {
            requests.Add((request.Method, request.RequestUri!.Host, request.RequestUri.AbsolutePath));
            var path = request.RequestUri.AbsolutePath;
            if (request.Method == HttpMethod.Get && path.EndsWith("/status", StringComparison.Ordinal))
                return ProtocolJson(new { offset = acceptedBytes?.Length ?? 0, completed });

            if (request.Method == HttpMethod.Put && path.EndsWith("/chunk", StringComparison.Ordinal))
            {
                acceptedBytes = await request.Content!.ReadAsByteArrayAsync(CancellationToken.None);
                // Model the receiver durably accepting this chunk before the
                // acknowledgement is lost with the old route.
                Volatile.Write(ref currentUrl, "http://new-upload-route.invalid/api/upload?code=verification");
                var previous = Interlocked.Exchange(ref routeToken, new CancellationTokenSource());
                previous.Cancel();
                previous.Dispose();
                return ProtocolJson(new { offset = acceptedBytes.Length });
            }

            if (request.Method == HttpMethod.Post && path.EndsWith("/complete", StringComparison.Ordinal))
            {
                completed = true;
                return ProtocolJson(new { ok = true });
            }
            throw new InvalidOperationException($"unexpected upload request {request.Method} {path}");
        });
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        var journal = new MemoryTransferJournal();
        try
        {
            await ReliableTransfer.UploadFileAsync(client, sourcePath, () => Volatile.Read(ref currentUrl),
                "verification-peer", cancellationToken: CancellationToken.None,
                routeChangeTokenProvider: () => Volatile.Read(ref routeToken).Token, journal: journal);

            True(completed, "the receiver should commit the retried upload");
            BytesEqual(sourceBytes, acceptedBytes ?? [], "receiver bytes after upload retry");
            True(requests.Any(request => request.Host == "old-upload-route.invalid" &&
                                        request.Method == HttpMethod.Put), "first chunk should use original route");
            True(requests.Any(request => request.Host == "new-upload-route.invalid" &&
                                        request.Method == HttpMethod.Get && request.Path.EndsWith("/status", StringComparison.Ordinal)),
                "retry should query durable offset on refreshed route");
            True(requests.Any(request => request.Host == "new-upload-route.invalid" &&
                                        request.Method == HttpMethod.Post && request.Path.EndsWith("/complete", StringComparison.Ordinal)),
                "commit should use refreshed route");
            True(journal.Removed, "completed transfer ID should leave the outgoing journal");
        }
        finally
        {
            routeToken.Cancel();
            routeToken.Dispose();
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task UploadReconcilesFinalLostChunkAcknowledgementAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-upload-final-chunk-ack-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var sourceBytes = Payload(96 * 1024 + 19, 67);
        var sourcePath = Path.Combine(root, "final-chunk-ack.bin");
        await File.WriteAllBytesAsync(sourcePath, sourceBytes);
        byte[]? acceptedBytes = null;
        var chunkAttempts = 0;
        var statusRequests = 0;
        var completed = false;
        using var handler = new RouteSwitchHandler(async (request, cancellationToken) =>
        {
            var path = request.RequestUri!.AbsolutePath;
            if (request.Method == HttpMethod.Get && path.EndsWith("/status", StringComparison.Ordinal))
            {
                statusRequests++;
                return ProtocolJson(new { offset = acceptedBytes?.Length ?? 0, completed });
            }
            if (request.Method == HttpMethod.Put && path.EndsWith("/chunk", StringComparison.Ordinal))
            {
                chunkAttempts++;
                var bytes = await request.Content!.ReadAsByteArrayAsync(cancellationToken);
                if (chunkAttempts == 8)
                {
                    acceptedBytes = bytes; // Persist the eighth attempt, then lose its acknowledgement.
                    throw new IOException("simulated lost acknowledgement on the final retry");
                }
                throw new IOException("simulated connection loss before durable acceptance");
            }
            if (request.Method == HttpMethod.Post && path.EndsWith("/complete", StringComparison.Ordinal))
            {
                completed = true;
                return ProtocolJson(new { ok = true });
            }
            throw new InvalidOperationException($"unexpected upload request {request.Method} {path}");
        });
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        var journal = new MemoryTransferJournal();
        try
        {
            await ReliableTransfer.UploadFileAsync(client, sourcePath, () => "http://final-chunk-ack.invalid/api/upload",
                "verification-peer", cancellationToken: CancellationToken.None, journal: journal);

            Equal(8, chunkAttempts, "the sender should exhaust the eight chunk attempts before reconciling");
            Equal(9, statusRequests, "the initial status and all eight ambiguous attempts must be reconciled");
            BytesEqual(sourceBytes, acceptedBytes ?? [], "the final durable chunk must be accepted without replay");
            True(completed, "the receiver should commit after the final status confirms the lost acknowledgement");
            True(journal.Removed, "the sender journal should be cleared after the reconciled upload commits");
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task UploadRetriesAcrossRepeatedRouteChangesAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-upload-repeated-routes-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var sourceBytes = Payload(96 * 1024 + 31, 83);
        var sourcePath = Path.Combine(root, "upload-after-route-roams.bin");
        await File.WriteAllBytesAsync(sourcePath, sourceBytes);
        var currentUrl = "http://upload-route-0.invalid/api/upload?code=verification";
        var routeToken = new CancellationTokenSource();
        var routeTokens = new List<CancellationTokenSource> { routeToken };
        var requests = new List<(HttpMethod Method, string Host, string Path)>();
        var chunkAttempts = 0;
        var offset = 0;
        byte[]? receivedBytes = null;
        var completed = false;

        using var handler = new RouteSwitchHandler(async (request, cancellationToken) =>
        {
            requests.Add((request.Method, request.RequestUri!.Host, request.RequestUri.AbsolutePath));
            var path = request.RequestUri.AbsolutePath;
            if (request.Method == HttpMethod.Get && path.EndsWith("/status", StringComparison.Ordinal))
                return ProtocolJson(new { offset, completed });

            if (request.Method == HttpMethod.Put && path.EndsWith("/chunk", StringComparison.Ordinal))
            {
                chunkAttempts++;
                if (chunkAttempts <= 9)
                {
                    Volatile.Write(ref currentUrl,
                        $"http://upload-route-{chunkAttempts}.invalid/api/upload?code=verification");
                    var nextToken = new CancellationTokenSource();
                    routeTokens.Add(nextToken);
                    var previous = Interlocked.Exchange(ref routeToken, nextToken);
                    previous.Cancel();
                    return new HttpResponseMessage(HttpStatusCode.ServiceUnavailable);
                }

                receivedBytes = await request.Content!.ReadAsByteArrayAsync(CancellationToken.None);
                offset += receivedBytes.Length;
                return ProtocolJson(new { offset });
            }

            if (request.Method == HttpMethod.Post && path.EndsWith("/complete", StringComparison.Ordinal))
            {
                completed = true;
                return ProtocolJson(new { ok = true });
            }
            throw new InvalidOperationException($"unexpected upload request {request.Method} {path}");
        });
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        var journal = new MemoryTransferJournal();
        try
        {
            await ReliableTransfer.UploadFileAsync(client, sourcePath, () => Volatile.Read(ref currentUrl),
                "repeated-route-verification-peer", cancellationToken: CancellationToken.None,
                routeChangeTokenProvider: () => Volatile.Read(ref routeToken).Token, journal: journal);

            Equal(10, chunkAttempts, "chunk retries should continue after more than eight route changes");
            True(completed, "upload should commit after reaching a stable route");
            BytesEqual(sourceBytes, receivedBytes ?? [], "source bytes after repeated route handoffs");
            True(requests.Any(request => request.Method == HttpMethod.Get && request.Path.EndsWith("/status", StringComparison.Ordinal)),
                "sender should reconcile the durable offset after failed chunk attempts");
            True(journal.Removed, "completed transfer should leave no outgoing journal entry");
        }
        finally
        {
            foreach (var token in routeTokens)
            {
                token.Cancel();
                token.Dispose();
            }
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task UploadRetriesChunkWhenStatusIsUnavailableAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-upload-status-outage-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var sourceBytes = Payload(72 * 1024 + 13, 47);
        var sourcePath = Path.Combine(root, "status-outage.bin");
        await File.WriteAllBytesAsync(sourcePath, sourceBytes);
        var receivedBytes = sourceBytes.ToArray();
        var offset = 0;
        var statusRequests = 0;
        var chunkRequests = 0;
        var committed = false;

        using var handler = new RouteSwitchHandler(async (request, cancellationToken) =>
        {
            var path = request.RequestUri!.AbsolutePath;
            if (request.Method == HttpMethod.Get && path.EndsWith("/status", StringComparison.Ordinal))
            {
                if (Interlocked.Increment(ref statusRequests) == 1)
                    return ProtocolJson(new { offset = 0, completed = false });
                var unavailable = new HttpResponseMessage(HttpStatusCode.ServiceUnavailable);
                unavailable.Headers.RetryAfter = new RetryConditionHeaderValue(TimeSpan.FromMilliseconds(1));
                return unavailable;
            }
            if (request.Method == HttpMethod.Put && path.EndsWith("/chunk", StringComparison.Ordinal))
            {
                Interlocked.Increment(ref chunkRequests);
                var chunkOffset = long.Parse(System.Web.HttpUtility.ParseQueryString(request.RequestUri.Query)["offset"]!);
                var bytes = await request.Content!.ReadAsByteArrayAsync(cancellationToken);
                if (chunkOffset == offset)
                {
                    bytes.CopyTo(receivedBytes, offset);
                    offset += bytes.Length;
                }
                else if (chunkOffset + bytes.Length > offset ||
                         !receivedBytes.AsSpan((int)chunkOffset, bytes.Length).SequenceEqual(bytes))
                {
                    throw new InvalidOperationException("replayed chunk must match the already durable bytes");
                }
                if (chunkRequests == 1) throw new IOException("simulated lost chunk acknowledgement");
                return ProtocolJson(new { offset });
            }
            if (request.Method == HttpMethod.Post && path.EndsWith("/complete", StringComparison.Ordinal))
            {
                committed = true;
                return ProtocolJson(new { ok = true });
            }
            throw new InvalidOperationException($"unexpected upload request {request.Method} {path}");
        });
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        var journal = new MemoryTransferJournal();
        try
        {
            await ReliableTransfer.UploadFileAsync(client, sourcePath,
                () => "http://status-outage-route.invalid/api/upload", "status-outage-peer",
                cancellationToken: CancellationToken.None, journal: journal);

            True(statusRequests >= 9, "status reconciliation should exhaust its own retry window before chunk replay");
            Equal(2, chunkRequests, "sender should safely replay the same chunk after status becomes unavailable");
            True(committed, "transfer should commit after the duplicate chunk is acknowledged");
            BytesEqual(sourceBytes, receivedBytes, "idempotent chunk retry must preserve the exact payload");
            True(journal.Removed, "sender journal should clear only after commit acknowledgement");
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task UploadRetriesLostCompletionAcknowledgementAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-upload-commit-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var sourceBytes = Payload(48 * 1024 + 17, 61);
        var sourcePath = Path.Combine(root, "commit-ack.bin");
        await File.WriteAllBytesAsync(sourcePath, sourceBytes);
        var acceptedBytes = new byte[sourceBytes.Length];
        var offset = 0;
        var committed = false;
        var commitRequests = 0;
        using var handler = new RouteSwitchHandler(async (request, cancellationToken) =>
        {
            var path = request.RequestUri!.AbsolutePath;
            if (request.Method == HttpMethod.Get && path.EndsWith("/status", StringComparison.Ordinal))
                return ProtocolJson(new { offset = committed ? acceptedBytes.Length : offset, completed = committed });
            if (request.Method == HttpMethod.Put && path.EndsWith("/chunk", StringComparison.Ordinal))
            {
                var bytes = await request.Content!.ReadAsByteArrayAsync(cancellationToken);
                bytes.CopyTo(acceptedBytes, offset);
                offset += bytes.Length;
                return ProtocolJson(new { offset });
            }
            if (request.Method == HttpMethod.Post && path.EndsWith("/complete", StringComparison.Ordinal))
            {
                commitRequests++;
                committed = true; // The receiver durably commits before its response is lost.
                if (commitRequests == 1) throw new IOException("simulated lost completion acknowledgement");
                return ProtocolJson(new { ok = true });
            }
            throw new InvalidOperationException($"unexpected upload request {request.Method} {path}");
        });
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        var journal = new MemoryTransferJournal();
        try
        {
            await ReliableTransfer.UploadFileAsync(client, sourcePath, () => "http://commit-route.invalid/api/upload",
                "verification-peer", cancellationToken: CancellationToken.None, journal: journal);

            True(committed, "the receiver should have committed the file");
            Equal(2, commitRequests, "the lost completion acknowledgement should cause one idempotent retry");
            BytesEqual(sourceBytes, acceptedBytes, "committed bytes after completion retry");
            True(journal.Removed, "the transfer journal should be cleared only after confirmation");
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task UploadCommitSurvivesRepeatedRouteChangesAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-upload-commit-routes-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var sourceBytes = Payload(64 * 1024 + 19, 89);
        var sourcePath = Path.Combine(root, "commit-after-route-roams.bin");
        await File.WriteAllBytesAsync(sourcePath, sourceBytes);
        var currentUrl = "http://commit-route-0.invalid/api/upload?code=verification";
        var routeToken = new CancellationTokenSource();
        var routeTokens = new List<CancellationTokenSource> { routeToken };
        var commitTransferIds = new List<string>();
        var acceptedBytes = new byte[sourceBytes.Length];
        var offset = 0;
        var commitRequests = 0;
        var committed = false;

        using var handler = new RouteSwitchHandler(async (request, cancellationToken) =>
        {
            var path = request.RequestUri!.AbsolutePath;
            if (request.Method == HttpMethod.Get && path.EndsWith("/status", StringComparison.Ordinal))
                return ProtocolJson(new { offset = committed ? acceptedBytes.Length : offset, completed = committed });
            if (request.Method == HttpMethod.Put && path.EndsWith("/chunk", StringComparison.Ordinal))
            {
                var bytes = await request.Content!.ReadAsByteArrayAsync(cancellationToken);
                bytes.CopyTo(acceptedBytes, offset);
                offset += bytes.Length;
                return ProtocolJson(new { offset });
            }
            if (request.Method == HttpMethod.Post && path.EndsWith("/complete", StringComparison.Ordinal))
            {
                commitRequests++;
                commitTransferIds.Add(path.Split('/', StringSplitOptions.RemoveEmptyEntries)[^2]);
                committed = true;
                if (commitRequests <= 9)
                {
                    Volatile.Write(ref currentUrl,
                        $"http://commit-route-{commitRequests}.invalid/api/upload?code=verification");
                    var nextToken = new CancellationTokenSource();
                    routeTokens.Add(nextToken);
                    var previous = Interlocked.Exchange(ref routeToken, nextToken);
                    previous.Cancel();
                    return new HttpResponseMessage(HttpStatusCode.ServiceUnavailable);
                }
                return ProtocolJson(new { ok = true });
            }
            throw new InvalidOperationException($"unexpected upload request {request.Method} {path}");
        });
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        var journal = new MemoryTransferJournal();
        try
        {
            await ReliableTransfer.UploadFileAsync(client, sourcePath, () => Volatile.Read(ref currentUrl),
                "commit-route-verification-peer", cancellationToken: CancellationToken.None,
                routeChangeTokenProvider: () => Volatile.Read(ref routeToken).Token, journal: journal);

            Equal(10, commitRequests, "commit should retry across more than eight route generations");
            Equal(1, commitTransferIds.Distinct(StringComparer.Ordinal).Count(),
                "all commit retries must keep the same transfer ID");
            True(committed, "receiver should remain committed after the lost acknowledgements");
            BytesEqual(sourceBytes, acceptedBytes, "committed receiver data should remain intact");
            True(journal.Removed, "the sender should clear its journal only after a confirmed commit response");
        }
        finally
        {
            foreach (var token in routeTokens)
            {
                token.Cancel();
                token.Dispose();
            }
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task RejectsInvalidUploadOffsetsAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-upload-offset-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var sourcePath = Path.Combine(root, "offset.bin");
        await File.WriteAllBytesAsync(sourcePath, Payload(4096, 71));
        using var handler = new RouteSwitchHandler((_, _) => Task.FromResult(ProtocolJson(new { offset = -1L, completed = false })));
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        try
        {
            await ThrowsAsync<InvalidDataException>(() => ReliableTransfer.UploadFileAsync(client, sourcePath,
                () => "http://invalid-offset-route.invalid/api/upload", "invalid-offset-peer", cancellationToken: CancellationToken.None,
                journal: new MemoryTransferJournal()));
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task AcceptsLegacyUploadStatusAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-upload-legacy-status-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var sourcePath = Path.Combine(root, "already-received.bin");
        var bytes = Payload(4096, 83);
        await File.WriteAllBytesAsync(sourcePath, bytes);
        var statusRequests = 0;
        using var handler = new RouteSwitchHandler((request, _) =>
        {
            if (request.Method != HttpMethod.Get || !request.RequestUri!.AbsolutePath.EndsWith("/status", StringComparison.Ordinal))
                throw new InvalidOperationException("a fully received legacy transfer should not upload or recommit bytes");
            Interlocked.Increment(ref statusRequests);
            // Early v2 receivers omitted the explicit `completed` field.
            return Task.FromResult(ProtocolJson(new { offset = bytes.Length }));
        });
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        var journal = new MemoryTransferJournal();
        try
        {
            await ReliableTransfer.UploadFileAsync(client, sourcePath,
                () => "http://legacy-status-route.invalid/api/upload", "legacy-status-peer",
                cancellationToken: CancellationToken.None, journal: journal);
            Equal(1, statusRequests, "legacy full offset should be sufficient to confirm a non-empty transfer");
            True(journal.Removed, "a transfer confirmed by the legacy status should leave the sender journal");
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task RejectsRegressingUploadOffsetAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-upload-regression-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var sourcePath = Path.Combine(root, "regression.bin");
        await File.WriteAllBytesAsync(sourcePath, Payload(4 * 1024 * 1024 + 2, 73));
        var statusRequests = 0;
        using var handler = new RouteSwitchHandler((request, _) =>
        {
            if (request.Method == HttpMethod.Get)
            {
                var requestNumber = Interlocked.Increment(ref statusRequests);
                return Task.FromResult(ProtocolJson(new { offset = requestNumber == 1 ? 4L * 1024 * 1024 : 0L, completed = false }));
            }
            if (request.Method == HttpMethod.Put)
                return Task.FromException<HttpResponseMessage>(new IOException("simulated lost chunk acknowledgement"));
            throw new InvalidOperationException("the sender must reject the regressing status before commit");
        });
        using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        try
        {
            await ThrowsAsync<InvalidDataException>(() => ReliableTransfer.UploadFileAsync(client, sourcePath,
                () => "http://regressing-offset-route.invalid/api/upload", "regressing-offset-peer", cancellationToken: CancellationToken.None,
                journal: new MemoryTransferJournal()));
            Equal(2, statusRequests, "sender should inspect the receiver once after the ambiguous chunk result");
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task WindowsHttpReceiverFollowsSharedProtocolV2ConformanceVectorAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-http-shared-vector-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        using var vectorDocument = JsonDocument.Parse(await File.ReadAllTextAsync(
            Path.Combine(AppContext.BaseDirectory, "transfer-protocol-v2-vectors.json")));
        var vector = vectorDocument.RootElement;
        var payload = Convert.FromBase64String(vector.GetProperty("payloadBase64").GetString()!);
        var digest = vector.GetProperty("sha256").GetString()!;
        Equal(digest, Convert.ToHexString(SHA256.HashData(payload)), "HTTP shared vector digest");
        var host = new TransferHost(0, Path.Combine(root, "receiver"), "shared-vector-code", Guid.NewGuid().ToString("N"));

        try
        {
            await host.StartAsync();
            using var client = new HttpClient { Timeout = Timeout.InfiniteTimeSpan };
            var transferId = vector.GetProperty("id").GetString()!;
            var name = vector.GetProperty("name").GetString()!;
            var sender = vector.GetProperty("senderId").GetString()!;
            var session = host.DeviceId;

            var malformedId = vector.GetProperty("malformedDigestTransferId").GetString()!;
            var malformedDigest = vector.GetProperty("malformedSha256").GetString()!;
            var emptyFileId = vector.GetProperty("emptyFileTransferId").GetString()!;
            var emptyFileDigest = vector.GetProperty("emptyFileSha256").GetString()!;

            HttpRequestMessage Request(HttpMethod method, string id, string action, string fileName, string sha256,
                long? offset = null, byte[]? bytes = null, string? senderName = null, string? rawSize = null)
            {
                var query = $"code={Uri.EscapeDataString(host.Code)}&session={Uri.EscapeDataString(session)}" +
                    $"&from={Uri.EscapeDataString(senderName ?? sender)}&name={Uri.EscapeDataString(fileName)}" +
                    $"&size={Uri.EscapeDataString(rawSize ?? payload.Length.ToString())}&sha256={Uri.EscapeDataString(sha256)}";
                if (offset is not null) query += $"&offset={offset.Value}";
                var request = new HttpRequestMessage(method,
                    $"{host.LocalBaseUrl}/api/upload/{Uri.EscapeDataString(id)}/{action}?{query}");
                request.Headers.TryAddWithoutValidation("X-Nearlink-Transfer-Protocol", "2");
                if (bytes is not null) request.Content = new ByteArrayContent(bytes);
                return request;
            }

            async Task<(long Offset, bool Completed)> ReadStatusAsync(string id, string fileName, string sha256,
                HttpStatusCode expectedCode = HttpStatusCode.OK, string? senderName = null)
            {
                using var request = Request(HttpMethod.Get, id, "status", fileName, sha256, senderName: senderName);
                using var response = await client.SendAsync(request);
                Equal(expectedCode, response.StatusCode, $"HTTP status for {id}");
                if (!response.IsSuccessStatusCode) return (-1, false);
                Equal("2", response.Headers.GetValues("X-Nearlink-Transfer-Protocol").Single(), "HTTP protocol version");
                using var body = JsonDocument.Parse(await response.Content.ReadAsStreamAsync());
                return (body.RootElement.GetProperty("offset").GetInt64(), body.RootElement.GetProperty("completed").GetBoolean());
            }

            async Task<long> AppendAsync(string id, string fileName, string sha256, long offset, byte[] bytes,
                HttpStatusCode expectedCode = HttpStatusCode.OK)
            {
                using var request = Request(HttpMethod.Put, id, "chunk", fileName, sha256, offset, bytes);
                using var response = await client.SendAsync(request);
                Equal(expectedCode, response.StatusCode, $"HTTP chunk at {offset}");
                if (!response.IsSuccessStatusCode) return -1;
                using var body = JsonDocument.Parse(await response.Content.ReadAsStreamAsync());
                return body.RootElement.GetProperty("offset").GetInt64();
            }

            async Task<HttpStatusCode> CompleteAsync(string id, string fileName, string sha256)
            {
                using var request = Request(HttpMethod.Post, id, "complete", fileName, sha256, bytes: []);
                using var response = await client.SendAsync(request);
                return response.StatusCode;
            }

            await ReadStatusAsync(malformedId, name, malformedDigest, HttpStatusCode.BadRequest);
            False(File.Exists(Path.Combine(root, "receiver", $".resume-{malformedId}.json")),
                "HTTP malformed digest must be rejected before writing a manifest");
            False(File.Exists(Path.Combine(root, "receiver", $".resume-{malformedId}.part")),
                "HTTP malformed digest must not create partial data");
            using (var malformedSize = Request(HttpMethod.Get, emptyFileId, "status", "empty.bin", emptyFileDigest,
                       rawSize: "not-a-size"))
            using (var response = await client.SendAsync(malformedSize))
                Equal(HttpStatusCode.BadRequest, response.StatusCode, "HTTP receiver rejects malformed size instead of treating it as zero");
            False(File.Exists(Path.Combine(root, "receiver", $".resume-{emptyFileId}.json")),
                "HTTP malformed size must be rejected before writing a manifest");

            var initial = await ReadStatusAsync(transferId, name, digest);
            Equal(0L, initial.Offset, "HTTP vector starts at zero");
            Equal(0L, (await ReadStatusAsync(transferId, name, digest, senderName:
                vector.GetProperty("renamedSenderName").GetString()!)).Offset,
                "HTTP sender display name changes must not invalidate a resumable transfer");
            var chunks = vector.GetProperty("chunks").EnumerateArray().ToArray();
            for (var index = 0; index < 2; index++)
            {
                var chunk = chunks[index];
                var offset = chunk.GetProperty("offset").GetInt32();
                var length = chunk.GetProperty("length").GetInt32();
                Equal(chunk.GetProperty("nextOffset").GetInt64(),
                    await AppendAsync(transferId, name, digest, offset, payload.AsSpan(offset, length).ToArray()),
                    $"HTTP shared chunk {index}");
            }

            var incompleteOffset = vector.GetProperty("incompleteCompletionOffset").GetInt64();
            Equal(chunks[1].GetProperty("nextOffset").GetInt64(), incompleteOffset, "HTTP incomplete vector offset");
            var conflictName = vector.GetProperty("conflictingName").GetString()!;
            await ReadStatusAsync(transferId, conflictName, digest, HttpStatusCode.BadRequest);
            Equal(incompleteOffset, (await ReadStatusAsync(transferId, name, digest)).Offset,
                "HTTP metadata conflict preserves the valid checkpoint");
            Equal(HttpStatusCode.BadRequest, await CompleteAsync(transferId, name, digest),
                "HTTP receiver rejects incomplete completion");
            Equal(incompleteOffset, (await ReadStatusAsync(transferId, name, digest)).Offset,
                "HTTP incomplete completion preserves resumable bytes");

            var duplicateIndex = vector.GetProperty("duplicateChunkIndex").GetInt32();
            var duplicate = chunks[duplicateIndex];
            var duplicateOffset = duplicate.GetProperty("offset").GetInt32();
            var duplicateLength = duplicate.GetProperty("length").GetInt32();
            Equal(vector.GetProperty("duplicateAckOffset").GetInt64(), await AppendAsync(transferId, name, digest,
                duplicateOffset, payload.AsSpan(duplicateOffset, duplicateLength).ToArray()), "HTTP exact replay offset");
            await AppendAsync(transferId, name, digest, duplicateOffset,
                Convert.FromBase64String(vector.GetProperty("mismatchedReplayBase64").GetString()!), HttpStatusCode.BadRequest);
            await AppendAsync(transferId, name, digest, vector.GetProperty("gapOffset").GetInt64(),
                Convert.FromBase64String(vector.GetProperty("gapChunkBase64").GetString()!), HttpStatusCode.BadRequest);

            var last = chunks[^1];
            var lastOffset = last.GetProperty("offset").GetInt32();
            Equal(last.GetProperty("nextOffset").GetInt64(), await AppendAsync(transferId, name, digest,
                lastOffset, payload.AsSpan(lastOffset).ToArray()), "HTTP final chunk offset");
            Equal(HttpStatusCode.OK, await CompleteAsync(transferId, name, digest), "HTTP valid completion");
            var completed = await ReadStatusAsync(transferId, name, digest);
            Equal((long)payload.Length, completed.Offset, "HTTP completed offset");
            True(completed.Completed, "HTTP completion status");
            var entry = host.GetHistory().Single(item => item.TransferId == transferId);
            BytesEqual(payload, await File.ReadAllBytesAsync(host.GetStoredFilePath(entry.Id)), "HTTP committed shared vector payload");

            var invalidId = vector.GetProperty("invalidDigestTransferId").GetString()!;
            var invalidDigest = vector.GetProperty("invalidSha256").GetString()!;
            Equal(0L, (await ReadStatusAsync(invalidId, name, invalidDigest)).Offset, "HTTP invalid digest case starts cleanly");
            Equal((long)payload.Length, await AppendAsync(invalidId, name, invalidDigest, 0, payload), "HTTP invalid digest bytes received");
            Equal(HttpStatusCode.BadRequest, await CompleteAsync(invalidId, name, invalidDigest), "HTTP receiver rejects digest mismatch");
            Equal(0L, (await ReadStatusAsync(invalidId, name, invalidDigest)).Offset,
                "HTTP digest mismatch clears unverified bytes for retry");
            False(host.GetHistory().Any(item => item.TransferId == invalidId), "HTTP must not publish an invalid-digest file");
        }
        finally
        {
            await host.DisposeAsync();
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task SenderAndWindowsReceiverInteroperateAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-http-host-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var payloads = Enumerable.Range(0, 3)
            .Select(index => Payload(index == 0 ? 4 * 1024 * 1024 + 83 : 2 * 1024 * 1024 + index * 83,
                67 + index)).Append(Array.Empty<byte>()).ToArray();
        var sourcePaths = payloads.Select((bytes, index) => Path.Combine(root, $"windows-to-windows-{index}.bin"))
            .ToArray();
        for (var index = 0; index < payloads.Length; index++)
            await File.WriteAllBytesAsync(sourcePaths[index], payloads[index]);
        var host = new TransferHost(0, Path.Combine(root, "receiver"),
            "verification-pair-code", Guid.NewGuid().ToString("N"));
        try
        {
            await host.StartAsync();
            using var client = new HttpClient { Timeout = Timeout.InfiniteTimeSpan };
            var uploadUrl = $"{host.LocalBaseUrl}/api/upload?code={Uri.EscapeDataString(host.Code)}&from=verification&session={Uri.EscapeDataString(host.DeviceId)}";
            var oversizedChunkId = Guid.NewGuid().ToString("N");
            var oversizedChunkUrl = $"{host.LocalBaseUrl}/api/upload/{oversizedChunkId}/chunk" +
                $"?code={Uri.EscapeDataString(host.Code)}&session={Uri.EscapeDataString(host.DeviceId)}" +
                $"&name=oversized.bin&size={4L * 1024 * 1024 + 1}&sha256={new string('a', 64)}&offset=0";
            using (var oversizedChunk = new HttpRequestMessage(HttpMethod.Put, oversizedChunkUrl)
            {
                Content = new ByteArrayContent(new byte[4 * 1024 * 1024 + 1])
            })
            {
                oversizedChunk.Headers.TryAddWithoutValidation("X-Nearlink-Transfer-Protocol", "2");
                using var rejected = await client.SendAsync(oversizedChunk);
                Equal(HttpStatusCode.RequestEntityTooLarge, rejected.StatusCode,
                    "Windows HTTP receiver should reject a chunk one byte above the shared 4 MiB limit");
            }
            await Task.WhenAll(sourcePaths.Select((path, index) => ReliableTransfer.UploadFileAsync(client, path,
                () => uploadUrl, "windows-http-receiver", cancellationToken: CancellationToken.None,
                journal: new MemoryTransferJournal())));

            var entries = host.GetHistory().Where(item => item.Kind == "file").ToArray();
            Equal(payloads.Length, entries.Length, "concurrent transfers should produce one history entry each");
            for (var index = 0; index < payloads.Length; index++)
            {
                var entry = entries.Single(item => item.Name == Path.GetFileName(sourcePaths[index]));
                BytesEqual(payloads[index], await File.ReadAllBytesAsync(host.GetStoredFilePath(entry.Id)),
                    $"concurrent receiver payload {index}");
                Equal(Convert.ToHexString(SHA256.HashData(payloads[index])), entry.Sha256,
                    $"receiver persisted source SHA-256 {index}");
            }

            var downloadEntry = entries.Single(item => item.Name == Path.GetFileName(sourcePaths[0]));
            var fileUrl = $"{host.LocalBaseUrl}/api/file/{Uri.EscapeDataString(downloadEntry.Id)}" +
                          $"?code={Uri.EscapeDataString(host.Code)}&session={Uri.EscapeDataString(host.DeviceId)}";
            var resumeOffset = 1024L;
            using (var rangeRequest = new HttpRequestMessage(HttpMethod.Get, fileUrl))
            {
                rangeRequest.Headers.Range = new RangeHeaderValue(resumeOffset, null);
                using var rangeResponse = await client.SendAsync(rangeRequest);
                Equal(HttpStatusCode.PartialContent, rangeResponse.StatusCode, "Windows file endpoint should honor byte ranges");
                Equal(resumeOffset, rangeResponse.Content.Headers.ContentRange?.From, "range response start");
                Equal((long)payloads[0].Length - 1, rangeResponse.Content.Headers.ContentRange?.To, "range response should include the final byte");
                Equal((long)payloads[0].Length, rangeResponse.Content.Headers.ContentRange?.Length, "range response object length");
                Equal(Convert.ToHexString(SHA256.HashData(payloads[0])),
                    rangeResponse.Headers.GetValues("X-Nearlink-SHA256").Single(), "range response digest");
                BytesEqual(payloads[0].AsSpan((int)resumeOffset).ToArray(), await rangeResponse.Content.ReadAsByteArrayAsync(),
                    "range response payload");
            }

            var downloadedPath = Path.Combine(root, "downloaded-through-production-client.bin");
            await ReliableTransfer.DownloadFileAsync(client, fileUrl, downloadedPath);
            BytesEqual(payloads[0], await File.ReadAllBytesAsync(downloadedPath),
                "production downloader should interoperate with the real Windows file endpoint");

            // Replaying an already completed transfer must not create another history row.
            var firstEntry = entries.Single(item => item.Name == Path.GetFileName(sourcePaths[0]));
            await ReliableTransfer.UploadFileAsync(client, sourcePaths[0], () => uploadUrl, "windows-http-receiver",
                cancellationToken: CancellationToken.None,
                journal: new FixedTransferJournal(firstEntry.TransferId!));
            Equal(payloads.Length, host.GetHistory().Count(item => item.Kind == "file"),
                "completed retry must not duplicate history");

            var corrupted = payloads[0].ToArray();
            corrupted[corrupted.Length / 2] ^= 0xff;
            var storedPath = host.GetStoredFilePath(downloadEntry.Id);
            using (var inFlight = await client.GetAsync(fileUrl, HttpCompletionOption.ResponseHeadersRead))
            {
                Equal(HttpStatusCode.OK, inFlight.StatusCode, "verified file should stream from its pinned read handle");
                await ThrowsAsync<IOException>(() => File.WriteAllBytesAsync(storedPath, corrupted));
                BytesEqual(payloads[0], await inFlight.Content.ReadAsByteArrayAsync(),
                    "the bytes streamed must remain the same bytes that were hashed");
            }
            var originalWriteTime = File.GetLastWriteTimeUtc(storedPath);
            await File.WriteAllBytesAsync(storedPath, corrupted);
            // Even a same-length replacement with the original timestamp must
            // be detected on the actual serving path; metadata-only cache hits
            // are not sufficient before bytes leave the receiver.
            File.SetLastWriteTimeUtc(storedPath, originalWriteTime);
            using var corruptedResponse = await client.GetAsync(fileUrl);
            Equal(HttpStatusCode.InternalServerError, corruptedResponse.StatusCode,
                "receiver must reject a stored file whose bytes no longer match the indexed digest");
            False(File.Exists(storedPath), "corrupt stored payload must be removed");
            False(host.GetHistory().Any(item => item.Id == downloadEntry.Id),
                "corrupt payload must be removed from downloadable history");
        }
        finally
        {
            await host.DisposeAsync();
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task ProductionHttpTransferRecoversLostChunkAcknowledgementAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-real-http-lost-ack-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var bytes = Payload(4 * 1024 * 1024 + 97, 103);
        var sourcePath = Path.Combine(root, "lost-ack-after-durable-write.bin");
        await File.WriteAllBytesAsync(sourcePath, bytes);
        var host = new TransferHost(0, Path.Combine(root, "receiver"), "lost-ack-verification",
            Guid.NewGuid().ToString("N"), Path.Combine(root, "appdata"));
        try
        {
            await host.StartAsync();
            var url = $"{host.LocalBaseUrl}/api/upload?code={Uri.EscapeDataString(host.Code)}" +
                      $"&from=Desktop%20A&session={Uri.EscapeDataString(host.DeviceId)}";
            using var handler = new DropFirstChunkAcknowledgementHandler(new HttpClientHandler());
            using var client = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
            var journal = new MemoryTransferJournal();

            await ReliableTransfer.UploadFileAsync(client, sourcePath, () => url, "real-http-lost-ack-verification",
                cancellationToken: CancellationToken.None, journal: journal);

            Equal(1, handler.DroppedAcknowledgements,
                "the test must drop exactly one real HTTP chunk acknowledgement after the receiver responds");
            True(journal.Removed, "the sender should clear its journal only after the resumed upload commits");
            var entry = host.GetHistory().Single(item => item.Name == Path.GetFileName(sourcePath));
            BytesEqual(bytes, await File.ReadAllBytesAsync(host.GetStoredFilePath(entry.Id)),
                "production receiver should commit the exact source after status reconciliation and resume");
            Equal(Convert.ToHexString(SHA256.HashData(bytes)), entry.Sha256,
                "production receiver should retain the sender's verified SHA-256");
        }
        finally
        {
            await host.DisposeAsync();
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task PairedWindowsHostsExchangeFilesAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-two-desktops-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var hostA = new TransferHost(0, Path.Combine(root, "a-files"), "pair-a", Guid.NewGuid().ToString("N"),
            Path.Combine(root, "a-appdata"));
        var hostB = new TransferHost(0, Path.Combine(root, "b-files"), "pair-b", Guid.NewGuid().ToString("N"),
            Path.Combine(root, "b-appdata"));
        hostA.PairApprovalRequested = (_, _) => Task.FromResult(true);
        hostB.PairApprovalRequested = (_, _) => Task.FromResult(true);
        try
        {
            await hostA.StartAsync();
            await hostB.StartAsync();
            using var pairingClient = new HttpClient { Timeout = TimeSpan.FromSeconds(10) };

            var aTokenForB = hostA.GetOrCreatePeerToken(hostB.DeviceId);
            using var bPairResponse = await pairingClient.PostAsJsonAsync(
                $"{hostB.LocalBaseUrl}/api/pair/request",
                new TransferHost.PairRequestBody(hostA.DeviceId, "Windows A", aTokenForB));
            bPairResponse.EnsureSuccessStatusCode();
            var bAccepted = await bPairResponse.Content.ReadFromJsonAsync<TransferHost.PairResponse>()
                ?? throw new InvalidDataException("Windows B pairing response was empty");
            Equal(hostB.DeviceId, bAccepted.DeviceId, "pair response should identify Windows B");

            var bTokenForA = hostB.GetOrCreatePeerToken(hostA.DeviceId);
            using var aPairResponse = await pairingClient.PostAsJsonAsync(
                $"{hostA.LocalBaseUrl}/api/pair/request",
                new TransferHost.PairRequestBody(hostB.DeviceId, "Windows B", bTokenForA));
            aPairResponse.EnsureSuccessStatusCode();
            var aAccepted = await aPairResponse.Content.ReadFromJsonAsync<TransferHost.PairResponse>()
                ?? throw new InvalidDataException("Windows A pairing response was empty");
            Equal(hostA.DeviceId, aAccepted.DeviceId, "pair response should identify Windows A");

            var bytesA = Payload(4 * 1024 * 1024 + 37, 79);
            var bytesB = Payload(5 * 1024 * 1024 + 53, 83);
            var sourceA = Path.Combine(root, "windows-a-to-b.bin");
            var sourceAResume = Path.Combine(root, "windows-a-to-b-resume.bin");
            var sourceB = Path.Combine(root, "windows-b-to-a.bin");
            var downloadedToA = Path.Combine(root, "downloaded-on-a.bin");
            var downloadedToB = Path.Combine(root, "downloaded-on-b.bin");
            await File.WriteAllBytesAsync(sourceA, bytesA);
            var resumeBytes = Payload(2 * 1024 * 1024 + 29, 89);
            await File.WriteAllBytesAsync(sourceAResume, resumeBytes);
            await File.WriteAllBytesAsync(sourceB, bytesB);

            await using var aToB = new RemoteDesktopSession(hostB.DeviceId, "Windows B", hostB.LocalBaseUrl,
                bAccepted.Token, hostA.DeviceId, "Windows A", allowInsecureForTesting: true);
            await using var bToA = new RemoteDesktopSession(hostA.DeviceId, "Windows A", hostA.LocalBaseUrl,
                aAccepted.Token, hostB.DeviceId, "Windows B", allowInsecureForTesting: true);

            await Task.WhenAll(aToB.UploadFileAsync(sourceA), bToA.UploadFileAsync(sourceB));
            var resumeTransferId = Guid.NewGuid().ToString("N");
            var resumeHash = Convert.ToHexString(SHA256.HashData(resumeBytes));
            var resumeCode = Uri.EscapeDataString(bAccepted.Token);
            var resumeSession = Uri.EscapeDataString(hostA.DeviceId);
            var resumeName = Uri.EscapeDataString(Path.GetFileName(sourceAResume));
            var resumeFrom = Uri.EscapeDataString("Windows A");
            var resumeMetadata = $"code={resumeCode}&from={resumeFrom}&session={resumeSession}&name={resumeName}" +
                                 $"&size={resumeBytes.Length}&sha256={resumeHash}";
            using var client = new HttpClient { Timeout = Timeout.InfiniteTimeSpan };
            using (var initialStatus = await client.GetAsync(
                       $"{hostB.LocalBaseUrl}/api/upload/{resumeTransferId}/status?{resumeMetadata}"))
            {
                initialStatus.EnsureSuccessStatusCode();
                using var status = await JsonDocument.ParseAsync(await initialStatus.Content.ReadAsStreamAsync());
                Equal(0L, status.RootElement.GetProperty("offset").GetInt64(), "new peer upload should start at byte zero");
            }
            var acknowledgedChunkLength = 256 * 1024;
            using (var firstChunk = new HttpRequestMessage(HttpMethod.Put,
                       $"{hostB.LocalBaseUrl}/api/upload/{resumeTransferId}/chunk?{resumeMetadata}&offset=0")
            {
                Content = new ByteArrayContent(resumeBytes.AsMemory(0, acknowledgedChunkLength).ToArray())
            })
            {
                firstChunk.Headers.TryAddWithoutValidation("X-Nearlink-Transfer-Protocol", "2");
                using var lostAcknowledgement = await client.SendAsync(firstChunk);
                lostAcknowledgement.EnsureSuccessStatusCode();
                // Treat the successful receiver response as lost: the next sender
                // operation must discover the already durable offset via status.
            }
            using (var duplicateChunk = new HttpRequestMessage(HttpMethod.Put,
                       $"{hostB.LocalBaseUrl}/api/upload/{resumeTransferId}/chunk?{resumeMetadata}&offset=0")
            {
                Content = new ByteArrayContent(resumeBytes.AsMemory(0, acknowledgedChunkLength).ToArray())
            })
            {
                duplicateChunk.Headers.TryAddWithoutValidation("X-Nearlink-Transfer-Protocol", "2");
                using var duplicateResponse = await client.SendAsync(duplicateChunk);
                duplicateResponse.EnsureSuccessStatusCode();
                using var ack = await JsonDocument.ParseAsync(await duplicateResponse.Content.ReadAsStreamAsync());
                Equal((long)acknowledgedChunkLength, ack.RootElement.GetProperty("offset").GetInt64(),
                    "replaying a chunk after its acknowledgement is lost should return the durable next offset");
            }
            var resumeUploadUrl = $"{hostB.LocalBaseUrl}/api/upload?code={resumeCode}" +
                                  $"&from={resumeFrom}&session={resumeSession}";
            await ReliableTransfer.UploadFileAsync(client, sourceAResume, () => resumeUploadUrl,
                $"remote-device:{hostB.DeviceId}", cancellationToken: CancellationToken.None,
                journal: new FixedTransferJournal(resumeTransferId));
            var peerHistoryOnB = hostB.GetPeerHistory(hostA.DeviceId).Where(item => item.Kind == "file").ToArray();
            Equal(2, peerHistoryOnB.Length, "normal and resumed peer uploads should create one row each");
            var resumedOnB = peerHistoryOnB.Single(item => item.Name == Path.GetFileName(sourceAResume));
            BytesEqual(resumeBytes,
                await File.ReadAllBytesAsync(hostB.GetPeerStoredFilePath(hostA.DeviceId, resumedOnB.Id)),
                "peer upload should resume from the durable offset after its chunk acknowledgement is lost");

            var receivedOnB = peerHistoryOnB.Single(item => item.Name == Path.GetFileName(sourceA));
            Equal(Path.GetFileName(sourceA), receivedOnB.Name, "Windows B should list the file sent by A");
            BytesEqual(bytesA, await File.ReadAllBytesAsync(hostB.GetPeerStoredFilePath(hostA.DeviceId, receivedOnB.Id)),
                "Windows B should persist A's complete file");
            await aToB.DownloadFileAsync(receivedOnB.Id, receivedOnB.Name!, downloadedToB);
            BytesEqual(bytesA, await File.ReadAllBytesAsync(downloadedToB), "Windows B-to-A-session download should verify");

            var receivedOnA = hostA.GetPeerHistory(hostB.DeviceId).Single(item => item.Kind == "file");
            Equal(Path.GetFileName(sourceB), receivedOnA.Name, "Windows A should list the file sent by B");
            BytesEqual(bytesB, await File.ReadAllBytesAsync(hostA.GetPeerStoredFilePath(hostB.DeviceId, receivedOnA.Id)),
                "Windows A should persist B's complete file");
            await bToA.DownloadFileAsync(receivedOnA.Id, receivedOnA.Name!, downloadedToA);
            BytesEqual(bytesB, await File.ReadAllBytesAsync(downloadedToA), "Windows A-to-B-session download should verify");
        }
        finally
        {
            await hostA.DisposeAsync();
            await hostB.DisposeAsync();
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static async Task PairedDesktopSessionFollowsRefreshedRouteAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-session-route-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var host = new TransferHost(0, Path.Combine(root, "files"), "route-receiver", Guid.NewGuid().ToString("N"),
            Path.Combine(root, "appdata"));
        host.PairApprovalRequested = (_, _) => Task.FromResult(true);
        try
        {
            await host.StartAsync();
            var senderId = Guid.NewGuid().ToString("N");
            var token = host.GetOrCreatePeerToken(senderId);
            using var pairingClient = new HttpClient();
            using var response = await pairingClient.PostAsJsonAsync(
                $"{host.LocalBaseUrl}/api/pair/request",
                new TransferHost.PairRequestBody(senderId, "Windows route sender", token));
            response.EnsureSuccessStatusCode();
            var accepted = await response.Content.ReadFromJsonAsync<TransferHost.PairResponse>()
                ?? throw new InvalidDataException("Desktop route pairing response was empty");

            var bytes = Payload(8 * 1024 * 1024 + 113, 97);
            var source = Path.Combine(root, "route-refresh-upload.bin");
            await File.WriteAllBytesAsync(source, bytes);
            await using var session = new RemoteDesktopSession(host.DeviceId, "Route receiver", host.LocalBaseUrl,
                accepted.Token, senderId, "Windows route sender", allowInsecureForTesting: true);
            await using var stalledRoute = new StalledHttpRoute();
            var routeRefreshed = 0;
            var progress = new InlineProgress<double>(value =>
            {
                if (value > 0 && Interlocked.Exchange(ref routeRefreshed, 1) == 0)
                    session.UpdateBaseUrl(stalledRoute.BaseUrl);
            });
            var upload = session.UploadFileAsync(source, progress);
            var stalledRequest = await stalledRoute.WaitForRequestAsync(TimeSpan.FromSeconds(10));
            True(stalledRequest.Contains($"offset={4 * 1024 * 1024}", StringComparison.Ordinal),
                "the old route should stall on the second chunk after the first chunk is durable");
            session.UpdateBaseUrl(host.LocalBaseUrl);
            await upload.WaitAsync(TimeSpan.FromSeconds(30));

            Equal(host.LocalBaseUrl, session.BaseUrl, "session should retain the discovered replacement address");
            Equal(1, routeRefreshed, "route should refresh during a multi-chunk transfer");
            var received = host.GetPeerHistory(senderId).Single(entry => entry.Name == Path.GetFileName(source));
            BytesEqual(bytes, await File.ReadAllBytesAsync(host.GetPeerStoredFilePath(senderId, received.Id)),
                "upload should finish intact after the session switches to the refreshed route");
            var downloaded = Path.Combine(root, "downloaded-through-refreshed-route.bin");
            await session.DownloadFileAsync(received.Id, received.Name!, downloaded);
            BytesEqual(bytes, await File.ReadAllBytesAsync(downloaded),
                "download should use the refreshed route and verify the same payload");
        }
        finally
        {
            await host.DisposeAsync();
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private sealed class InlineProgress<T>(Action<T> report) : IProgress<T>
    {
        public void Report(T value) => report(value);
    }

    private sealed class StalledHttpRoute : IAsyncDisposable
    {
        private readonly TcpListener _listener = new(IPAddress.Loopback, 0);
        private readonly CancellationTokenSource _stop = new();
        private readonly TaskCompletionSource<string> _requestLine = new(TaskCreationOptions.RunContinuationsAsynchronously);
        private readonly Task _serveTask;

        public string BaseUrl { get; }

        public StalledHttpRoute()
        {
            _listener.Start();
            BaseUrl = $"http://127.0.0.1:{((IPEndPoint)_listener.LocalEndpoint).Port}";
            _serveTask = ServeAsync();
        }

        public Task<string> WaitForRequestAsync(TimeSpan timeout) => _requestLine.Task.WaitAsync(timeout);

        private async Task ServeAsync()
        {
            try
            {
                using var client = await _listener.AcceptTcpClientAsync(_stop.Token);
                using var reader = new StreamReader(client.GetStream(), Encoding.ASCII, detectEncodingFromByteOrderMarks: false,
                    bufferSize: 1024, leaveOpen: true);
                var requestLine = await reader.ReadLineAsync(_stop.Token)
                    ?? throw new IOException("stalled route received an empty HTTP request");
                while (!string.IsNullOrEmpty(await reader.ReadLineAsync(_stop.Token))) { }
                _requestLine.TrySetResult(requestLine);
                await Task.Delay(Timeout.InfiniteTimeSpan, _stop.Token);
            }
            catch (OperationCanceledException) when (_stop.IsCancellationRequested) { }
            catch (Exception error) { _requestLine.TrySetException(error); }
        }

        public async ValueTask DisposeAsync()
        {
            _stop.Cancel();
            _listener.Stop();
            try { await _serveTask; } catch (OperationCanceledException) { }
            _stop.Dispose();
        }
    }

    private static async Task AndroidPhoneUploadGrantInteroperatesAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-phone-upload-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        var host = new TransferHost(0, Path.Combine(root, "files"), "phone-upload-code", Guid.NewGuid().ToString("N"),
            Path.Combine(root, "appdata"));
        var approvalCount = 0;
        host.IncomingTransferApprovalRequested = (_, _) =>
        {
            Interlocked.Increment(ref approvalCount);
            return Task.FromResult(true);
        };

        try
        {
            await host.StartAsync();
            using var client = new HttpClient { Timeout = TimeSpan.FromSeconds(30) };
            var phoneId = Guid.NewGuid().ToString("N");
            var transferId = Guid.NewGuid().ToString("N");
            var bytes = Payload(128 * 1024 + 37, 113);
            var hash = Convert.ToHexString(SHA256.HashData(bytes));
            var name = "android-to-windows.bin";
            var from = "Android Test";
            var endpoint = host.BaseUrl;
            var requestUrl = $"{endpoint}/api/transfer/request?code={Uri.EscapeDataString(host.Code)}&session={Uri.EscapeDataString(phoneId)}";
            using var grantResponse = await client.PostAsJsonAsync(requestUrl,
                new TransferHost.PhoneFileRequest(phoneId, from, name, bytes.Length, transferId));
            grantResponse.EnsureSuccessStatusCode();
            using var grantJson = await JsonDocument.ParseAsync(await grantResponse.Content.ReadAsStreamAsync());
            var ticket = grantJson.RootElement.GetProperty("ticket").GetString()
                ?? throw new InvalidDataException("Windows receiver returned an empty phone transfer ticket");

            string TransferUrl(string action, long? offset = null, string? suppliedTicket = null) =>
                $"{endpoint}/api/upload/{transferId}/{action}?code={Uri.EscapeDataString(host.Code)}" +
                $"&session={Uri.EscapeDataString(phoneId)}&from={Uri.EscapeDataString(from)}&name={Uri.EscapeDataString(name)}" +
                $"&size={bytes.Length}&sha256={hash}&ticket={Uri.EscapeDataString(suppliedTicket ?? ticket)}" +
                (offset is null ? "" : $"&offset={offset.Value}");

            using (var noTicket = await client.GetAsync(TransferUrl("status", suppliedTicket: "invalid")))
                Equal(HttpStatusCode.Forbidden, noTicket.StatusCode,
                    "phone upload status must reject a missing or invalid receiver grant");

            using (var statusRequest = new HttpRequestMessage(HttpMethod.Get, TransferUrl("status")))
            {
                statusRequest.Headers.TryAddWithoutValidation("X-Nearlink-Transfer-Protocol", "2");
                using var statusResponse = await client.SendAsync(statusRequest);
                statusResponse.EnsureSuccessStatusCode();
                Equal("2", statusResponse.Headers.GetValues("X-Nearlink-Transfer-Protocol").Single(),
                    "Windows receiver should negotiate the same resumable upload protocol as Android");
                using var status = await JsonDocument.ParseAsync(await statusResponse.Content.ReadAsStreamAsync());
                Equal(0L, status.RootElement.GetProperty("offset").GetInt64(), "new phone upload should start at byte zero");
            }

            var durablePrefixLength = 48 * 1024;
            using (var chunkRequest = new HttpRequestMessage(HttpMethod.Put, TransferUrl("chunk", 0))
            {
                Content = new ByteArrayContent(bytes.AsMemory(0, durablePrefixLength).ToArray())
            })
            {
                chunkRequest.Headers.TryAddWithoutValidation("X-Nearlink-Transfer-Protocol", "2");
                using var chunkResponse = await client.SendAsync(chunkRequest);
                chunkResponse.EnsureSuccessStatusCode();
                using var ack = await JsonDocument.ParseAsync(await chunkResponse.Content.ReadAsStreamAsync());
                Equal((long)durablePrefixLength, ack.RootElement.GetProperty("offset").GetInt64(),
                    "Windows should durably acknowledge the first Android chunk");
            }

            // Simulate the Android client losing its network route and requesting
            // a fresh receive ticket while retaining the same transfer identity.
            using (var renewalResponse = await client.PostAsJsonAsync(requestUrl,
                       new TransferHost.PhoneFileRequest(phoneId, from, name, bytes.Length, transferId)))
            {
                renewalResponse.EnsureSuccessStatusCode();
                using var renewal = await JsonDocument.ParseAsync(await renewalResponse.Content.ReadAsStreamAsync());
                ticket = renewal.RootElement.GetProperty("ticket").GetString()
                    ?? throw new InvalidDataException("Windows receiver returned an empty renewed phone transfer ticket");
            }
            using (var resumedStatusRequest = new HttpRequestMessage(HttpMethod.Get, TransferUrl("status")))
            {
                resumedStatusRequest.Headers.TryAddWithoutValidation("X-Nearlink-Transfer-Protocol", "2");
                using var resumedStatusResponse = await client.SendAsync(resumedStatusRequest);
                resumedStatusResponse.EnsureSuccessStatusCode();
                using var resumedStatus = await JsonDocument.ParseAsync(await resumedStatusResponse.Content.ReadAsStreamAsync());
                Equal((long)durablePrefixLength, resumedStatus.RootElement.GetProperty("offset").GetInt64(),
                    "renewed phone ticket should resume from Windows durable bytes");
            }
            using (var replayRequest = new HttpRequestMessage(HttpMethod.Put, TransferUrl("chunk", 0))
            {
                Content = new ByteArrayContent(bytes.AsMemory(0, durablePrefixLength).ToArray())
            })
            {
                replayRequest.Headers.TryAddWithoutValidation("X-Nearlink-Transfer-Protocol", "2");
                using var replayResponse = await client.SendAsync(replayRequest);
                replayResponse.EnsureSuccessStatusCode();
                using var replayAck = await JsonDocument.ParseAsync(await replayResponse.Content.ReadAsStreamAsync());
                Equal((long)durablePrefixLength, replayAck.RootElement.GetProperty("offset").GetInt64(),
                    "same chunk replay after ticket renewal should be idempotent");
            }
            using (var remainingRequest = new HttpRequestMessage(HttpMethod.Put,
                       TransferUrl("chunk", durablePrefixLength))
            {
                Content = new ByteArrayContent(bytes.AsMemory(durablePrefixLength).ToArray())
            })
            {
                remainingRequest.Headers.TryAddWithoutValidation("X-Nearlink-Transfer-Protocol", "2");
                using var remainingResponse = await client.SendAsync(remainingRequest);
                remainingResponse.EnsureSuccessStatusCode();
                using var remainingAck = await JsonDocument.ParseAsync(await remainingResponse.Content.ReadAsStreamAsync());
                Equal((long)bytes.Length, remainingAck.RootElement.GetProperty("offset").GetInt64(),
                    "Android should finish the resumed payload from the durable offset");
            }
            using (var completeRequest = new HttpRequestMessage(HttpMethod.Post, TransferUrl("complete"))
            {
                Content = new ByteArrayContent([])
            })
            {
                completeRequest.Headers.TryAddWithoutValidation("X-Nearlink-Transfer-Protocol", "2");
                using var completeResponse = await client.SendAsync(completeRequest);
                completeResponse.EnsureSuccessStatusCode();
            }
            using (var duplicateCompleteRequest = new HttpRequestMessage(HttpMethod.Post, TransferUrl("complete"))
            {
                Content = new ByteArrayContent([])
            })
            {
                duplicateCompleteRequest.Headers.TryAddWithoutValidation("X-Nearlink-Transfer-Protocol", "2");
                using var duplicateCompleteResponse = await client.SendAsync(duplicateCompleteRequest);
                duplicateCompleteResponse.EnsureSuccessStatusCode();
            }

            Equal(2, approvalCount, "the receiver should approve the initial and renewed phone upload tickets");
            var entry = host.GetAllPhoneHistory().Single(item => item.TransferId == transferId);
            BytesEqual(bytes, await File.ReadAllBytesAsync(host.GetPhoneStoredFilePath(phoneId, entry.Id)),
                "Windows should persist and verify the Android phone file");
            var phoneRoomId = "phone-" + Convert.ToHexString(SHA256.HashData(Encoding.UTF8.GetBytes(phoneId))).ToLowerInvariant();
            Equal(phoneId, await File.ReadAllTextAsync(Path.Combine(root, "appdata", "phone-sessions", phoneRoomId, "session-id.txt")),
                "phone session metadata should stay under the injected application data root");
        }
        finally
        {
            await host.DisposeAsync();
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static Task SenderJournalRecoversPreviousGenerationAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-sender-journal-recovery-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        try
        {
            var journal = new PersistentTransferJournal(root);
            var firstId = journal.GetOrCreate("first-transfer", "legacy-first");
            _ = journal.GetOrCreate("second-transfer", "legacy-second");
            File.WriteAllText(Path.Combine(root, "outgoing-transfers.json"), "{ damaged journal");

            var afterRestart = new PersistentTransferJournal(root);
            Equal(firstId, afterRestart.GetOrCreate("first-transfer", "legacy-first"),
                "the previous valid generation should preserve a resumable transfer ID");
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
        return Task.CompletedTask;
    }

    private static Task SenderJournalReplacesMalformedTransferIdsAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-sender-journal-invalid-id-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        try
        {
            File.WriteAllText(Path.Combine(root, "outgoing-transfers.json"),
                "{\"transfer-key\":{\"TransferId\":\"not-a-guid\",\"UpdatedUtc\":\"2026-11-21T00:00:00+00:00\"}}");
            var journal = new PersistentTransferJournal(root);
            var transferId = journal.GetOrCreate("transfer-key", "legacy-key");
            True(Guid.TryParseExact(transferId, "N", out _), "journal should generate a protocol-compatible transfer ID");
            Equal(transferId, new PersistentTransferJournal(root).GetOrCreate("transfer-key", "legacy-key"),
                "replacement transfer ID should remain durable across restart");
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
        return Task.CompletedTask;
    }

    private static Task SenderJournalRecoversMissingGenerationAsync()
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-sender-journal-missing-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        try
        {
            var journal = new PersistentTransferJournal(root);
            var firstId = journal.GetOrCreate("first-transfer", "legacy-first");
            _ = journal.GetOrCreate("second-transfer", "legacy-second");
            File.Delete(Path.Combine(root, "outgoing-transfers.json"));

            Equal(firstId, new PersistentTransferJournal(root).GetOrCreate("first-transfer", "legacy-first"),
                "the backup generation should preserve resumability when the current file is missing");
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
        return Task.CompletedTask;
    }

    private static HttpResponseMessage ProtocolJson<T>(T value)
    {
        var response = new HttpResponseMessage(HttpStatusCode.OK)
        {
            Content = new StringContent(JsonSerializer.Serialize(value))
        };
        response.Headers.TryAddWithoutValidation("X-Nearlink-Transfer-Protocol", "2");
        return response;
    }

    private sealed class RouteSwitchHandler(Func<HttpRequestMessage, CancellationToken, Task<HttpResponseMessage>> send)
        : HttpMessageHandler
    {
        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken) =>
            send(request, cancellationToken);
    }

    private sealed class DropFirstChunkAcknowledgementHandler(HttpMessageHandler innerHandler) : DelegatingHandler(innerHandler)
    {
        private int _droppedAcknowledgements;
        public int DroppedAcknowledgements => Volatile.Read(ref _droppedAcknowledgements);

        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            var response = await base.SendAsync(request, cancellationToken);
            if (request.Method == HttpMethod.Put &&
                request.RequestUri?.AbsolutePath.EndsWith("/chunk", StringComparison.Ordinal) == true &&
                Interlocked.Exchange(ref _droppedAcknowledgements, 1) == 0)
            {
                response.Dispose();
                throw new HttpRequestException("simulated lost acknowledgement after real receiver response");
            }
            return response;
        }
    }

    private sealed class MemoryTransferJournal : IOutgoingTransferJournal
    {
        private readonly string _transferId = Guid.NewGuid().ToString("N");
        public bool Removed { get; private set; }
        public string GetOrCreate(string key, string legacyKey) => _transferId;
        public void Remove(string key, string transferId) => Removed = transferId == _transferId;
    }

    private sealed class FixedTransferJournal(string id) : IOutgoingTransferJournal
    {
        public string GetOrCreate(string key, string legacyKey) => id;
        public void Remove(string key, string transferId) { }
    }

    private sealed class TrackingReadStream(byte[] bytes, Action onDisposed) : Stream
    {
        private readonly MemoryStream _inner = new(bytes, writable: false);
        private int _disposed;
        public override bool CanRead => true;
        public override bool CanSeek => false;
        public override bool CanWrite => false;
        public override long Length => bytes.Length;
        public override long Position { get => _inner.Position; set => throw new NotSupportedException(); }
        public override int Read(byte[] buffer, int offset, int count)
        {
            Thread.Sleep(5);
            return _inner.Read(buffer, offset, count);
        }
        public override async ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            await Task.Delay(5, cancellationToken);
            return await _inner.ReadAsync(buffer, cancellationToken);
        }
        public override Task<int> ReadAsync(byte[] buffer, int offset, int count, CancellationToken cancellationToken) =>
            ReadAsync(buffer.AsMemory(offset, count), cancellationToken).AsTask();
        protected override void Dispose(bool disposing)
        {
            if (disposing)
            {
                _inner.Dispose();
                if (Interlocked.Exchange(ref _disposed, 1) == 0) onDisposed();
            }
            base.Dispose(disposing);
        }
        public override void Flush() => throw new NotSupportedException();
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();
    }

    private sealed class SwitchAfterPrefixStream(byte[] bytes, int prefixLength, Action switchRoute) : Stream
    {
        private int _position;
        private bool _switched;
        public override bool CanRead => true;
        public override bool CanSeek => false;
        public override bool CanWrite => false;
        public override long Length => bytes.Length;
        public override long Position { get => _position; set => throw new NotSupportedException(); }
        public override int Read(byte[] buffer, int offset, int count) => ReadAsync(buffer.AsMemory(offset, count)).AsTask().GetAwaiter().GetResult();
        public override ValueTask<int> ReadAsync(Memory<byte> buffer, CancellationToken cancellationToken = default)
        {
            if (_position == 0)
            {
                var count = Math.Min(prefixLength, buffer.Length);
                bytes.AsMemory(0, count).CopyTo(buffer);
                _position = count;
                return ValueTask.FromResult(count);
            }
            if (!_switched)
            {
                _switched = true;
                switchRoute();
            }
            return ValueTask.FromCanceled<int>(cancellationToken);
        }
        public override void Flush() => throw new NotSupportedException();
        public override long Seek(long offset, SeekOrigin origin) => throw new NotSupportedException();
        public override void SetLength(long value) => throw new NotSupportedException();
        public override void Write(byte[] buffer, int offset, int count) => throw new NotSupportedException();
    }

    private static async Task WithStoreAsync(Func<TransferStore, string, Task> action)
    {
        var root = Path.Combine(Path.GetTempPath(), "nearlink-store-verify-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        try
        {
            var store = new TransferStore(root);
            store.Initialize();
            await action(store, root);
        }
        finally
        {
            try { Directory.Delete(root, recursive: true); } catch { }
        }
    }

    private static TransferStore.ResumableUpload CreateUpload(byte[] bytes, string name = "test.bin") =>
        new(Guid.NewGuid().ToString("N"), name, "verification", "verification-device", bytes.Length,
            Convert.ToHexString(SHA256.HashData(bytes)), "application/octet-stream");

    private static byte[] Payload(int size, int multiplier) =>
        Enumerable.Range(0, size).Select(index => (byte)(index * multiplier)).ToArray();

    private static string ManifestPath(string root, TransferStore.ResumableUpload upload) =>
        Path.Combine(root, $".resume-{upload.TransferId}.json");

    private static string PartPath(string root, TransferStore.ResumableUpload upload) =>
        Path.Combine(root, $".resume-{upload.TransferId}.part");

    private static void True(bool condition, string message)
    {
        if (!condition) throw new InvalidOperationException(message);
    }

    private static void False(bool condition, string message) => True(!condition, message);

    private static void Equal<T>(T expected, T actual, string message)
    {
        if (!EqualityComparer<T>.Default.Equals(expected, actual))
            throw new InvalidOperationException($"{message}: expected {expected}, got {actual}");
    }

    private static void BytesEqual(byte[] expected, byte[] actual, string? message = null)
    {
        if (!expected.AsSpan().SequenceEqual(actual))
            throw new InvalidOperationException(message ?? "byte arrays differ");
    }

    private static async Task ThrowsAsync<TException>(Func<Task> action) where TException : Exception
    {
        try { await action(); }
        catch (TException) { return; }
        throw new InvalidOperationException($"expected {typeof(TException).Name}");
    }
}
