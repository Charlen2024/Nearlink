using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Logging.Abstractions;

namespace Nearlink.Native;

internal static class NearlinkLog
{
    public static ILogger CreateLogger(string categoryName) => NullLoggerFactory.Instance.CreateLogger(categoryName);
    public static ILogger<T> CreateLogger<T>() => NullLogger<T>.Instance;
    public static void Configure(ILoggingBuilder builder) => builder.ClearProviders();
}
