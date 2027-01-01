# External Scanners

Robin runs Rspamd and ClamAV before the ordered HTTP scanner chain, and runs all
three before SMTP acceptance and delivery. A rejection, deferral or discard by
an earlier scanner stops the chain, so external scanners are not called. The
scanner interface is vendor-neutral; scanners supply assessments, while Robin
controls disclosure, escalation and delivery actions.

Configure `scanners.json5` beside `server.json5`, or supply a `scanners` object
inside the server configuration. Scanning is disabled by default. Rspamd and
ClamAV run first and have independent failure policies; external stages can
override their policy's failure behavior individually.

## Provider boundary

The default suite has no external scanner dependency. Any service implementing
[Robin's scanner protocol](scanner-protocol.md) can be configured; other APIs
need an adapter maintained with that provider's integration. Robin owns the
delivery policy, not the provider's detection logic or investigation UI.

Keep provider-specific containers, credentials, certificates and setup scripts
with the provider. Select their Compose overlay explicitly rather than adding
mounts to the automatically loaded suite override. Use a local, ignored overlay
for deployment-specific configuration. Preserve existing JVM trust roots and
`JAVA_TOOL_OPTIONS` when adding a private scanner CA. Never disable TLS
verification to connect a scanner.

The [scanner conformance tests](../testing/external-scanners.md) exercise a
fictional HTTPS provider without an external scanning service.

```json5
{
  enabled: true,
  stages: [
    {
      id: "basic",
      url: "https://basic-scanner.example.net",
      token: "{$secret:BASIC_SCANNER_TOKEN}",
      timeoutSeconds: 10,
      maxMessageBytes: 10485760,
      maxResponseBytes: 65536
    },
    {
      id: "advanced",
      url: "https://advanced-scanner.example.net/api",
      token: "{$secret:ADVANCED_SCANNER_TOKEN}",
      timeoutSeconds: 30,
      maxMessageBytes: 20971520
    }
  ],
  policies: [
    {
      id: "inbound-standard",
      direction: "inbound",
      recipientDomains: ["example.org"],
      mode: "enforce",
      onFailure: "defer",
      onInconclusive: "defer",
      actions: {
        none: "none",
        tag: "tag",
        reject: "reject",
        defer: "defer",
        hold: "defer",
        quarantine: "reject"
      },
      allowedHeaders: ["X-Scanner-Result"],
      stages: [
        {stage: "basic", continueOn: ["no_finding"]},
        {
          stage: "advanced",
          profile: "standard",
          sharePreviousResults: true,
          onFailure: "defer",
          onInconclusive: "continue"
        }
      ]
    }
  ]
}
```

## Transport and limits

Each stage posts to `/v1/scan` beneath its configured URL prefix using the
[scanner protocol](scanner-protocol.md), `mode: "inline"` and a fresh UUIDv4.
TLS certificate and hostname verification are mandatory. For a scanner whose
certificate a private certificate authority issued, name that authority's PEM
certificate in the stage's `caFile`, such as `caFile: "/run/secrets/scanner_ca"`:
the stage then trusts the certificates in that file alone, and Robin must be
restarted after the file is replaced. Without it the JVM trust store applies.
Credentials use the existing secret-reference mechanism. URLs must use HTTPS
without user information, query strings or fragments. Redirects and automatic
HTTP retries are disabled.
Failures defer by default; the sender can retry the SMTP transaction. No scanner
state is recovered after acceptance because all decisions are made before it.

`timeoutSeconds` bounds the complete HTTP call, including reading the response
body (default 30, range 1–300). The stage timeouts in one policy's chain must
total at most 300 seconds, or the configuration is refused. Each recipient group
runs its own chain, so keep the number of policies matched by one transaction
small enough to stay below the SMTP sender's DATA reply timeout (RFC 5321
suggests 10 minutes).
A stage that gives two scans in a row no answer within `timeoutSeconds`, and
answered no other scan in that time, is not asked again for `retrySeconds` (default 30, range
0â€“3600): its scans fail at once and `onFailure` decides them, so a scanner that
hangs does not hold every message for the whole timeout. Then one scan tries the
stage, and the others go on failing at once until it answers. Robin logs when
this starts and when it ends. A single scan that times out changes nothing, as
one message the scanner cannot finish in time does not mean it hangs, and
neither does a scan that times out while the stage answers others, nor a
scanner that refuses connections, which fails without waiting. Set
`retrySeconds` to 0 to wait for every scan.
`maxMessageBytes` bounds original MIME bytes (default 10 MiB, maximum 100 MiB).
`maxResponseBytes` bounds the decoded HTTP response (default 64 KiB, maximum
1 MiB). A message over the limit counts as a failure and is never sent truncated:
with `onFailure: "defer"` it is deferred on every retry, with `continue` it is
delivered unscanned. Set `maxMessageBytes` to at least the `emailSizeLimit` of
the listeners. Robin logs a warning naming both values when it loads a
configuration where it is lower. Keep it lower only for a scanner that itself
accepts less, such as `basic` above at 10 MiB: messages between the two limits
are then never sent to that stage, and `onFailure` decides them, so choose it for
those messages too rather than lowering `emailSizeLimit` for all mail.
The message is Base64-encoded while it is streamed from storage, so request size
grows by about a third but memory use does not grow with message size. Each stage
reads the stored message as received, before Rspamd or scanner changes to the
delivery copy. Robin's receipt header may already be present.

