ClamAV Integration
==================

Robin can be configured to scan emails for viruses using ClamAV.

Configuration
-------------

ClamAV integration is configured in the `cfg/clamav.json5` file.

Here is an example `clamav.json5` file:

```json5
{
    enabled: false,
    host: "localhost",
    port: 3310,

    // Total scan timeout in seconds, including blocked upload and response
    timeout: 30,

    // Action to take when a virus is found
    // "reject" - Reject the email with a 5xx error
    // "discard" - Accept the email and discard it
    // "tag" - Accept the email and add an X-Scanner-ClamAV header
    onVirus: "reject",

    // Action to take if ClamAV is unavailable or a scan fails
    // "continue" - Continue without a ClamAV verdict
    // "defer" - Temporarily reject the message (default)
    // "reject" - Permanently reject the message
    onFailure: "defer"
}
```

### Options

- **enabled**: A boolean to enable or disable ClamAV scanning. Defaults to `false`.
- **scanAttachments**: A boolean to enable or disable individual attachment scanning. Defaults to `false`.
- **scanAttachmentsTimeout**: Total time in seconds allowed for scanning one message's attachments, counted from the end of the whole-message scan. Empty attachments are not scanned. When the time runs out before every attachment is scanned, `onFailure` applies. Defaults to `120`; a value of zero or less refuses startup and a reload.
- **host**: The hostname or IP address of the ClamAV daemon. Defaults to `localhost`. When the name resolves to several addresses, such as a Compose service with replicas or a Kubernetes headless service, scans go to each address in turn and move to the next one when an address does not accept the connection. A scan the daemon drops, closing the connection before its verdict or replying with a protocol error as one that is restarted does, is sent once more from the start, at another address when there is one, within the same `timeout`. A daemon that crashes on the content itself looks the same, so that content reaches a second daemon too: a restart is the common case, and a sender can send the content twice anyway. An address whose connection or scan timed out, such as a daemon that accepts connections but no longer answers, is tried last for a minute. One that ran out of time only because other addresses had used most of the `timeout`, as the second scan of content another daemon dropped late can, is not. Each address that does not accept connections or drops scans is logged once an hour, not for every scan.
- **port**: The port number of the ClamAV daemon. Defaults to `3310`.
- **timeout**: Positive total scan timeout in seconds, including the host name lookup, connection, blocked socket upload and response. The name is looked up once for each scan, and a scan sent again uses the same addresses. Defaults to `30`.
- **onVirus**: The action to take when a virus is found.
  - `reject`: Reject the email with a `550` virus-detection error. This is the default.
  - `discard`: Accept the email but silently discard it, stopping further storage, mailbox delivery, bots, relay, RAW webhooks and proxy DATA forwarding and removing the buffered message.
  - `tag`: Accept and deliver the email with an `X-Scanner-ClamAV` header, for analyse-only deployments such as archiving. See [Tagging](#tagging).
- **onFailure**: The action when ClamAV is unavailable or cannot complete a scan. Defaults to `defer`; `continue` records the failure and continues without a ClamAV verdict, while `reject` returns a permanent `550`.

Scanner unavailability, timeouts and invalid, truncated or error responses
follow `onFailure`; the default temporary SMTP `451` is fail-closed. Use
`continue` only when ClamAV is optional for that mail flow: Robin records the
failed scan in its scanner results and audit log and proceeds without treating
the message as virus-free. An unsupported `onVirus` action still fails rather
than delivering infected mail. Programmatic scan methods throw
`UncheckedIOException` for scan failures; file-read failures can also throw
`IOException`. Failed and clean scans clear previous virus findings.

### Tagging

With `onVirus: "tag"` every scanned message is accepted and Robin prepends one
`X-Scanner-ClamAV` header, replacing any copy supplied by the sender:

| Value | Meaning |
|---|---|
| `clean` | Every scanned part was clean. |
| `infected; signatures=Eicar-Test-Signature` | A virus was found. Lists up to ten comma-separated signature names; characters outside `A-Za-z0-9._:-` become `_`. |
| `failed` | The scan failed and `onFailure` is `continue`, so there is no verdict. |

Scanning continues after a detection, so the header and scanner results
list every infected part. Tagged detections do not count towards the virus
rejection metric. With `onFailure` set to `defer` or `reject` a failed scan
still refuses the message, so no `failed` tag is written. With `reject` or
`discard` Robin neither writes nor removes `X-Scanner-ClamAV`, so trust the
header only where `onVirus` is `tag`.

Programmatic Usage
------------------

The `ClamAVClient` class provides a simple way to interact with the ClamAV daemon.

### Creating a Client

You can create a `ClamAVClient` instance with the default constructor, which uses `localhost:3310`.

```java
ClamAVClient clamAVClient = new ClamAVClient();
```

Or you can specify the host and port.

```java
ClamAVClient clamAVClient = new ClamAVClient("clamav.example.com", 3310);
```

Use `new ClamAVClient(host, port, timeoutSeconds)` to override the 30-second
scan deadline. The deadline applies to scans, not the diagnostic ping/version
methods.

### Scanning

The client can scan files, byte arrays, and input streams.

#### Scanning a File

```java
File file = new File("/path/to/email.eml");
boolean infected = clamAVClient.isInfected(file);

if (infected) {
    System.out.println("Viruses found: " + clamAVClient.getViruses());
}
```

#### Scanning a Byte Array

```java
byte[] data = ...;
ScanResult result = clamAVClient.scanBytes(data);

if (result instanceof ScanResult.VirusFound) {
    System.out.println("Viruses found: " + ((ScanResult.VirusFound) result).getFoundViruses());
}
```

#### Scanning an Input Stream

```java
InputStream inputStream = ...;
ScanResult result = clamAVClient.scanStream(inputStream);

if (result instanceof ScanResult.VirusFound) {
    System.out.println("Viruses found: " + ((ScanResult.VirusFound) result).getFoundViruses());
}
```
