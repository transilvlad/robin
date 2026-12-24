# SMTP MTA Strict Transport Security (MTA-STS)

<img align="right" width="200" height="200" src="../../img/mta-sts.png" alt="MTA-STS">

The Java library retrieves MTA-STS policies and TLS reporting (TLSRPT) records. Use it through the Robin CLI or integrate it into a Java application.

## Best practices

For production, supply an `X509TrustManager` with revocation checks and a persistent policy cache. The abstract `PolicyCache` provides an integration point for your cache implementation.

Two strict checks are disabled by default for interoperability. Some policy servers omit the `text/plain` content type or return another value. The policy grammar also allows both LF and CRLF line endings.

## Usage

- [Library usage](lib.md)
- [CLI usage](../../user/cli.md)

## RFC excerpts

- [MTA-STS](mta-sts.md)
- [TLSRPT](tlsrpt.md)
