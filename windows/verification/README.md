# Transfer store verification

Run the Windows receiver reliability checks without external test packages:

```powershell
dotnet run --project windows/verification/Nearlink.TransferStore.Verification.csproj -c Release
```

The runner uses temporary directories and checks checkpoint recovery, corruption
handling, transfer identity conflicts, orphan cleanup, concurrent receivers, and
resuming both uploads and downloads against refreshed routes after simulated
network switches. It also verifies that a committed upload safely retries when
the completion acknowledgement is lost. Upload checks use an in-memory journal
and do not touch the user's persistent transfer journal. The final check starts
the production `TransferHost` on an ephemeral port and sends a multi-chunk file
through the production `ReliableTransfer` client over real loopback HTTP, then
checks the stored bytes, SHA-256, and idempotent completion history.
