# IMAP helper (ImapClient)

This document describes `ImapClient`, a small Jakarta Mail based helper included in the project under `com.mimecast.robin.imap`.

Purpose
-------
`ImapClient` is a lightweight convenience wrapper used by tests and utilities to connect to an IMAP server,
open a folder (defaults to `INBOX`) and fetch messages. It is intentionally small and focused for testing and automation use-cases.

Dependencies
------------
The project already includes Jakarta Mail dependencies. If you want to use `ImapClient` in another project,
add the following Maven dependency (example):

```xml
<dependency>
  <groupId>com.sun.mail</groupId>
  <artifactId>jakarta.mail</artifactId>
  <version>${jakarta.version}</version>
</dependency>
```

(The project itself also includes `javax.mail:javax.mail-api` for compatibility.)

Quick usage
-----------
The class implements `AutoCloseable` and is intended to be used in a try-with-resources block.

### Available methods

| Method | Description |
|--------|-------------|
| `List<Message> fetchEmails()` | Returns all messages in the configured folder (read-only). Returns an empty list on error. |
| `Message fetchEmailByMessageId(String messageId)` | Finds a message by Message-ID using IMAP SEARCH with linear scan fallback. |
| `Message fetchEmailByHeader(String header, String messageId)` | Finds a message whose header, such as In-Reply-To, contains the Message-ID. |
| `List<Message> fetchEmailsByHeader(String header, String messageId)` | Finds every such message, for example each copy of one delivered twice. |
| `Message searchByMessageId(String messageId)` | Server-side IMAP SEARCH by Message-ID header. More efficient for large mailboxes. |
| `boolean deleteMessage(Message message)` | Deletes a single message from the mailbox. |
| `int deleteMessages(List<Message> messages)` | Deletes messages from one folder together. Returns how many were deleted. |
| `int purgeFolder()` | Deletes all messages in the configured folder. Returns count or -1 on error. |
| `List<MimePart> extractMimeParts(Message message)` | Extracts MIME parts using the built-in EmailParser. Caller must close returned FileMimeParts. |
| `List<PartDescriptor> extractParts(Message message)` | Extracts MIME parts as PartDescriptor records with headers, body, hashes, and size. |

### Basic example

```java
import com.mimecast.robin.imap.ImapClient;
import jakarta.mail.Message;

try (ImapClient client = new ImapClient("imap.example.com", 993, "user@example.com", "secret")) {
    // Fetch all messages
    List<Message> messages = client.fetchEmails();
    for (Message m : messages) {
        System.out.println("Subject: " + m.getSubject());
    }

    // Find an email by Message-ID (uses SEARCH then falls back to linear scan)
    Message found = client.fetchEmailByMessageId("<abc@example.com>");
    if (found != null) {
        System.out.println("Found: " + found.getSubject());
    }
}
```

### Message deletion example

```java
try (ImapClient client = new ImapClient("imap.example.com", 993, "user@example.com", "secret")) {
    Message found = client.fetchEmailByMessageId("<abc@example.com>");
    if (found != null) {
        // Delete this specific message
        boolean deleted = client.deleteMessage(found);
        System.out.println("Deleted: " + deleted);
    }

    // Or purge all messages in the folder
    int count = client.purgeFolder();
    System.out.println("Purged " + count + " messages");
}
```

### MIME part extraction example

```java
import com.mimecast.robin.imap.ImapClient.PartDescriptor;

try (ImapClient client = new ImapClient("imap.example.com", 993, "user@example.com", "secret")) {
    Message found = client.fetchEmailByMessageId("<abc@example.com>");
    if (found != null) {
        List<PartDescriptor> parts = client.extractParts(found);
        for (PartDescriptor part : parts) {
            String contentType = part.headers().get("Content-Type");
            System.out.println("Part: " + contentType);
            System.out.println("Size: " + part.size() + " bytes");
            System.out.println("SHA-256: " + part.hashes().get("sha256"));
            System.out.println("Body: " + part.body().substring(0, Math.min(100, part.body().length())));
        }
    }
}
```

Notes and tips
--------------
- Port 993 enables SSL for Jakarta Mail via the `mail.imap.ssl.enable` property.
  If you use a different port or STARTTLS, adjust the configuration accordingly.
- `fetchEmails()` opens the folder in read-only mode and returns a list converted from `Message[]`.
  If no messages are present an empty list is returned.
- `fetchEmailByMessageId(...)` first attempts an efficient server-side IMAP SEARCH, then falls back to
  a linear scan if the search returns no results. This handles servers with limited search support.
- `searchByMessageId(...)` performs only the server-side IMAP SEARCH without fallback.
- `deleteMessage(...)` reopens the folder in READ_WRITE mode if needed before marking and expunging.
- `purgeFolder()` deletes all messages in the configured folder - use with caution in production.
- `extractParts(...)` and `extractMimeParts(...)` use the built-in `EmailParser` to parse MIME structures,
  supporting Base64/Quoted-Printable decoding and SHA-1/SHA-256/MD5 hash calculation.
