using System.Net.Http.Json;
using System.Text.Json;

namespace Nearlink.Native;

/// <summary>Connects to an approved Nearlink computer and transfers directly over the LAN.</summary>
public sealed class RemoteDesktopSession : IAsyncDisposable
{
    private static readonly JsonSerializerOptions JsonOptions = new(JsonSerializerDefaults.Web);
    private readonly HttpClient _http;
    private readonly string _token;
    private readonly string _fingerprint;
    private readonly bool _allowInsecureForTesting;
    private readonly string _deviceId;
    private string _name;
    private string _baseUrl;
    private readonly object _routeChangeLock = new();
    private CancellationTokenSource _routeChanged = new();
    private readonly DesktopSyncClient _sync;

    public string DeviceId { get; }
    public string Name { get; }
    public string BaseUrl => Volatile.Read(ref _baseUrl);
    public event Action<TransferHost.ServerEvent>? EventReceived;
    public event Action<string>? StatusChanged;

    public RemoteDesktopSession(string deviceId, string name, string baseUrl, string token, string localDeviceId, string localName,
        string fingerprint = "", bool allowInsecureForTesting = false)
    {
        if (!allowInsecureForTesting && (!Uri.TryCreate(baseUrl, UriKind.Absolute, out var secureBase) ||
            secureBase.Scheme != Uri.UriSchemeHttps || fingerprint.Length != 64 || !fingerprint.All(Uri.IsHexDigit)))
            throw new InvalidOperationException("远程设备会话必须使用已配对指纹校验的 HTTPS 端点");
        DeviceId = deviceId;
        Name = name;
        _baseUrl = baseUrl.TrimEnd('/');
        _token = token;
        _fingerprint = fingerprint;
        _allowInsecureForTesting = allowInsecureForTesting;
        _deviceId = localDeviceId;
        _name = localName;
        var handler = new HttpClientHandler
        {
            ServerCertificateCustomValidationCallback = (_, certificate, _, _) =>
                CertificatePin.Matches(certificate, _fingerprint)
        };
        _http = new HttpClient(handler) { Timeout = Timeout.InfiniteTimeSpan };
        _sync = new DesktopSyncClient(BaseUrl, token, localDeviceId, localName, _fingerprint, allowInsecureForTesting);
        _sync.EventReceived += message => EventReceived?.Invoke(message);
        _sync.StatusChanged += status => StatusChanged?.Invoke(status);
    }

    public void Start() => _sync.Start();

    public void UpdateBaseUrl(string baseUrl)
    {
        baseUrl = baseUrl.TrimEnd('/');
        if (!_allowInsecureForTesting && (!Uri.TryCreate(baseUrl, UriKind.Absolute, out var secureBase) || secureBase.Scheme != Uri.UriSchemeHttps))
            throw new InvalidOperationException("远程设备会话只允许 HTTPS 端点");
        if (string.Equals(BaseUrl, baseUrl, StringComparison.Ordinal)) return;
        Volatile.Write(ref _baseUrl, baseUrl);
        CancellationTokenSource previous;
        lock (_routeChangeLock)
        {
            previous = _routeChanged;
            _routeChanged = new CancellationTokenSource();
        }
        previous.Cancel();
        previous.Dispose();
        _sync.UpdateBaseUrl(baseUrl);
    }

    private CancellationToken CaptureRouteChangeToken()
    {
        lock (_routeChangeLock) return _routeChanged.Token;
    }

    private string BuildUrl(string path) => $"{BaseUrl}{path}";

    public async Task UpdateLocalDeviceNameAsync(string name)
    {
        _name = name;
        await _sync.UpdateDeviceNameAsync(name);
    }

    public async Task<IReadOnlyList<TransferStore.Entry>> GetHistoryAsync(CancellationToken cancellationToken = default)
    {
        var url = BuildUrl($"/api/history?code={Uri.EscapeDataString(_token)}");
        return await _http.GetFromJsonAsync<List<TransferStore.Entry>>(url, JsonOptions, cancellationToken) ?? [];
    }

    public async Task SendMessageAsync(string text, CancellationToken cancellationToken = default)
    {
        var url = BuildUrl($"/api/message?code={Uri.EscapeDataString(_token)}&from={Uri.EscapeDataString(_name)}&fromId={Uri.EscapeDataString(_deviceId)}&session={Uri.EscapeDataString(_deviceId)}");
        using var response = await _http.PostAsJsonAsync(url, new MessageRequest(text), JsonOptions, cancellationToken);
        response.EnsureSuccessStatusCode();
    }

    public async Task UploadFileAsync(string path, IProgress<double>? progress = null, CancellationToken cancellationToken = default)
    {
        string UploadUrl() => BuildUrl($"/api/upload?code={Uri.EscapeDataString(_token)}&from={Uri.EscapeDataString(_name)}&session={Uri.EscapeDataString(_deviceId)}");
        await ReliableTransfer.UploadFileAsync(_http, path, UploadUrl, $"remote-device:{DeviceId}", progress,
            cancellationToken, CaptureRouteChangeToken);
    }

    public Uri GetPreviewUri(string id) => new($"{BaseUrl}/api/preview/{Uri.EscapeDataString(id)}?code={Uri.EscapeDataString(_token)}");

    public async Task DownloadFileAsync(string id, string name, string destination, CancellationToken cancellationToken = default)
    {
        string FileUrl() => BuildUrl($"/api/file/{Uri.EscapeDataString(id)}?code={Uri.EscapeDataString(_token)}&name={Uri.EscapeDataString(name)}");
        var legacyUrl = FileUrl();
        await ReliableTransfer.DownloadFileAsync(_http, FileUrl, $"remote-device:{DeviceId}\n{id}\n{name}", legacyUrl,
            destination, cancellationToken: cancellationToken, routeChangeTokenProvider: CaptureRouteChangeToken);
    }

    public async ValueTask DisposeAsync()
    {
        await _sync.DisposeAsync();
        lock (_routeChangeLock) _routeChanged.Cancel();
        _http.Dispose();
    }

    private sealed record MessageRequest(string Text);

}
