using System.Collections.Concurrent;
using System.Net.NetworkInformation;
using System.Net;
using System.Net.Sockets;
using System.Text.Json;
using Microsoft.Extensions.Logging;

namespace Nearlink.Native;

/// <summary>Advertises Nearlink computers on the local multicast domain without exposing pairing secrets.</summary>
public sealed class LanDiscoveryService : IAsyncDisposable
{
    private const int LegacyPort = 51462;
    private const int FallbackPort = 51622;
    private static readonly ILogger Logger = NearlinkLog.CreateLogger<LanDiscoveryService>();
    private static readonly IPAddress Group = IPAddress.Parse("239.255.42.99");
    private static readonly JsonSerializerOptions JsonOptions = new(JsonSerializerDefaults.Web);
    private readonly string _deviceId;
    private string _name;
    private readonly Func<string> _baseUrl;
    private readonly Func<string> _fingerprint;
    private readonly ConcurrentDictionary<string, NearbyComputer> _nearby = new(StringComparer.Ordinal);
    private readonly CancellationTokenSource _stop = new();
    private readonly SemaphoreSlim _networkChanged = new(0, 1);
    private UdpClient? _udp;
    private Task? _runTask;
    private string _lastPublishedSnapshot = "";

    public event Action<IReadOnlyList<NearbyComputer>>? DevicesChanged;

    public LanDiscoveryService(string deviceId, string name, Func<string> baseUrl, Func<string>? fingerprint = null)
    {
        _deviceId = deviceId;
        _name = name;
        _baseUrl = baseUrl;
        _fingerprint = fingerprint ?? (() => "");
    }

    public void Start()
    {
        if (_runTask is not null) return;
        DevicesChanged?.Invoke(Array.Empty<NearbyComputer>());
        NetworkChange.NetworkAddressChanged += OnNetworkAddressChanged;
        _runTask = RunAsync(_stop.Token);
    }

    public Task StartSearchAsync()
    {
        if (_udp is null || _stop.IsCancellationRequested) return Task.CompletedTask;
        _nearby.Clear();
        _lastPublishedSnapshot = "";
        PublishIfChanged();
        return Task.CompletedTask;
    }

    // The view stops showing scan progress separately. The socket remains a
    // passive LAN beacon monitor so paired sessions can recover after roaming.
    public Task StopSearchAsync() => Task.CompletedTask;

    public void SetDeviceName(string name)
    {
        _name = name;
        _lastPublishedSnapshot = "";
    }