Only HTTP 200 with a valid terminal response is accepted. Pending states,
malformed or duplicate JSON fields, unknown fields or enum values, expired
responses, mismatched request IDs, invalid UTF-8 and transport failures do not
produce a clean verdict.

## Policies and escalation

Policies are evaluated in array order; the first policy matching direction and
recipient domain wins for each envelope recipient. Domains are lowercase exact
matches, or `*` for any domain; direction is `inbound`, `outbound` or `both`
(default). Recipients with no matching policy are not scanned. Add a final
catch-all policy when every recipient must be covered.

Recipients sharing a policy are grouped into one request. Different policies
receive separate requests and separate prior-stage histories. Restricting the
envelope recipients does not redact the MIME: only configure scanners authorized
to receive the complete message. Policy scope is the policy's `id`.

Stages run in configured order. `continueOn` defaults to `["no_finding"]` and
can contain `no_finding`, `suspicious` or `malicious`. A reject or defer action
stops that group's chain regardless of `continueOn`. Each stage can optionally
set `onFailure` and `onInconclusive`; when omitted, it inherits the policy-level
setting. This allows a stage to override the policy's failure behavior.
`continue` records the failure or
inconclusive result and proceeds; it never converts that result to clean.
Failure actions accept `continue`, `defer` (the default) or `reject`. Results
from earlier stages are disclosed only when the receiving step sets
`sharePreviousResults: true`.

Set `required: true` on a stage that must run even when an earlier non-terminal
finding would otherwise stop the chain. In enforce mode, earlier `reject` or
`defer` actions still end the SMTP transaction; otherwise the required stage is
run and its own failure policy determines whether delivery can continue.

Recommendations `none`, `tag`, `reject` and `defer` map to the same Robin action
by default. `actions` can explicitly override any recommendation to one of those
four actions. The inline processor has no hold or quarantine store, so an
unmapped `hold` or `quarantine` recommendation is handled as a failure, except
that `onFailure: "continue"` does not apply: the message is deferred, and the log
names the stage, recommendation and policy, as a scanner that wants a message
kept back must not have it delivered untagged. Map them in `actions` (for
example to `reject`, or to `tag` to deliver it marked) to choose another
outcome; a message that is deferred is deferred again on each retry. An inconclusive
result always uses `onInconclusive` and ignores its recommendation.

