using System.Diagnostics;
using System.Text.Json;
using System.Text.RegularExpressions;
using Microsoft.Extensions.Logging;

namespace Nearlink.Native;

/// <summary>Small rolling file logger for desktop diagnostics without an external logging dependency.</summary>
internal static class NearlinkLog
{
    private static readonly object InitializationLock = new();
    private static ILoggerFactory? _factory;
    private static RollingFileLoggerProvider? _provider;

    public static void Initialize()
    {
        if (_factory is not null) return;
        lock (InitializationLock)
        {
            if (_factory is not null) return;
            try
            {
                var directory = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Nearlink", "logs");
                Directory.CreateDirectory(directory);
                PruneOldLogs(directory);
                _provider = new RollingFileLoggerProvider(directory);
                _factory = LoggerFactory.Create(builder =>
                {
                    builder.ClearProviders();
                    builder.SetMinimumLevel(ReadMinimumLevel());
                    builder.AddProvider(_provider);
                });
            }
            catch (Exception error)
            {
                Trace.TraceError("Nearlink file logging could not be initialized: {0}", error);
            }
        }
    }

    public static ILogger<T> CreateLogger<T>()
    {
        Initialize();
        return (_factory ?? NullLoggerFactory.Instance).CreateLogger<T>();
    }

    public static ILogger CreateLogger(string categoryName)
    {
        Initialize();
        return (_factory ?? NullLoggerFactory.Instance).CreateLogger(categoryName);
    }

    public static void Configure(ILoggingBuilder builder)
    {
        Initialize();
        builder.ClearProviders();
        builder.SetMinimumLevel(ReadMinimumLevel());
        if (_provider is not null) builder.AddProvider(_provider);
    }

    private static LogLevel ReadMinimumLevel() =>
        Enum.TryParse<LogLevel>(Environment.GetEnvironmentVariable("NEARLINK_LOG_LEVEL"), true, out var configured)
            ? configured
            : LogLevel.Information;

    private static void PruneOldLogs(string directory)
    {
        var cutoff = DateTime.UtcNow.AddDays(-14);
        foreach (var path in Directory.EnumerateFiles(directory, "nearlink-*.jsonl"))
        {
            try { if (File.GetLastWriteTimeUtc(path) < cutoff) File.Delete(path); }
            catch (IOException) { }
            catch (UnauthorizedAccessException) { }
        }
    }

    private sealed class RollingFileLoggerProvider(string directory) : ILoggerProvider
    {
        private readonly object _writeLock = new();
        private const long MaxFileBytes = 10 * 1024 * 1024;
        private static readonly JsonSerializerOptions JsonOptions = new(JsonSerializerDefaults.Web);

        public ILogger CreateLogger(string categoryName) => new FileLogger(this, categoryName);
        public void Dispose() { }

        private void Write(string category, LogLevel level, EventId eventId, string message, Exception? exception)
        {
            var now = DateTimeOffset.Now;
            var line = JsonSerializer.Serialize(new LogEntry(
                now.ToString("O"), level.ToString(), category, eventId.Id,
                Redact(message), exception is null ? null : Redact(exception.ToString())), JsonOptions) + Environment.NewLine;
            lock (_writeLock)
            {
                var basePath = Path.Combine(directory, $"nearlink-{now:yyyy-MM-dd}.jsonl");
                var path = basePath;
                var lineBytes = System.Text.Encoding.UTF8.GetByteCount(line);
                for (var suffix = 1; File.Exists(path) && new FileInfo(path).Length + lineBytes > MaxFileBytes; suffix++)
                    path = Path.Combine(directory, $"nearlink-{now:yyyy-MM-dd}-{suffix}.jsonl");
                try { File.AppendAllText(path, line, new System.Text.UTF8Encoding(false)); }
                catch (Exception error) when (error is IOException or UnauthorizedAccessException)
                {
                    Trace.TraceError("Nearlink could not write its diagnostic log: {0}", error.Message);
                }
            }
        }

        private static string Redact(string text) => Regex.Replace(text,
            """(?i)(\b(?:code|session|token|ticket)=)[^&\s""'<>]+""", "$1[redacted]");

        private sealed class FileLogger(RollingFileLoggerProvider owner, string category) : ILogger
        {
            public IDisposable? BeginScope<TState>(TState state) where TState : notnull => NullScope.Instance;
            public bool IsEnabled(LogLevel logLevel) => logLevel != LogLevel.None;
            public void Log<TState>(LogLevel logLevel, EventId eventId, TState state, Exception? exception,
                Func<TState, Exception?, string> formatter)
            {
                if (!IsEnabled(logLevel)) return;
                owner.Write(category, logLevel, eventId, formatter(state, exception), exception);
            }
        }

        private sealed record LogEntry(string Timestamp, string Level, string Category, int EventId, string Message, string? Exception);
        private sealed class NullScope : IDisposable
        {
            public static NullScope Instance { get; } = new();
            public void Dispose() { }
        }
    }

    private sealed class NullLoggerFactory : ILoggerFactory
    {
        public static NullLoggerFactory Instance { get; } = new();
        public void AddProvider(ILoggerProvider provider) { }
        public ILogger CreateLogger(string categoryName) => NullLogger.Instance;
        public void Dispose() { }
    }

    private sealed class NullLogger : ILogger
    {
        public static NullLogger Instance { get; } = new();
        public IDisposable? BeginScope<TState>(TState state) where TState : notnull => null;
        public bool IsEnabled(LogLevel logLevel) => false;
        public void Log<TState>(LogLevel logLevel, EventId eventId, TState state, Exception? exception, Func<TState, Exception?, string> formatter) { }
    }
}