    private async Task RunAsync(CancellationToken cancellationToken)
    {
        while (!cancellationToken.IsCancellationRequested)
        {
            UdpClient? udp = null;
            using var generation = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken);
            Task? receiver = null;
            Task? announcer = null;
            try
            {
                udp = CreateUdpClient();
                _udp = udp;
                Logger.LogInformation("LAN discovery listening on UDP {PrimaryPort}/{FallbackPort}", LegacyPort, FallbackPort);
                _nearby.Clear();
                _lastPublishedSnapshot = "";
                PublishIfChanged();
                // Keep listening after the visible scan. Network address changes
                // cancel this generation and recreate its multicast memberships.
                receiver = ReceiveLoopAsync(udp, generation.Token);
                announcer = AnnounceLoopAsync(udp, generation.Token);
                var networkSignal = _networkChanged.WaitAsync(generation.Token);
                var ended = await Task.WhenAny(receiver, announcer, networkSignal).ConfigureAwait(false);
                if (ended != networkSignal) await ended.ConfigureAwait(false);
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested) { break; }
            catch (Exception ex) when (!cancellationToken.IsCancellationRequested)
            {
                Logger.LogWarning(ex, "LAN discovery socket failed; will reopen");
            }
            finally
            {
                generation.Cancel();
                udp?.Dispose();
                if (ReferenceEquals(_udp, udp)) _udp = null;
                await ObserveStoppedTaskAsync(receiver).ConfigureAwait(false);
                await ObserveStoppedTaskAsync(announcer).ConfigureAwait(false);
            }
            if (!cancellationToken.IsCancellationRequested)
                try { await Task.Delay(TimeSpan.FromMilliseconds(750), cancellationToken).ConfigureAwait(false); }
                catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested) { break; }
        }
    }

    private UdpClient CreateUdpClient()
    {
        SocketException? lastBindError = null;
        foreach (var port in new[] { LegacyPort, FallbackPort })
        {
            var candidate = new UdpClient(AddressFamily.InterNetwork);
            try
            {
                candidate.Client.ExclusiveAddressUse = false;
                candidate.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                candidate.Client.Bind(new IPEndPoint(IPAddress.Any, port));
                candidate.JoinMulticastGroup(Group);
                candidate.MulticastLoopback = true;
                candidate.Ttl = 1;
                return candidate;
            }
            catch (SocketException ex)
            {
                lastBindError = ex;
                Logger.LogWarning(ex, "Unable to bind LAN discovery UDP port {Port}", port);
                candidate.Dispose();
            }
        }
        throw lastBindError ?? new SocketException((int)SocketError.AddressNotAvailable);
    }

    private async Task AnnounceLoopAsync(UdpClient udp, CancellationToken cancellationToken)
    {
        while (!cancellationToken.IsCancellationRequested)
        {
            try
            {
                var url = _baseUrl();
                if (Uri.TryCreate(url, UriKind.Absolute, out var uri) && uri.Host != "127.0.0.1")
                {
                    var payload = JsonSerializer.SerializeToUtf8Bytes(new Announcement("nearlink", _deviceId, _name, url, _fingerprint()), JsonOptions);
                    await udp.SendAsync(payload, new IPEndPoint(Group, LegacyPort), cancellationToken);
                    await udp.SendAsync(payload, new IPEndPoint(Group, FallbackPort), cancellationToken);
                }
                PruneExpired();
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested) { break; }
            catch (ObjectDisposedException) { break; }
            catch (SocketException) { }
            try { await Task.Delay(TimeSpan.FromSeconds(2), cancellationToken).ConfigureAwait(false); }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested) { break; }
        }
    }

    private async Task ReceiveLoopAsync(UdpClient udp, CancellationToken cancellationToken)
    {
        while (!cancellationToken.IsCancellationRequested)
        {
            try
            {
                var packet = await udp.ReceiveAsync(cancellationToken);
                var announcement = JsonSerializer.Deserialize<Announcement>(packet.Buffer, JsonOptions);
                if (announcement?.Service != "nearlink" || string.IsNullOrWhiteSpace(announcement.DeviceId) || announcement.DeviceId == _deviceId) continue;
                if (string.IsNullOrWhiteSpace(announcement.Name) || !Uri.TryCreate(announcement.BaseUrl, UriKind.Absolute, out var uri) || uri.Scheme is not ("http" or "https") || uri.Port is < 1 or > 65535) continue;
                if (uri.Scheme == "https" && (announcement.Fingerprint?.Length != 64 || !announcement.Fingerprint.All(Uri.IsHexDigit))) continue;
                var address = packet.RemoteEndPoint.Address;
                var host = uri.Host;
                if (IPAddress.TryParse(host, out var advertisedIp) && IPAddress.IsLoopback(advertisedIp)) continue;
                if (IPAddress.TryParse(host, out _) && IPAddress.IsLoopback(address)) continue;
                _nearby[announcement.DeviceId] = new NearbyComputer(announcement.DeviceId, announcement.Name, announcement.BaseUrl, DateTimeOffset.UtcNow, announcement.Fingerprint ?? "");
                PublishIfChanged();
            }
            catch (OperationCanceledException) when (cancellationToken.IsCancellationRequested) { break; }
            catch (ObjectDisposedException) { break; }
            catch (SocketException) when (cancellationToken.IsCancellationRequested) { break; }
            catch (SocketException) { await Task.Delay(250, cancellationToken).ContinueWith(_ => { }, TaskScheduler.Default); }
            catch (JsonException) { }
        }
    }

    private void OnNetworkAddressChanged(object? sender, EventArgs args)
    {
        Logger.LogInformation("Network address changed; restarting LAN discovery sockets");
        try { _networkChanged.Release(); } catch (SemaphoreFullException) { }
    }

    private static async Task ObserveStoppedTaskAsync(Task? task)
    {
        if (task is null) return;
        try { await task.ConfigureAwait(false); } catch (Exception) { }
    }

    private void PruneExpired()
    {
        var cutoff = DateTimeOffset.UtcNow - TimeSpan.FromSeconds(8);
        foreach (var (id, device) in _nearby)
            if (device.LastSeen < cutoff) _nearby.TryRemove(id, out _);
        PublishIfChanged();
    }

    private void PublishIfChanged()
    {
        var snapshot = _nearby.Values.OrderBy(device => device.Name, StringComparer.CurrentCultureIgnoreCase).ToArray();
        var signature = string.Join("|", snapshot.Select(device => $"{device.DeviceId}:{device.Name}:{device.BaseUrl}"));
        if (signature == _lastPublishedSnapshot) return;
        _lastPublishedSnapshot = signature;
        DevicesChanged?.Invoke(snapshot);
    }

    public async ValueTask DisposeAsync()
    {
        NetworkChange.NetworkAddressChanged -= OnNetworkAddressChanged;
        _stop.Cancel();
        _udp?.Dispose();
        if (_runTask is not null) try { await _runTask.ConfigureAwait(false); } catch (OperationCanceledException) { }
        _stop.Dispose();
        _networkChanged.Dispose();
    }

    private sealed record Announcement(string Service, string DeviceId, string Name, string BaseUrl, string? Fingerprint = null);
    public sealed record NearbyComputer(string DeviceId, string Name, string BaseUrl, DateTimeOffset LastSeen, string Fingerprint = "");
}
