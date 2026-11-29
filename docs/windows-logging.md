# Windows desktop diagnostics

The desktop client writes structured JSON Lines logs to:

```text
%LOCALAPPDATA%\Nearlink\logs\nearlink-YYYY-MM-DD.jsonl
```

The logger keeps the most recent 14 days and rolls a daily file after 10 MiB. Startup, unhandled process/task exceptions, LAN host startup and HTTP failures, WebSocket reconnects, UDP discovery failures, and transfer retry/completion milestones are recorded. Transfer logs contain byte counts, offsets, retry counts, and transfer IDs; message bodies and file contents are never logged. Pairing credentials in formatted messages and exception text are redacted.

The default level is `Information`. Set the `NEARLINK_LOG_LEVEL` environment variable to `Debug`, `Information`, `Warning`, `Error`, or `Critical` before launching Nearlink to change it. Restart the app after changing the variable.
