// TransferHost serves QR assets in production. The local HTTP verification only
// exercises transfer routes, so keep that unused endpoint dependency stubbed.
namespace QRCoder;

public sealed class QRCodeGenerator : IDisposable
{
    public enum ECCLevel { Q }
    public QRCodeData CreateQrCode(string text, ECCLevel level) => new();
    public void Dispose() { }
}

public sealed class QRCodeData : IDisposable
{
    public void Dispose() { }
}

public sealed class PngByteQRCode
{
    public PngByteQRCode(QRCodeData data) { _ = data; }
    public byte[] GetGraphic(int pixelsPerModule) => [];
}
