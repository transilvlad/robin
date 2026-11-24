# Scanner Protocol

This protocol defines an HTTP interface for external message scanners.
Robin's [inline scanner processor](external-scanners.md) implements submission
and recipient-scoped policy. The asynchronous operations below are part of the
protocol but Robin does not use them yet. The
[JSON Schema](../../src/main/resources/schema/scanner.schema.json) defines the
body structures; the `request` and `response` definitions apply to their
respective operations. The transport and semantic rules below also apply.

The scanner reports an assessment and a recommended action. The mail server
owns scanner ordering, policy, and delivery decisions. A scanner cannot direct
delivery or change the SMTP envelope.

## Transport

Configure a scanner's base URL and credential on the mail server. The URL may
include a path prefix; append the paths below to that prefix. Use HTTPS with
certificate and hostname verification. Authenticate requests with
`Authorization: Bearer <token>`; mutual TLS may also be required. Restrict
network access to authorized clients.

| Method | Path | Purpose |
| --- | --- | --- |
| POST | `/v1/scan` | Submit a message and its trusted context |
| GET | `/v1/scan/{request_id}` | Retrieve an asynchronous request's state or result |

Requests and responses use UTF-8 `application/json`. The client constructs the
status URL from its configured base URL and the request ID; it must not follow
scanner-provided URLs or redirects. Request IDs and results are scoped to the
authenticated client. A client must not be able to retrieve another client's
requests.

## Request

```json
{
  "request_id": "123e4567-e89b-42d3-a456-426614174000",
  "mode": "async",
  "message": {
    "id": "9d57d2f3b71544c39414bdd01ec5ef64",
    "mime_base64": "RnJvbTogc2VuZGVyQGV4YW1wbGUubmV0DQpUbzogcmVjaXBpZW50QGV4YW1wbGUub3JnDQpTdWJqZWN0OiBFeGFtcGxlDQoNCkV4YW1wbGUgbWVzc2FnZS4NCg=="
  },
  "envelope": {
    "mail_from": "sender@example.net",
    "recipients": ["recipient@example.org"],
    "direction": "inbound"
  },
  "connection": {
    "client_ip": "192.0.2.10",
    "tls": true
  },
  "policy": {
    "scope": "example.org",
    "profile": "standard"
  },
  "previous_results": [
    {
      "stage_id": "basic",
      "state": "completed",
      "result": {
        "verdict": "no_finding",
        "recommendation": "none"
      }
    }
  ]
}
```

| Field | Meaning |
| --- | --- |
| `request_id` | Random, lowercase UUIDv4 identifying one scan attempt. It is not a MIME `Message-ID`. |
| `mode` | `inline` requires a terminal response to the POST; `async` permits a queued response. |
| `message.id` | Opaque mail-server-generated identifier for the envelope, stable across scanner stages. |
| `message.mime_base64` | Canonical padded Base64 of the original message bytes, without whitespace. Do not truncate or reserialize the message. |
| `envelope.mail_from` | SMTP reverse path without brackets; an empty string represents the null reverse path. |
| `envelope.recipients` | Envelope recipients in the policy scope for this request, without brackets. |
| `envelope.direction` | The mail server's `inbound` or `outbound` classification. |
| `connection` | Optional SMTP peer IP, TLS state and authenticated user. Omit a field when it is unknown; `tls` describes the SMTP connection, not the scanner connection. |
| `policy.scope` | Opaque policy scope selected by the mail server. |
| `policy.profile` | Optional scanner profile selected by the mail server. |
| `previous_results` | Policy-permitted results from earlier stages, in execution order; use an empty array when none are shared. |

The mail server supplies envelope, connection and policy fields from its own
session and configuration, not from message headers. `authenticated_user` is
present only after successful SMTP authentication. `client_ip`, when present,
is an IPv4 or IPv6 address obtained from the connection or a configured trusted
proxy. Message-supplied headers remain untrusted claims. Never send SMTP
passwords or scanner credentials in the JSON body. The reverse path is what the
SMTP client claimed and does not identify the sender; TLS and an authenticated
user do not by themselves show that it matches the message sender.

The message bytes are the received message after SMTP DATA de-stuffing or BDAT
assembly, without SMTP framing and before scanner-proposed changes. A local
receipt header may already be present. All stages for an envelope use the same
original bytes.

One result applies to all envelope recipients in the request. Split recipients
into separate requests when their policies or required outcomes differ. Limiting
the envelope recipients does not remove addresses or other information from the
MIME itself; the full message must be authorized for disclosure to the scanner.

Previous results are optional to share. A `completed` entry contains a result;
a `failed` entry has no result. Stage IDs are unique within the array. An
empty array does not establish that no earlier scan ran. Scanners must validate
the IP address and stage ID uniqueness as well as the schema, and use previous
results only as context.

The scanner must reject invalid Base64, unsupported modes, oversized messages,
and invalid bodies without producing a verdict. Limits are configured by the
operator and scanner; a message must not be silently truncated to fit them.

## Responses

The scanner echoes `request_id` in every successful response. `expires_at` is
an integer number of seconds since the Unix epoch in UTC. An inline terminal
response must not be used at or after this time. Inline scanners need not retain
request state or support retrieval. For asynchronous requests it is the earliest
time the retained request state and result may be removed.

An accepted asynchronous request returns HTTP `202` with `queued` or `running`:

