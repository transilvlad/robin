HashiCorp Vault Integration
============================

Overview
--------

This guide provides detailed instructions on how to integrate HashiCorp Vault secrets management.
The Vault integration allows to securely fetch secrets like passwords, API keys, and certificates from a centralized Vault server
instead of storing them in configuration files.

Configuration
-------------

Vault configuration is stored in a separate `vault.json5` file in your configuration directory.
The file is automatically loaded when needed by the application:

```json5
{
  // Enable or disable Vault integration (default: false).
  enabled: false,

  // Vault server address (e.g., "https://vault.example.com:8200").
  address: "https://vault.example.com:8200",

  // Vault authentication token or path to token file.
  token: "",

  // Vault namespace (optional, for Vault Enterprise).
  namespace: "",

  // Skip TLS certificate verification (use only in development).
  skipTlsVerification: false,

  // Connection timeout in seconds (default: 30).
  connectTimeout: 30,

  // Read timeout in seconds (default: 30).
  readTimeout: 30,

  // Write timeout in seconds (default: 30).
  writeTimeout: 30
}
```

### Configuration Options Explained

- **`enabled`**: Set to `true` to enable Vault integration.
- **`address`**: Your Vault server URL (must include protocol and port).
- **`token`**: Either the Vault token directly or a path to a file containing the token.
- **`namespace`**: (Optional) For Vault Enterprise multi-tenancy.
- **`skipTlsVerification`**: Set to `true` only in development environments to skip TLS verification.
- **`connectTimeout`**, **`readTimeout`**, **`writeTimeout`**: Timeout values in seconds for different operations.

## Using Secrets

Name a secret as `{$vault.<path>.<key>}`. The last part is the key, and the parts before it, `vault` included,
are the path beneath the `secret/data/` of a KV version 2 engine mounted as `secret`:

| Reference | Path | Key |
| --- | --- | --- |
| `{$vault.keystore.password}` | `secret/data/vault/keystore` | `password` |
| `{$vault.robin.api.token}` | `secret/data/vault/robin/api` | `token` |

```bash
vault kv put secret/vault/robin/api token=...
```

A reference can be part of a value, as in `"admin:{$vault.robin.api.password}"`. It works in these settings:

- `service` and `api` in `server.json5`: their own values, such as `authValue`.
- `webhooks.json5`: `authValue` and `headers`.
- `bots.json5`: the authentication value and headers of a bot's endpoint.
- `prometheus.json5`: labels, headers and authentication.
- `proxy.json5`: `authUsername` and `authPassword`.

Other settings, such as database passwords, are read before Vault is, so use `{$secret:NAME}` for them, with a
file that Vault Agent can write. References in messages, test cases or API requests are never looked up, whatever variables they define.

Secrets are fetched when first needed and kept in memory until Robin restarts. While Vault is enabled, a
secret it does not give is an error, logged with its name, and the reference is never used in its place:
Robin does not start without a secret of `service` or `api`, a webhook call or bot report fails, metrics are not sent, and
a proxied recipient is refused with a temporary error. The same holds when Vault is enabled but its settings in
`vault.json5` cannot be used, which is logged at startup, and while Vault cannot be reached. This is intended:
with `service` or `api` naming a Vault secret, Robin only starts once Vault gives it, so start Vault first and
let the service manager restart Robin until it does.

Line breaks at the end of a secret, as in one written from a file, are removed. A secret that is still not
valid in an HTTP header fails the call, and the log names only the header.

## Security Best Practices

### 1. Token Management

**Store tokens in files, not in configuration:**

```json5
{
  enabled: true,
  address: "https://vault.example.com:8200",
  token: "/usr/local/robin/secrets/vault-token",  // File path.
  // ...
}
```

Create the token file:
```bash
echo "s.your-vault-token-here" > /usr/local/robin/secrets/vault-token
chmod 600 /usr/local/robin/secrets/vault-token
```

### 2. TLS Configuration

**Never disable TLS verification in production:**

```json5
vault: {
  enabled: true,
  skipTlsVerification: false,  // ALWAYS false in production.
  // ...
}
```

### 3. Token Rotation

Implement token rotation by:
1. Using Vault's renewable tokens
2. Periodically updating the token file
3. Restarting the application, as the token is read at startup

### 4. Least Privilege

Configure Vault policies to grant minimal required permissions:

```hcl
# Example Vault policy for Robin
path "secret/data/vault/*" {
  capabilities = ["read"]
}

path "secret/metadata/vault/*" {
  capabilities = ["list"]
}
```