`mode: "observe"` runs and records the same chain and proposed decisions but
never changes message headers or SMTP delivery. `mode: "enforce"` is the default.
Per-stage records, request IDs, recipient groups, policies, failures and applied
policy actions are stored with the envelope's existing scan results. The
structured SMTP `message_outcome` audit record includes a bounded summary of
those scanner results alongside Robin's final SMTP outcome and status. This
keeps scanner failures visible even when the scanner itself is unavailable.
Robin Admin's Logs view can find the record by session UID, message ID, scanner
stage or request ID. The summary contains no MIME, credentials, recipient
addresses or scanner-provided reason text. A stage whose failure policy
continues delivery is explicitly marked `handling=continued_without_verdict`;
HTTP 429 overload responses are identified separately with their numeric status.
In observe mode, results that could not produce a verdict are marked
`observe_only_without_verdict`. SMTP 250 remains the final acceptance status,
not evidence that every scanner returned a verdict.

## SMTP decisions and headers

Rspamd and ClamAV also support `onFailure` with `continue`, `defer` or `reject`
in their respective configuration files. Both default to `defer`, preserving
fail-closed behavior while making an outage a temporary SMTP failure. Choose
`continue` only when that scanner is optional for the affected mail flow.
Rspamd's `requireDkimSigning` requirement always defers authenticated outbound
mail if a fresh signature cannot be produced, even when Rspamd's general
`onFailure` is `continue`. ClamAV's `onFailure` is separate from `onVirus`,
which controls a positive virus detection.

All recipient groups are assessed before an SMTP decision. Any enforced reject
returns `550 5.7.1`; otherwise any enforced defer returns `451 4.7.1`. Both
replies end with the session ID, like Robin's other scanner replies, and are
counted in the `robin_email_scanner_rejection` and `robin_email_scanner_deferral`
metrics. Stages without a usable result are counted in
`robin_email_scanner_failure`. These scans never discard, bounce or change the
envelope. SMTP has a single DATA reply for all recipients, so the strictest group
decision applies to the whole transaction.

Tagging requires both a `tag` action and an explicit `allowedHeaders` entry.
Only names in the `X-Scanner-` namespace can be allowed; authentication, sender,
subject and routing headers cannot be forged by a scanner. Values must satisfy
the protocol's single-line printable ASCII bounds. Other suggested headers remain
recorded but are not applied.

Whenever a message is delivered and an enforced policy matched any recipient,
Robin removes every existing header named in those policies' `allowedHeaders`,
whatever the verdict. A sender therefore cannot supply a header that looks like a
scanner verdict. Observe-only policies never strip headers. Removal applies to the
single delivered copy, so recipients of other policies or unscanned recipients
in the same transaction receive the stripped copy too.

No header changes are made until every group permits delivery. If groups propose
different tag headers (including an unscanned or observe-only group), Robin
delivers the message without any scanner tags, so one recipient's policy result
is never shown to another. Deferring instead would repeat on every retry. Add a
catch-all policy when tags must always be applied.

If tagging or stripping would add, modify or remove a header named in a DKIM or
ARC message signature, Robin defers to keep that signature valid. Stripping a
name that is not present changes nothing and never defers.

Asynchronous submission, durable hold/quarantine, release controls and
post-acceptance scanning are not enabled by this implementation.

## Scans of stored messages

When the local mailbox stores a message, each recipient's copy records the
completed scans that covered that recipient. A scanner can then reuse its own
result when the mailbox owner later asks about the message, for example from
webmail, instead of scanning it again. The record is kept for a day in the
mailbox's `.scanner-metadata` folder:

```json
{
  "message_sha256": "<SHA-256 of the stored copy>",
  "recorded_at": 1797465600,
  "scans": [
    {"scanner": "first", "request_id": "123e4567-e89b-42d3-a456-426614174000", "message_sha256": "<SHA-256 of the bytes the scanner received>"}
  ]
}
```

Robin vouches for the link between the two hashes: the stored copy is the
message the scanner received with only the header changes Robin makes while
accepting it, such as `Authentication-Results`, Rspamd's headers and subject
rewrite, and allowed scanner tags. The body is never changed. The store API
returns the record as `scanner_metadata` with the message, and only while the
copy still has the stored hash, so a copy changed after delivery has none. The
folder is never listed or served on its own, and no Maildir folder can take its
name. Failed scans and recipients a scan did not cover are not recorded.
