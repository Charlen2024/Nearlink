using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;

namespace Nearlink.Native;

internal static class CertificatePin
{
    public static bool Matches(X509Certificate? certificate, string? expectedFingerprint)
    {
        if (certificate is null || string.IsNullOrWhiteSpace(expectedFingerprint)) return false;
        var expected = expectedFingerprint.Replace(":", "", StringComparison.Ordinal).Trim();
        if (expected.Length != 64 || !expected.All(Uri.IsHexDigit)) return false;
        var actual = Convert.ToHexString(SHA256.HashData(certificate.GetRawCertData()));
        return CryptographicOperations.FixedTimeEquals(
            Convert.FromHexString(actual), Convert.FromHexString(expected));
    }
}
