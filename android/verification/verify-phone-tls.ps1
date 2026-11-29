param(
    [string]$HostAddress = "192.168.1.181",
    [int]$Port = 51463
)

$tcp = [System.Net.Sockets.TcpClient]::new()
$ssl = $null
try {
    $tcp.Connect($HostAddress, $Port)
    $validateAnyCertificate = [System.Net.Security.RemoteCertificateValidationCallback] {
        param($sender, $certificate, $chain, $policyErrors)
        return $true
    }
    $ssl = [System.Net.Security.SslStream]::new($tcp.GetStream(), $false, $validateAnyCertificate)
    $ssl.AuthenticateAsClient($HostAddress)
    Write-Output "TLS handshake succeeded: $($ssl.SslProtocol)"
}
catch {
    [Console]::Error.WriteLine("TLS handshake failed: $($_.Exception.GetBaseException().Message)")
    exit 1
}
finally {
    if ($null -ne $ssl) { $ssl.Dispose() }
    $tcp.Dispose()
}
