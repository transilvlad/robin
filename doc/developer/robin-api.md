# Robin API Reference

Robin provides two separate HTTP APIs running on different ports:

1. **API Endpoint** (default port 8090) - Client operations, queue management, user management, and storage operations
2. **Service Endpoint** (default port 8080) - Monitoring, metrics, diagnostics, and configuration management

Both APIs support HTTP authentication (Basic/Bearer) and IP allow lists. See the [endpoints documentation](../features/endpoints.md) for configuration details.

---

# API Endpoint (Port 8090)

The API endpoint provides client operations, queue management, user management, and storage access.

## 1) Authentication

### 1.1 API authentication

If Robin API requires auth, send one of:
- Basic: `Authorization: Basic <base64(user:pass)>`
- Bearer: `Authorization: Bearer <token>`

If auth is not required or the client IP is in the allow list, omit the header.

### 1.2 User authentication endpoint

`POST /users/authenticate`

Body (JSON):
- `username` (required, string)
- `password` (required, string)
- `clientIp` (optional, string, address of the client whose login is checked)

```bash
curl -s -X POST \
  -H "Content-Type: application/json" \
  -d '{"username":"tony@example.com","password":"stark"}' \
  http://localhost:8090/users/authenticate
```

Response:
- `200`: `{"source":"config","username":"tony@example.com","authenticated":true}`
- `200`: `{"source":"config","username":"tony@example.com","authenticated":false}` (invalid credentials)
- `429`: `{"error":"Too many failed logins"}` when `clientIp` failed too often, for any account (20 by default) or
  for this one (10), within 15 minutes; the password is not checked until `Retry-After` seconds pass. Without
  `clientIp` nothing is refused, but failed answers for an account are delayed by half a second for each of its
  recent failures after the first, up to 5 seconds. See `loginFailures` in
  [Failed logins](../features/endpoints.md#failed-logins).
- `503`: `{"error":"Users API backend is not configured"}`

### 1.3 Check user exists

`GET /users/{username}/exists`

Response:
- `200`: `{"source":"config","username":"tony@example.com","exists":true}`
- `200`: `{"source":"config","username":"tony@example.com","exists":false}`
- `503`: `{"error":"Users API backend is not configured"}`

### 1.4 List users

`GET /users`

Response:
- `200`: `{"source":"config","count":3,"users":["tony@example.com","pepper@example.com","happy@example.com"]}`
- `503`: `{"error":"Users API backend is not configured"}`

## 2) Message sending

### 2.1 Immediate send

`POST /client/send`

Sends a message immediately via SMTP and returns the session result.

**JSON body mode:**

Body (JSON/JSON5):
- Full case definition with envelopes, routing, etc.
- Local files (envelope `file`, MIME part `file` and the like) may be named only under the API's `caseFilesPath`;
  with none configured, the default, such a case is refused with `400`. Send the message inline or as a raw upload.

```bash
curl -s -X POST \
  -H "Content-Type: application/json" \
  -d '{"envelopes":[{"mail":"tony@example.com","rcpt":["pepper@example.com"],"subject":"Hello","message":"Hello Pepper."}]}' \
  http://localhost:8090/client/send
```

**Raw EML upload mode:**

Query params:
- `mail` (required, envelope sender)
- `rcpt` (required, comma-separated envelope recipients)
- `route` (optional, target server)
- `filename` (optional, filename hint)

Supported content types:
- `message/rfc822`
- `application/octet-stream`
- `multipart/form-data`

```bash
curl -s -X POST \
  -H "Content-Type: message/rfc822" \
  --data-binary @message.eml \
  "http://localhost:8090/client/send?mail=tony@example.com&rcpt=pepper@example.com"
```

Response:
- `200`: Session object with send results
- `400`: `"Missing required query parameters: mail and rcpt"` or `"Empty upload body"`
- `500`: `"Case assertion failed"` or `"Internal Server Error"`; the detail is in Robin's log

### 2.2 Queued send

`POST /client/queue`

Queues a message for later delivery via the relay queue.

Query params:
- `mail` (required for raw upload, envelope sender)
- `rcpt` (required for raw upload, comma-separated envelope recipients)
- `protocol` (optional, e.g. `ESMTP`, `LMTP`)
- `mailbox` (optional, target folder for Dovecot LDA delivery)

Body:
- JSON/JSON5 case definition, or raw EML content

```bash
curl -s -X POST \
  -H "Content-Type: application/octet-stream" \
  --data-binary @message.eml \
  "http://localhost:8090/client/queue?mail=tony@example.com&rcpt=pepper@example.com,happy@example.com&protocol=ESMTP"
```

Response:
- `202`: `{"status":"QUEUED","queueSize":12,"session":{...}}`
- `400`: Validation error
- `500`: `"Internal Server Error"`; the detail is in Robin's log

## 3) Queue management

The delete, retry and bounce requests act on each item they name once, in the order given: a
UID named twice counts once, and blank UIDs are ignored.

### 3.1 List queue

`GET /client/queue/list`

Lists all items in the relay queue with pagination.

Query params:
- `page` (optional, 1-based page number, default `1`)
- `limit` (optional, items per page, default `50`, max `1000`)
- `state` (optional, comma-separated states, default `READY,CLAIMED`)
- `protocol`, `retryMin`, `retryMax` (optional)
- `node` (optional, only items this node owns; see [Running several nodes](../features/queue.md#running-several-nodes))
- `unowned` (optional, `true` lists only items no node owns)
- `search` (optional, lists only items whose queue UID or session UID contains this text, ignoring case)

Only MariaDB and PostgreSQL queues record owners; on the other backends no item has one.

Response:
- `200`: HTML table with queue items (Session UID, date, protocol, retry count, envelopes, recipients, files)
- `200` with `Accept: application/json`: the page as JSON. `ownerNode` and `claimOwner` are
  `null` when not set, and times are epoch seconds. An item that cannot be read, as its stored
  payload is corrupt, is listed with `unreadable` set to `true` and the queue fields that can be
  read, so it can still be deleted; the HTML table shows "Payload cannot be read" for it.

```json
{
  "total": 1,
  "page": 1,
  "limit": 50,
  "items": [
    {
      "uid": "abc123",
      "state": "CLAIMED",
      "ownerNode": "mta-1",
      "claimOwner": "robin-4f6c...",
      "claimedUntilEpochSeconds": 1797076750,
      "nextAttemptAtEpochSeconds": 1797076400,
      "createdAtEpochSeconds": 1797076400,
      "updatedAtEpochSeconds": 1797076450,
      "retryCount": 0,
      "protocol": "ESMTP",
      "sessionUid": "def456",
      "lastError": null,
      "unreadable": false
    }
  ]
}
```

### 3.2 Delete queue items

`POST /client/queue/delete`

Deletes items from the queue by UID, with their message files on this node. Files of another
node's items stay on that node until its [queue file sweep](../features/queue.md#queue-unavailable), when
enabled, removes them.
An item a worker is delivering, under a claim that has not expired, is left alone and listed
under `notReady`; delete it again once its delivery ends. A missing UID is ignored. An item
whose stored payload cannot be read is deleted too, but its files are not known, so they are
left to the queue file sweep, when enabled. A queue kept in a file, which cannot remove such an
item, lists it under `unreadable` instead.

Body (JSON):
- `uid` (string, single UID to delete), or
- `uids` (array of strings, multiple UIDs to delete)

```bash
curl -s -X POST \
  -H "Content-Type: application/json" \
  -d '{"uid":"abc123"}' \
  http://localhost:8090/client/queue/delete
```

Response:
- `200`: `{"status":"OK","deletedCount":1,"notReady":[],"unreadable":[],"queueSize":11}`
- `400`: `"Missing 'uid' or 'uids' parameter"`

### 3.3 Retry queue items

`POST /client/queue/retry`

Re-queues items for immediate retry with bumped retry count. A ready item is claimed
first, so an item a worker is delivering is left alone and listed under `notReady`, as
is a missing UID. Dead items are revived. An item whose stored payload cannot be read is
left alone and listed under `unreadable`.

Body (JSON):
- `uid` (string, single UID to retry), or
- `uids` (array of strings, multiple UIDs to retry)

```bash
curl -s -X POST \
  -H "Content-Type: application/json" \
  -d '{"uids":["abc123","def456"]}' \
  http://localhost:8090/client/queue/retry
```

Response:
- `200`: `{"status":"OK","retriedCount":2,"notReady":[],"unreadable":[],"queueSize":12}`
- `400`: `"Missing 'uid' or 'uids' parameter"`

### 3.4 Bounce queue items

`POST /client/queue/bounce`

Fails items on the operator's behalf: the sender gets a delivery status notification
for every remaining recipient (`Status: 5.0.0`, reason `554 5.0.0 Message bounced by the
queue administrator`) and the item moves to the dead state. The notifications are not
sent when `relay.bounce` is false or the sender is null.

The item is claimed first, so a bounce never races a delivery:
- An item a worker is delivering, a dead item or a missing UID is left alone and listed
  under `notReady`. Retry the request to bounce an item once its delivery attempt ends.
- If a notification cannot be prepared (for example the queue disk is full), nothing is
  sent, the item stays queued unchanged and it is listed under `notNotified`.
- An item another node owns is left alone and listed under `otherNode` with that node's
  ID, because only that node holds the message. Send the bounce to that node.
- An item whose stored payload cannot be read is left alone and listed under `unreadable`.

Body (JSON):
- `uid` (string, single UID to bounce), or
- `uids` (array of strings, multiple UIDs to bounce)

Response:
- `200`: `{"status":"OK","bouncedCount":1,"notReady":[],"notNotified":[],"otherNode":{},"unreadable":[],"queueSize":11}`
- `400`: `"Missing 'uid' or 'uids' parameter"`

### 3.5 Queue node information

`GET /client/queue/info`

Describes the queue this node uses, so an administration tool can match nodes to the rows
they own.

```json
{
  "nodeId": "mta-1",
  "queueId": "5f0c2a3e-9b1d-4c7e-8a2f-3d6b9e1c4a70",
  "backend": "PostgreSQL",
  "claimTimeoutSeconds": 300,
  "counts": {"ready": 10, "claimed": 2, "dead": 1, "active": 12},
  "oldestReadyAtEpochSeconds": 1797076400,
  "oldestClaimedUntilEpochSeconds": 1797076750
}
```

`nodeId` is `null` unless `queue.nodeId` is set on a MariaDB or PostgreSQL queue.
`queueId` is the same on every node sharing the queue, so nodes on one queue can be told
from nodes on another; it is `null` when the queue cannot keep one (see
[Queue ID](../features/queue.md#queue-id)). The backend is one of `InMemory`, `MapDB`,
`Redis`, `MariaDB` or `PostgreSQL`. Counts cover the whole queue, which several nodes may
share.

### 3.6 Adopt a retired node's queue

`POST /client/queue/adopt`

Gives the node receiving the request the queue rows another node owns, to retire that
node. Copy the retired node's queue folder to the same path on this node first; see
[Running several nodes](../features/queue.md#running-several-nodes). With `unowned`, it
takes the rows no node owns, which were created before node ownership, instead.

Body (JSON), with either `fromNode` or `unowned`:
- `fromNode` (string, the retired node's `queue.nodeId`)
- `unowned` (boolean, optional, default `false`: take the rows no node owns)
- `dryRun` (boolean, optional, default `false`: only report what would be adopted)

A row is adopted when every file it references exists on this node and no live claim
holds it; an expired claim is released, so the row is ready again. Rows still claimed
are listed under `notReady`, rows whose files are missing under `missingFiles`, and rows
whose stored payload cannot be read, so their files cannot be known, under `unreadable`;
delete those once you have checked them.

```bash
curl -s -X POST \
  -H "Content-Type: application/json" \
  -d '{"fromNode":"mta-1","dryRun":true}' \
  http://localhost:8090/client/queue/adopt
```

Response:
- `200`: `{"status":"OK","nodeId":"mta-2","fromNode":"mta-1","unowned":false,"dryRun":true,"adoptedCount":2,"adopted":["abc123","def456"],"missingFiles":[],"notReady":[],"unreadable":[],"queueSize":12}`
- `400`: an empty or invalid body, neither or both of `fromNode` and `unowned`, a
  `dryRun` or `unowned` that is not `true` or `false`, or the node's own ID
- `409`: this node has no `queue.nodeId`, or its backend does not record owners

## 4) Log search

`GET /logs`

Searches the active log file plus today's and yesterday's archives for matching
lines. Date-only and indexed `%i` rolling patterns, including gzip archives, are
supported. Missing files are skipped; unreadable/corrupt logs fail the search.

Query params:
- `query` or `q` (required, search term of at least 3 characters)

Results are cut at 5000 lines or 10 MiB; a cut result ends with
`... results cut at <n> lines; narrow the query`. Files are searched newest first, so a cut drops the oldest
matches; lines over 65536 characters are cut to that length.

```bash
curl -s "http://localhost:8090/logs?query=ERROR"
curl -s "http://localhost:8090/logs?q=session"
```

Response:
- `200`: Plain text with matching log lines
- `200`: Usage information if query is missing
- `400`: `"Query must be at least 3 characters"`
- `500`: `"Internal Server Error"`, for example when the log file location cannot be determined; the detail is in Robin's log

## 5) Health check

`GET /health`

Response:
- `200`: `{"status":"UP","uptime":"4d 2h 7m 5s"}`
- `503`: Same body with status `STARTING`, `DOWN` or `STOPPING`

This endpoint is always accessible without authentication. Both `/health` endpoints share one status; see [Health status](../features/endpoints.md#health-status).

## 6) Store API - Read operations

Base route: `/store/{domain}/{user}/...`

### 6.1 Directory listing

`GET /store/`

```bash
curl -s -H "Accept: application/json" http://localhost:8090/store/
```

Response:
- `200`: JSON array of directories/files, or HTML listing; at most 10000 entries are listed, folders first and
  then the newest messages by modification time, shown by name, and a cut JSON listing has `"truncated":true`

### 6.2 Read message as JSON

`GET /store/{domain}/{user}/{folder}/{message.eml}`

```bash
curl -s -H "Accept: application/json" \
  http://localhost:8090/store/example.com/tony/new/message.eml
```

Response:
- `200`: `{"path":"...","name":"message.eml","size":1234,"content":"..."}`; for a message that is not UTF-8,
  `content` is base64 encoded and `"contentEncoding":"base64"` is added
- `scanner_metadata` is added when external scanners checked the stored copy within the last day; see [Scans of stored messages](../features/external-scanners.md#scans-of-stored-messages).

### 6.3 Read message as raw EML

`GET /store/{domain}/{user}/{folder}/{message.eml}`

```bash
curl -s http://localhost:8090/store/example.com/tony/new/message.eml
```

Response:
- `200`: Raw EML content (`text/plain`)

## 7) Store API - Folder endpoints

Store API rules:
- All mutation routes require authentication.
- Path traversal is blocked (`..` rejected).
- Folder paths are relative to `{domain}/{user}` root.
- Folder paths may include nested segments, e.g. `Projects/2026`.
- Maildir leaf paths (`new`, `cur`) are supported where relevant.

### 7.1 Create folder

`POST /store/{domain}/{user}/folders`

Body (JSON):
- `name` (required, string)
- `parent` (optional, string, default `""`)

Behavior:
- Creates folder at `{parent}/{name}`.
- Creates `new/` and `cur/` subdirs.

Response:
- `200`: `{"r":1,"msg":"Folder created."}`
- `400`: `{"r":0,"msg":"Folder name is required."}`

### 7.2 Rename folder

`PATCH /store/{domain}/{user}/folders/{folder...}`

Body (JSON):
- `name` (required, string)

Response:
- `200`: `{"r":1,"msg":"Folder renamed."}`
- `404`: `{"r":0,"msg":"Folder not found."}`

### 7.3 Delete folder

`DELETE /store/{domain}/{user}/folders/{folder...}`

Behavior:
- Deletes folder recursively only if no regular files exist.

Response:
- `200`: `{"r":1,"msg":"Folder removed."}`
- `400`: `{"r":0,"msg":"Folder is not empty."}`
- `404`: `{"r":0,"msg":"Folder not found."}`

### 7.4 Copy folder

`POST /store/{domain}/{user}/folders/{folder...}/copy`

Body (JSON):
- `destinationParent` (optional string, default `""`)
- `newName` (optional string, default source folder name)

Response:
- `200`: `{"r":1,"msg":"Folder copied."}`
- `404`: `{"r":0,"msg":"Folder not found."}`

### 7.5 Move folder

`POST /store/{domain}/{user}/folders/{folder...}/move`

Body (JSON):
- `destinationParent` (optional string, default `""`)

Response:
- `200`: `{"r":1,"msg":"Folder moved."}`
- `404`: `{"r":0,"msg":"Folder not found."}`

### 7.6 Folder properties

`GET /store/{domain}/{user}/folders/{folder...}/properties`

Response:
- `200`: `{"r":1,"size":<bytes>,"unread":<count>,"total":<count>}`
- `404`: `{"r":0,"msg":"Folder not found."}`

## 8) Store API - Message endpoints

All message operations use:

`POST /store/{domain}/{user}/messages/{operation}`

Supported operations: `move`, `read-status`, `mark-all-read`, `delete-all`, `cleanup`

### 8.1 Move messages

`POST /store/{domain}/{user}/messages/move`

Body (JSON):
- `fromFolder` (string)
- `toFolder` (string)
- `messageIds` (array of filename IDs)

Response:
- `200`: `{"success":true,"moved":<int>}`

### 8.2 Read/unread status

`POST /store/{domain}/{user}/messages/read-status`

Body (JSON):
- `folder` (string)
- `action` (`"read"` or `"unread"`)
- `messageIds` (array)

Response:
- `200`: `{"moved":<int>}`

### 8.3 Mark all read

`POST /store/{domain}/{user}/messages/mark-all-read`

Body (JSON):
- `folder` (string)

Response:
- `200`: `{"success":true,"moved":<int>}`

### 8.4 Delete all

`POST /store/{domain}/{user}/messages/delete-all`

Body (JSON):
- `folder` (string)

Response:
- `200`: `{"success":true,"deleted":<int>}`

### 8.5 Cleanup by age

`POST /store/{domain}/{user}/messages/cleanup`

Body (JSON):
- `folder` (string)
- `months` (int, default `3`)

Response:
- `200`: `{"r":1,"msg":"Cleanup complete.","affected":<int>}`

## 9) Store API - Draft endpoints

### 9.1 Create draft

`POST /store/{domain}/{user}/drafts`

Body:
- Raw draft bytes, sent as `message/rfc822` or `application/octet-stream`, or as the file of a
  `multipart/form-data` body. A `text/plain` or form-encoded body is answered with 415.

Response:
- `200`: `{"r":1,"draftId":"draft-<uuid>.eml","msg":"mail successfully saved."}`

### 9.2 Update draft

`PUT /store/{domain}/{user}/drafts/{draftId}`

Body:
- Raw draft bytes

Response:
- `200`: `{"r":1,"draftId":"<draftId>","msg":"mail successfully saved."}`

### 9.3 Delete draft

`DELETE /store/{domain}/{user}/drafts/{draftId}`

Response:
- `200`: `{"r":1,"msg":"mail successfully discarded."}`

### 9.4 Upload draft attachment

`POST /store/{domain}/{user}/drafts/{draftId}/attachments?filename=<name.ext>`

Body:
- Raw binary attachment bytes, sent as `application/octet-stream` whatever the attachment's own
  type: a `text/plain` or form-encoded body is answered with 415.

Query:
- `filename` (optional, backend normalizes and falls back if omitted)

Response:
- `200`: `{"r":1,"f":["att-<uuid>-<normalizedFilename>"]}`

### 9.5 Delete draft attachment

`DELETE /store/{domain}/{user}/drafts/{draftId}/attachments/{attachmentId}`

Response:
- `200`: `{"r":1}`

## 10) Maildir path requirements

- Use canonical keys only (no aliases).
- Message IDs should be filename IDs (`*.eml`).
- Folder paths for folder/draft endpoints must use Maildir naming:
  - INBOX: `inbox`
  - Standard folders: `.Drafts`, `.Sent`, `.Trash`, `.Junk`, `.Outbox`, etc.
  - Nested custom folders: `.Parent/.Child`

---

# Service Endpoint (Port 8080)

The service endpoint provides monitoring, metrics, diagnostics, and configuration management.

## 11) Landing page

`GET /`

Response:
- `200`: HTML page listing all available service endpoints

## 12) Health check

`GET /health`

Response:
- `200`: `{"status":"UP","uptime":"4d 2h 7m 5s","listeners":[...],"queue":{...},"scheduler":{...}}`
- `503`: Same body with status `STARTING`, `DOWN` or `STOPPING`

This endpoint is always accessible. Callers that pass the endpoint's authentication, or every caller when authentication is off, get Robin-specific statistics; others get only `status` and `uptime`.

## 13) Metrics endpoints

### 13.1 Metrics UI

`GET /metrics`

Response:
- `200`: HTML page with Chart.js visualizations of application metrics

### 13.2 Prometheus metrics

`GET /metrics/prometheus`

Response:
- `200`: Metrics in Prometheus exposition format (`text/plain`)

```
# HELP jvm_memory_used_bytes The amount of used memory
# TYPE jvm_memory_used_bytes gauge
jvm_memory_used_bytes{area="heap",id="G1 Eden Space",} 2.490368E7
```

### 13.3 Graphite metrics

`GET /metrics/graphite`

Response:
- `200`: Metrics in Graphite plain text format (`text/plain`)

```
jvm_memory_used 55941680 1678886400
jvm_memory_max 2147483648 1678886400
```

## 14) Configuration endpoints

### 14.1 Configuration viewer

`GET /config`

Response:
- `200`: HTML page showing current `properties.json5` and `server.json5` with reload button

### 14.2 Reload configuration

`POST /config/reload`

Triggers immediate reload of configuration files (thread-safe).

Response:
- `200`: `{"status":"OK","message":"Configuration reloaded successfully"}`
- `500`: `{"status":"ERROR","message":"Failed to reload configuration: <details>"}`

### 14.3 Config sync status

`GET /config/sync/status`

Returns the last config-store sync attempt status.

Response:
- `200`: JSON object containing sync status, applied files, and skipped files.

## 15) System diagnostics

### 15.1 Environment variables

`GET /system/env` (or `/env` for base ServiceEndpoint)

Response:
- `200`: Plain text listing of environment variables

```
PATH=/usr/local/bin:/usr/bin:/bin
HOME=/home/user
JAVA_HOME=/usr/lib/jvm/java-21-openjdk
```

### 15.2 System properties

`GET /system/props` (or `/sysprops` for base ServiceEndpoint)

Response:
- `200`: Plain text listing of Java system properties

```
java.version=21.0.1
java.vendor=Eclipse Adoptium
os.name=Linux
```

### 15.3 Thread dump

`GET /system/threads` (or `/threads` for base ServiceEndpoint)

Response:
- `200`: Plain text thread dump (similar to `jstack` output)

### 15.4 Heap dump

`POST /system/heapdump` (or `/heapdump` for base ServiceEndpoint)

Triggers creation of a heap dump file in Robin's working directory. A dump stops the JVM for a full
collection and writes up to the heap size to disk, so only one runs at a time and another is refused
for 10 minutes after one is made. A dump that fails may be retried at once.

Response:
- `200`: `"Heap dump created at: heapdump-1678886400000.hprof"`
- `401`: No or wrong credentials, whatever the method
- `405`: Any method but `POST`, with credentials
- `429`: A dump is running or was made less than 10 minutes ago; `Retry-After` gives the seconds to wait
- `500`: `"Internal Server Error"`; the detail is in Robin's log

---

# Error handling

## HTTP status codes

Success status codes:
- `/client/queue` => `202`
- `/client/send` => `200`
- `/users/*` => `200`
- `/store/*` => `200`
- `/health` => `200` (`503` while not `UP`)
- `/config/reload` => `200`

Retryable errors:
- `500`, `503`, network timeout
- `503` with `Retry-After: 1` and `{"error":"Server busy, retry shortly"}` when every worker of the endpoint's work
  pool is busy and its queue is full. `/health`, `/users/authenticate` and `/mail/proxy-auth` run on a separate pool
  and are not refused this way.

Non-retryable errors:
- `400`, `401`, `403`, `404`, `405`

## Error response formats

Common error responses:
- `400`: `"<validation message>"` or `{"error":"<message>"}`
- `401`: `"Unauthorized"` (authentication required)
- `403`: `{"error":"Forbidden"}`
- `404`: `{"error":"Not Found"}` or `{"r":0,"msg":"Folder not found."}`
- `405`: `"Method Not Allowed"`
- `500`: `{"error":"Internal Server Error"}` or `"Internal Server Error"`; the detail is logged, not returned
- `503`: `{"error":"Users API backend is not configured"}`

Notes:
- Store folder errors use `{"r":0,"msg":"..."}` format.
- Store message/draft errors commonly use `{"error":"..."}`.
- Client endpoints return plain text errors.

---

# Implementation architecture

## API Endpoint handlers

| Class | Path | Responsibility |
|-------|------|----------------|
| `ApiEndpoint` | `/`, `/health` | Landing page, health check |
| `ClientSendHandler` | `/client/send` | Immediate SMTP message sending |
| `ClientQueueHandler` | `/client/queue` | Enqueueing messages for relay |
| `QueueOperationsHandler` | `/client/queue/*` | Queue info, list, delete, retry, bounce, adopt |
| `UsersHandler` | `/users/*` | User listing, existence, authentication |
| `StoreHandler` | `/store/*` | Storage browsing and mutations |
| `LogsHandler` | `/logs` | Log file searching |

## Store Handler decomposition

| Class | Responsibility |
|-------|----------------|
| `StoreHandler` | Main entry point, routing, directory listing |
| `StoreFolderOperations` | Folder create, rename, delete, copy, move, properties |
| `StoreMessageOperations` | Message move, read-status, mark-all-read, delete-all, cleanup |
| `StoreDraftOperations` | Draft create, update, delete, attachments |
| `ApiEndpointUtils` | Shared utilities for JSON parsing, path handling |

## Service Endpoint handlers

| Class | Paths | Responsibility |
|-------|-------|----------------|
| `ServiceEndpoint` | `/`, `/health`, `/metrics/*`, `/env`, `/sysprops`, `/threads`, `/heapdump` | Base monitoring endpoints |
| `RobinMetricsEndpoint` | `/config/*`, `/system/*` | Robin-specific extensions with reorganized paths |
