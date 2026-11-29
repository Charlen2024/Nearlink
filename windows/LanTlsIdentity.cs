using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Runtime.Versioning;

namespace Nearlink.Native;

/// <summary>
/// Owns the stable TLS identity used by the LAN listener. The private key is
/// persisted in the current user's certificate store; peers pin the SHA-256
/// digest of the complete certificate during pairing.
/// </summary>
[SupportedOSPlatform("windows")]
internal sealed class LanTlsIdentity : IDisposable
{
    private readonly X509Certificate2 _certificate;

    private LanTlsIdentity(X509Certificate2 certificate)
    {
        _certificate = certificate;
        Fingerprint = Convert.ToHexString(SHA256.HashData(certificate.RawData));
    }

    public X509Certificate2 Certificate => _certificate;
    public string Fingerprint { get; }

    public static LanTlsIdentity LoadOrCreate(string deviceId)
    {
        var safeId = Sanitize(deviceId);
        var subject = $"CN=Nearlink-{safeId}";
        using var store = new X509Store(StoreName.My, StoreLocation.CurrentUser);
        store.Open(OpenFlags.ReadWrite);

        var existing = store.Certificates
            .Find(X509FindType.FindBySubjectDistinguishedName, subject, validOnly: false)
            .OfType<X509Certificate2>()
            .Where(certificate => certificate.HasPrivateKey && certificate.NotAfter > DateTime.UtcNow.AddDays(7))
            .OrderByDescending(certificate => certificate.NotAfter)
            .FirstOrDefault();
        if (existing is not null) return new LanTlsIdentity(new X509Certificate2(existing));

        var keyName = $"Nearlink-{safeId}";
        var provider = CngProvider.MicrosoftSoftwareKeyStorageProvider;
        var cngKey = CngKey.Exists(keyName, provider, CngKeyOpenOptions.UserKey)
            ? CngKey.Open(keyName, provider, CngKeyOpenOptions.UserKey)
            : CngKey.Create(CngAlgorithm.ECDsaP256, keyName, new CngKeyCreationParameters
            {
                Provider = provider,
                KeyCreationOptions = CngKeyCreationOptions.None,
                KeyUsage = CngKeyUsages.Signing
            });
        using var key = new ECDsaCng(cngKey);
        var request = new CertificateRequest(subject, key, HashAlgorithmName.SHA256);
        request.CertificateExtensions.Add(new X509BasicConstraintsExtension(false, false, 0, true));
        request.CertificateExtensions.Add(new X509KeyUsageExtension(X509KeyUsageFlags.DigitalSignature, true));
        var eku = new OidCollection { new("1.3.6.1.5.5.7.3.1") };
        request.CertificateExtensions.Add(new X509EnhancedKeyUsageExtension(eku, true));
        var san = new SubjectAlternativeNameBuilder();
        san.AddDnsName("localhost");
        san.AddIpAddress(System.Net.IPAddress.Loopback);
        request.CertificateExtensions.Add(san.Build());
        var certificate = request.CreateSelfSigned(DateTimeOffset.UtcNow.AddMinutes(-5), DateTimeOffset.UtcNow.AddYears(5));
        store.Add(certificate);
        return new LanTlsIdentity(new X509Certificate2(certificate));
    }

    private static string Sanitize(string value)
    {
        var clean = new string(value.Where(char.IsAsciiLetterOrDigit).Take(32).ToArray());
        return string.IsNullOrEmpty(clean) ? "device" : clean;
    }

    public void Dispose() => _certificate.Dispose();
}