```json
{
  "request_id": "123e4567-e89b-42d3-a456-426614174000",
  "state": "queued",
  "expires_at": 1893456000
}
```

A terminal response has state `completed` and a result:

```json
{
  "request_id": "123e4567-e89b-42d3-a456-426614174000",
  "state": "completed",
  "expires_at": 1893456000,
  "result": {
    "verdict": "suspicious",
    "recommendation": "quarantine",
    "confidence": 0.87,
    "labels": ["sender_mismatch"],
    "reasons": ["The message claims a different sender."],
    "headers": [
      {"name": "X-Scanner-Result", "value": "suspicious"}
    ]
  }
}
```

A scan that cannot produce a result has state `failed`, which never counts as a
clean verdict:

```json
{
  "request_id": "123e4567-e89b-42d3-a456-426614174000",
  "state": "failed",
  "expires_at": 1893456000,
  "error": {
    "code": "scanner_unavailable",
    "retryable": true
  }
}
```

The POST returns HTTP `200` for a terminal `completed` or `failed` response.
It may return `202` only for `async` mode. The GET returns HTTP `200` for any
of the four states. Poll with a bounded interval and respect `Retry-After` when
provided. An HTTP success, `queued` state or `failed` state is not a verdict.

| HTTP status | Meaning |
| --- | --- |
| `400` | Malformed or invalid request |
| `401`, `403` | Authentication or authorization failure |
| `404`, `410` | Request unknown or expired |
| `409` | Request ID reused with a different body |
| `413` | Request or message exceeds the scanner's limit |
| `422` | Requested mode or profile is unsupported |
| `429`, `503` | Scanner is temporarily unable to accept the request |
| Other `4xx` or `5xx` | Request failed; no verdict is implied |

An unexpected status, malformed response, mismatched request ID, unknown field
or unknown enum value is a protocol failure. A new protocol version is needed
for incompatible body or enum changes.

## Idempotency and retention

Create a new request ID for each scanner stage, recipient group and deliberate
scan attempt. Inline requests are not retried automatically: an uncertain
response is a failure, and a subsequent SMTP transaction is a new scan with a
new ID. Inline scanners are not required to retain results or deduplicate
requests; an explicit retry can duplicate work.

For asynchronous requests, retry an uncertain POST with the same ID and
byte-identical JSON body. Within the retention period, a scanner must associate
retries with the existing request for the same authenticated client and ID,
and return `409` if the body differs. Concurrent retries must not start another
scan. A retry that succeeds returns the current state. A terminal result must
not change.

Before returning `202`, the scanner must durably retain the request identity,
body fingerprint and everything needed to complete the scan. State and terminal
results must survive scanner restarts. A scanner must retain idempotency state
for at least one hour after admission and one hour after reaching a terminal
state, whichever is later. It must not expire a nonterminal request or move an
advertised `expires_at` backwards.

For work that must survive a restart, the mail server must persist the request
ID and enough immutable input to reproduce the same body before sending it.
Recovery uses that ID to retrieve or retry the existing request.

After an explicit terminal failure, a policy may start a new attempt with a new
ID. The `retryable` flag indicates whether another attempt may be useful; it
does not authorize one. Once retention has expired, a missing result is a
failure or unknown outcome and never a clean result. A new attempt after expiry can
duplicate work and is subject to policy.

## Result and policy

`verdict` is `no_finding`, `suspicious`, `malicious` or `inconclusive`.
`no_finding` means only that this scanner found nothing; it does not show that
a message is safe. `inconclusive`, failures and timeouts must remain
distinguishable from `no_finding`, even when policy permits delivery after a
failure. `confidence`, when present, is between zero and one and is
scanner-specific; scores from different scanners are not necessarily
comparable.

`recommendation` is one of:

| Value | Meaning |
| --- | --- |
| `none` | No delivery action recommended |
| `tag` | Annotate the message or its recorded result |
| `hold` | Hold the message for a policy decision |
| `quarantine` | Keep the message in a quarantine store |
| `defer` | Temporarily defer acceptance or delivery |
| `reject` | Reject the message, subject to the delivery phase and policy |

Labels and reasons are descriptions written by the scanner and are treated as
data only.
Suggested headers contain single-line printable ASCII values. The mail server
must validate them and apply only policy-allowed header names; it must not
allow a scanner to forge authentication, routing or sender headers. Escape
scanner-provided text when displaying or logging it.

Policy determines the scanner order, conditions for continuing or stopping,
permitted actions and headers, timeouts, and handling of failures or
inconclusive results. Policies can run a later scanner when an earlier one has
no finding, or stop when an earlier result warrants a hold or rejection.
Observe mode records results without affecting delivery. Enforce mode applies
only actions permitted by the applicable recipient and direction policy.

An inline scan can influence the SMTP response only before the final acceptance
response. An asynchronous enforcement scan requires a durable hold of the
message, recipients and scan state before acceptance, with recovery after a
restart. Do not use asynchronous enforcement if that hold cannot be guaranteed.
Bind results to the active request and recipient group; a late result from an
earlier attempt must not override a decision already made. Applying a repeated
terminal response must not repeat the delivery action.
After acceptance, a scanner cannot cause an SMTP rejection of the completed
transaction: policy must explicitly map a recommendation to an available
post-acceptance action. Do not silently discard mail or automatically bounce
to an unverified sender.

The request contains sensitive message and identity data. Limit access and
retention, avoid logging MIME or credentials, and remove message content when
it is no longer needed for the scan.