- Extraction serializes the supplied message to a temporary source, deleted before the call
  returns. It does not open a mailbox itself. Serialization/parsing/read errors are logged
  and return an empty list, not partial descriptors with failed bodies disguised as empty text.
- `extractParts(...)` owns and cleans its parser's temporary files before returning.
  Multipart wrappers retain header-only descriptors with empty body, zero size, and no
  hashes. Text uses usable declared charsets; binary descriptor strings retain platform-default
  decoding and are not a lossless binary API. Use sizes/hashes or raw parts for binary checks.
- `extractMimeParts(...)` transfers ownership. Returned file parts, including enclosed-message
  containers, remain readable independently of the client until the caller closes each one.
  Closing them deletes their parser-created temporary files; closing the client does not.
  Use `try/finally` and attempt all closes even if one fails. Multipart wrappers have no payload.
- Both methods retain the parser's flat list, including message containers before descendants.
  Match metadata rather than relying on old positional counts. Descriptor strings necessarily
  retain their total text in memory; extraction is not a constant-memory streaming API.

Limitations
-----------
- `ImapClient` is not a fully featured IMAP client: it doesn't support folder management or complex
  authentication mechanisms (e.g. OAuth2) out-of-the-box. It's intended for test and automation workflows.

IMAP External Assertions
------------------------
The `ImapExternalClient` uses `ImapClient` internally to verify email delivery as part of test assertions.
See `doc/testing/case-smtp.md` for configuration details.

### Assertion configuration example

```json5
{
  type: "imap",
  host: "imap.example.com",
  port: 993,
  user: "test@example.com",
  pass: "secret",
  folder: "INBOX",
  wait: 5,      // Initial wait before first check (seconds)
  delay: 10,    // Delay between retries (seconds)
  retry: 5,     // Maximum retry attempts
  delete: true, // Delete verified message after successful assertion
  // purge: true, // Alternative: delete ALL messages in folder (takes precedence over delete)
  matches: {
    // Message header patterns (regex)
    headers: [
      ["subject", "Test Email"],
      ["message-id", "<{$msgid}>"]
    ],
    // MIME part patterns (optional)
    parts: [
      {
        // Filter to specific part by its headers (optional)
        headers: [
          ["content-type", "text/plain"]
        ],
        // Assert against decoded body content (regex)
        body: [
          ["Hello, World"],
          ["Lorem ipsum"]
        ],
        // Assert against content hashes (optional, Base64-encoded)
        hashes: {
          sha256: "expected-base64-sha256-hash",
          md5: "expected-base64-md5-hash"
        }
      },
      {
        headers: [
          ["content-type", "text/html"]
        ],
        body: [
          ["<html>"],
          ["</html>"]
        ]
      }
    ]
  }
}
```

### Matching and retries

- Each `headers` group must match a single header line formatted as `Name: value`, so `["subject", "Test Email"]`
  checks the Subject header only. Anchor with `^` to avoid matching other headers, for example `["^subject: Test Email$"]`.
- A missing or mismatching message is retried within `wait`, `delay` and `retry`; the failure reason is reported when attempts are spent.
- The assertion must be configured on an envelope, since the message is looked up by that envelope's Message-ID.

### Absence

    {
      type: "imap",
      wait: 10,
      delay: 5,
      retry: 3,
      host: "imap.example.com",
      port: 993,
      user: "test@example.com",
      pass: "secret",
      absent: true
    }

`absent: true` fails if the message is found on any attempt, proving it was not delivered. It also fails when the
mailbox could not be read on the last attempt, as when the server is down, the login is refused or the folder does
not exist: a mailbox that was not looked in does not show the message absent.

### Copies

    {
      type: "imap",
      user: "test@example.com",
      pass: "secret",
      count: 1,
      matches: {
        headers: [["^subject: Test Email$"]]
      }
    }

`count: N` retries until exactly N copies are found and every one matches, and fails at once if more than N are
found, since copies do not go away by themselves. `count: 1` proves a message was delivered once and not twice.
A copy that arrives after the assertion passed is not seen, so wait long enough for a duplicate to have arrived.
`delete: true` deletes every copy. `count` cannot be combined with `absent`.

### Replies and bounces

    {
      type: "imap",
      user: "sender@example.com",
      pass: "secret",
      findBy: "In-Reply-To",
      matches: {
        headers: [["^subject: Delivery Status Notification"]]
      }
    }

`findBy` names the header that must contain the envelope's Message-ID (default `Message-ID`). Robin's delivery status
notifications carry the original Message-ID in `In-Reply-To` and `References`, so `findBy: "In-Reply-To"` in the
sender's mailbox finds the bounce for that envelope. It works with `absent: true` too.

### Cleanup options

- `delete: true` - Deletes only the verified message, or every copy with `count`, after successful assertion. Useful for test cleanup.
- `purge: true` - Deletes all messages in the folder after successful assertion. If both are set, `purge` takes precedence.
- Cleanup only runs on successful verification. Failed assertions preserve messages for debugging.

_Contributions are welcome via pull requests._
