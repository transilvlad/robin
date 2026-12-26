Monitoring Endpoints
====================

This document outlines the monitoring and service endpoints provided by the application.
These endpoints are served by a lightweight HTTP server and provide insights into the application's performance and state.

<img src="../img/endpoint-service.jpg" alt="Service Endpoints Diagram" style="max-width: 1200px;"/>

Authentication
--------------

The service endpoints support HTTP authentication for securing access to sensitive configuration, metrics and diagnostic information.

To enable authentication, configure the `service` object in `server.json5`.
Make use of magic to load secrets, see [Secrets, magic and Local Secrets File](secrets.md).

**Do NOT commit real secrets into the repository!!!**

### Configuration Format

```json5
{
  service: {
    port: 8080,
    
    // Authentication type: none, basic, bearer
    authType: "basic",
    
    // Authentication value
    // For basic: "username:password"
    // For bearer: "token"
    authValue: "{$serviceUsername}:{$servicePassword}",
    
    // IP addresses or CIDR blocks allowed without authentication
    allowList: [
      "127.0.0.1",
      "::1",
      "192.168.1.0/24"
    ]
  }
}
```

### Authentication Types

- **none**: No authentication required (default if `authValue` is empty and `authType` is not set).
- **basic**: HTTP Basic Authentication using username:password format.
- **bearer**: HTTP Bearer Token Authentication using a token string.

When `authType` is set to `basic` or `bearer` and `authValue` is blank, for example because a secret it names did not
resolve, the endpoint logs an error and does not start rather than serve requests without authentication. The same
holds when `authValue` still holds a variable such as `{$servicePassword}` because none of that name is set: its name
is no secret.

### IP Allow List

The `allowList` parameter accepts IP addresses or CIDR blocks that can access endpoints without authentication:

- IPv4 addresses: `"192.168.1.10"`
- IPv6 addresses: `"::1"`
- IPv4 CIDR blocks: `"192.168.1.0/24"`, `"10.0.0.0/8"`
- IPv6 CIDR blocks: `"2001:db8::/32"`

When both authentication and an allow list are configured:
1. If the request comes from an IP in the allow list, access is granted without checking credentials.
2. Otherwise, authentication is required.

The allow list only lets addresses skip authentication: with `authType: "none"` it restricts nothing, and every
address that can reach the port is served. An endpoint without authentication logs a warning at startup; keep such
an endpoint on a trusted network.

### Examples

**Basic Authentication:**
```json5
{
  service: {
    port: 8080,
    authType: "basic",
    authValue: "admin:secretPassword123"
  }
}
```

**Bearer Token Authentication:**
```json5
{
  service: {
    port: 8080,
    authType: "bearer",
    authValue: "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9..."
  }
}
```

**No Authentication (trusted network only):**
```json5
{
  service: {
    port: 8080,
    authType: "none"
  }
}
```
Every address that can reach the port is served, whatever the allow list holds.

**Combined Authentication and Allow List:**
```json5
{
  service: {
    port: 8080,
    authType: "bearer",
    authValue: "{$serviceToken}",
    allowList: ["10.0.0.0/8"]
  }
}
```

When authentication is enabled, all endpoints except `/health` require valid credentials or an allowed IP address.

### Request handling

The service and API endpoints each serve requests on two bounded pools of workers, so a client that is slow
to send its request or to read the answer holds one worker rather than the whole port. The first pool reads each
request's headers and serves `/health`, `/users/authenticate` and `/mail/proxy-auth` itself; every other request is
passed to the second, the work pool. A login or health check therefore never waits behind slow work such as
`/client/send`. Both take these keys, which size each pool:

- `threads` - Workers in each pool (default: 16).
- `queue` - Requests that may wait for a worker in each pool (default: 64). When the first pool is full, new
  connections are closed until a worker is free; when the work pool is full, requests are answered with `503` and
  `Retry-After: 1`.
- `maxRequestBytes` - Largest request body accepted (default: 26214400, 25 MiB; for the API endpoint, enough for a
  message at the largest SMTP `messageSizeLimit` base64 encoded in JSON, plus 1 MiB, if that is more, and a lower
  configured value is warned about at startup). A request declaring a larger
  `Content-Length`, or a chunked body that grows past the limit, is answered with `413`. No handler sees such a body;
  it is read and dropped up to twice the limit so the client, such as Node's `fetch`, gets the `413` rather than a
  reset connection. A longer body is cut off unread.

Requests that change state (any method but `GET`, `HEAD` and `OPTIONS`) are refused when a browser could have been
tricked into sending them from another site:

- `403` when the request carries an `Origin` header that is not this server: its host and port must be those of the
  `Host` header, or of the host a reverse proxy forwards in `X-Forwarded-Host` (with `X-Forwarded-Port`) or
  `Forwarded: host=`, or its host must be in `allowedHosts`. A proxy that forwards a host without a port is trusted
  on the host alone. Pages served by Robin itself, and clients that are not browsers, such as Robin Admin's server or
  `curl`, are not affected. Behind nginx, which sends `Host: $proxy_host` by default, either set
  `proxy_set_header X-Forwarded-Host $host;` and `proxy_set_header X-Forwarded-Port $server_port;`, or list the
  public name in `allowedHosts`.
- `415` when the body is `text/plain` or `application/x-www-form-urlencoded`. Send JSON as `application/json`;
  uploads take `message/rfc822`, `application/octet-stream` or `multipart/form-data` as before.

A request served without credentials, as `authType` is `none` or its address is in the `allowList`, must be
addressed (`Host`) to an IP address, `localhost`, a name without dots such as a container name, or a name in
`allowedHosts`. Otherwise a site could point its own name at Robin's address (DNS rebinding) and read the endpoint
from a visitor's browser. Such a request needs credentials, and without authentication it is refused with `403`.
Add the names Robin is reached by, such as `robin.example.com`, to `allowedHosts`.

A client must send its whole request, body included, within the request time, and the answer must be sent within
600 seconds of the request being read, or the connection is closed. The request time counts any wait for a worker; it
is 60 seconds plus the time to upload `maxRequestBytes` at 128 KiB a second (260 seconds for the default 25 MiB),
fitted to the largest `maxRequestBytes` of the endpoints when the first starts. The answer time includes the
handler's work, so it also bounds how long a `/client/send` case may run before its connection is closed. These are
JVM-wide settings of the JDK HTTP server; set `-Dsun.net.httpserver.maxReqTime=<seconds>` and
`-Dsun.net.httpserver.maxRspTime=<seconds>` to change them.

Endpoints
---------

### Configuration reload and runtime-source proof

`POST /config/reload` uses the service endpoint's configured authentication
(for example Basic credentials from `service.authValue`), even when automatic
reload scheduling is disabled. A successful response has `status: "success"`,
`applied: true`, and `scope: "configuration-snapshot"`. Invalid files or a failed
configuration-store sync return HTTP 500 with `applied: false`; the prior
in-memory snapshot is retained, and the files the sync replaced are put back.
`sync.ignoredOverrides` maps each file to the keys of this server's override that
were ignored because the base configuration does not have them, and
`sync.skippedFiles` names the files that were not used, with the reason.

Reload parses the root configuration and present external configuration files
before publishing. It does not reconstruct existing listeners, SQL authentication,
queue dispatchers, or scanner/service pools. The response therefore reports
`restartRequired: true` and `restartRequiredComponents`. Saving an authoritative
database row, synchronizing disk, replacing the Java configuration snapshot, and
restarting service objects are separate operations.

Authenticated `GET /config/status` returns `manualReloadAvailable`, `autoReload`,
`snapshotLoadedAtEpochMillis`, `restartRequired`, `restartRequiredComponents`,
`sync` (the configuration-store sync status), and `sourceFiles`. Each actually
loaded source file maps to `{sha256, loadedAtEpochMillis}`. The hash is SHA-256
of UTF-8 compact JSON with recursively sorted object keys, before magic or secret
reference expansion; array order is preserved and HTML characters are not escaped.
No configuration values, resolved secrets, or local filesystem paths are returned.
These hashes prove the loaded configuration source, not that an old listener or
service pool has adopted it. A missing source entry is not proof of loading.

The service endpoints are provided by two classes:

1. **ServiceEndpoint** - Base class providing standard endpoints at root level
2. **RobinMetricsEndpoint** - Robin's implementation that overrides and reorganizes endpoints into logical groups

ServiceEndpoint Base Paths
--------------------------
When using the base `ServiceEndpoint` directly, endpoints are available at:

- **/** - Provides a simple discovery mechanism by listing all available endpoints.
    - **Content-Type**: `text/html; charset=utf-8`

- **/metrics** - Metrics UI that fetches data from the `/graphite` endpoint and renders it as a series of charts using Chart.js.
    - **Content-Type**: `text/html; charset=utf-8`

- **/metrics/graphite** - Exposes metrics in the Graphite format. This format is suitable for consumption by Graphite servers and other compatible monitoring tools.
    - **Content-Type**: `text/plain`
    - **Example**:
        ```
        jvm_memory_used 55941680 1678886400
        jvm_memory_max 2147483648 1678886400
        process_cpu_usage 0.015625 1678886400
        ```

- **/metrics/prometheus** - Exposes metrics in the Prometheus exposition format, suitable for consumption by Prometheus servers.
    - **Content-Type**: `text/plain`
    - **Example**:
        ```
        # HELP jvm_memory_used_bytes The amount of used memory
        # TYPE jvm_memory_used_bytes gauge
        jvm_memory_used_bytes{area="heap",id="G1 Eden Space",} 2.490368E7
        jvm_memory_used_bytes{area="heap",id="G1 Old Gen",} 5.594168E7
        # HELP process_cpu_usage The "recent cpu usage" for the Java Virtual Machine process
        # TYPE process_cpu_usage gauge
        process_cpu_usage 0.015625
        ```

- **`/env`** - Exposes the system environment variables. This is useful for diagnosing configuration issues related to the environment the application is running in.
  Values of variables whose names end in a word naming a secret (`PASS`, `AUTH`, `KEY`, `DSN`, `COOKIE`, `CREDENTIALS`,
  or one ending in `PASSWORD`, `PWD`, `SECRET` or `TOKEN`, such as `DB_PWD` or `PGPASSWORD`) are shown as `[redacted]`,
  as are the password of any `scheme://user:password@host` URL and passwords, secrets and tokens set in a query string
  (`?password=`), connection string (`;pwd=`) or JVM option (`-Dmail.smtp.password=`).
    - **Content-Type**: `text/plain; charset=utf-8`
    - **Example**:
        ```
        PATH=/usr/local/bin:/usr/bin:/bin
        HOME=/home/user
        JAVA_HOME=/usr/lib/jvm/java-11-openjdk-amd64
        ```

- **`/sysprops`** - Exposes the Java system properties (`-D` flags, etc.). This helps verify JVM-level settings.
  Secret-looking values are hidden as for `/env`.
    - **Content-Type**: `text/plain; charset=utf-8`
    - **Example**:
        ```
        java.version=11.0.12
        java.vendor=Oracle Corporation
        os.name=Linux
        user.dir=/app
        ```

- **/threads** - Provides a standard Java thread dump, which is useful for diagnosing deadlocks, contention, or other threading-related issues. The format is similar to what `jstack` would produce.
    - **Content-Type**: `text/plain; charset=utf-8`

- **`/heapdump`** - Triggers a heap dump programmatically and saves it to a file. This is an advanced diagnostic tool for memory leak analysis.
  Only `POST` is accepted. One dump runs at a time, and another is refused with `429` for 10 minutes after one is made,
  as each stops the JVM for a full collection and writes up to the heap size to disk. A dump that fails may be retried
  at once.
    - **Content-Type**: `text/plain`

- **/health** - Returns the application's health status (always available, no authentication required). HTTP 200 when `UP`, otherwise 503; see [Health status](#health-status).
    - **Content-Type**: `application/json; charset=utf-8`
    - **Example**:
        ```json
        {"status":"UP","uptime":"0d 0h 5m 32s"}
        ```

RobinMetricsEndpoint Reorganized Paths
--------------------------------------
When using Robin's `RobinMetricsEndpoint`, endpoints are reorganized into logical groups:

**Configuration Endpoints:**

- **/config** - Configuration viewer UI showing current `properties.json5` and `server.json5` configurations in formatted JSON with reload button.
  Secrets are resolved when configuration loads, so values of keys whose last word names a secret or several (such as
  `pass`, `auth`, `authValue`, `apiKey`, `keyStorePassword`, `token`, `allowedTokens`, `passphrase`, `authorization`,
  `dsn` or `cookie`) are shown as
  `[redacted]`, with the same hiding inside values as for `/env`. Keys whose last word says what else they hold, such
  as `keyPath`, `keyTtlSeconds` or `passwordQuery`, and keys naming where something is kept, such as `queueKey`, are
  shown.
    - **Content-Type**: `text/html; charset=utf-8`

- **/config/reload** - Triggers immediate reload of configuration files via POST request (thread-safe, uses single-threaded scheduler).
    - **Method**: `POST`
    - **Content-Type**: `application/json; charset=utf-8`
    - **Success Response**:
        ```json
        {"status":"OK", "message":"Configuration reloaded successfully"}
        ```
    - **Error Response**:
        ```json
        {"status":"ERROR", "message":"Failed to reload configuration: <error details>"}
        ```

- **/config/sync/status** - Returns the last configuration store sync attempt status.
    - **Method**: `GET`
    - **Content-Type**: `application/json; charset=utf-8`

**System Endpoints** (grouped under `/system/`):

- **/system/env** - Exposes the system environment variables, secret ones hidden as for `/env`.
    - **Content-Type**: `text/plain; charset=utf-8`

- **/system/props** - Exposes the Java system properties, secret ones hidden as for `/env`.
    - **Content-Type**: `text/plain; charset=utf-8`

- **/system/threads** - Provides a Java thread dump.
    - **Content-Type**: `text/plain; charset=utf-8`

- **/system/heapdump** - Triggers the creation of a heap dump file; `POST` only, at most once every 10 minutes, as for `/heapdump`.
    - **Content-Type**: `text/plain`

**Metrics Endpoints** (grouped under `/metrics/`):

- **/metrics** - Metrics UI that fetches data from the `/metrics/graphite` endpoint and renders charts using Chart.js.
    - **Content-Type**: `text/html; charset=utf-8`

- **/metrics/graphite** - Exposes metrics in Graphite format.
    - **Content-Type**: `text/plain`

- **/metrics/prometheus** - Exposes metrics in Prometheus exposition format.
    - **Content-Type**: `text/plain`

**Core Endpoints:**

- **/** - Provides a simple discovery mechanism by listing all available endpoints.
    - **Content-Type**: `text/html; charset=utf-8`

- **`/health`** - Returns the application's health status. HTTP 200 means `UP`, otherwise 503; see [Health status](#health-status). Callers that pass the endpoint's authentication, or every caller when authentication is off, also get listener, queue, scheduler, and pool statistics. If statistics cannot be gathered, the response still carries `status` and `uptime`, plus a `detailError` naming the failure.
    - **Content-Type**: `application/json; charset=utf-8`
    - **Public response example**:
        ```json
        {"status":"UP","uptime":"4d 2h 7m 5s"}
        ```

API Endpoint
-------------

<img src="../img/endpoint-client.jpg" alt="API Endpoints Diagram" style="max-width: 1200px;"/>

All API endpoints are available under the port configured in `server.json5` - `api` object.

Authentication
--------------

The API endpoints support HTTP authentication for securing access to submission and queue management operations.

To enable authentication, configure the `api` object in `server.json5`.
Make use of magic to load secrets, see [Secrets, magic and Local Secrets File](secrets.md).

**Do NOT commit real secrets into the repository!!!**

### Configuration Format

```json5
{
  api: {
    port: 8090,
    
    // Authentication type: none, basic, bearer
    authType: "basic",
    
    // Authentication value
    // For basic: "username:password"
    // For bearer: "token"
    authValue: "{$apiUsername}:{$apiPassword}",
    
    // IP addresses or CIDR blocks allowed without authentication
    allowList: [
      "127.0.0.1",
      "::1",
      "192.168.1.0/24"
    ],

    // Directory JSON cases may read message and attachment files from; blank (default) allows none
    caseFilesPath: ""
  }
}
```

### Authentication Types

- **none**: No authentication required (default if `authValue` is empty and `authType` is not set).
- **basic**: HTTP Basic Authentication using username:password format.
- **bearer**: HTTP Bearer Token Authentication using a token string.

When `authType` is set to `basic` or `bearer` and `authValue` is blank, for example because a secret it names did not
resolve, the endpoint logs an error and does not start rather than serve requests without authentication. The same
holds when `authValue` still holds a variable such as `{$servicePassword}` because none of that name is set: its name
is no secret.

### IP Allow List

The `allowList` parameter accepts IP addresses or CIDR blocks that can access endpoints without authentication:

- IPv4 addresses: `"192.168.1.10"`
- IPv6 addresses: `"::1"`
- IPv4 CIDR blocks: `"192.168.1.0/24"`, `"10.0.0.0/8"`
- IPv6 CIDR blocks: `"2001:db8::/32"`

When both authentication and an allow list are configured:
1. If the request comes from an IP in the allow list, access is granted without checking credentials.
2. Otherwise, authentication is required.

The allow list only lets addresses skip authentication: with `authType: "none"` it restricts nothing, and every
address that can reach the port is served. An endpoint without authentication logs a warning at startup; keep such
an endpoint on a trusted network.

### Examples

**Basic Authentication Request:**

```bash
curl -u admin:secretPassword -X POST \
  -H "Content-Type: application/json" \
  -d @testcase.json5 \
  http://localhost:8090/client/send
```

**Bearer Token Authentication Request:**

```bash
curl -H "Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9..." \
  -X POST \
  -H "Content-Type: application/json" \
  -d @testcase.json5 \
  http://localhost:8090/client/send
```

When authentication is enabled, all endpoints except `/health` require valid credentials or an allowed IP address.

The API endpoint takes the same request handling keys as the service endpoint, see [Request handling](#request-handling).

Endpoints
---------

- **/** - Provides a simple discovery mechanism by listing all available API endpoints.
    - **Content-Type**: `text/html; charset=utf-8`

- **`POST /client/send`** — Executes a client case and returns the final SMTP session as JSON.
  - Accepts a JSON/JSON5 payload in the request body describing the case; set `Content-Type: application/json`
  - A case may name local files (envelope `file` or `folder`, MIME part `file`, PDF `image` or `folder`, request
    `path`, `config` or `files`) only under the API's `caseFilesPath`, and those paths may not use magic or `..`. With no
    `caseFilesPath` configured, the default, a case naming a local file is refused with `400`: send the message
    inline (`subject` and `message`) or as a raw upload. Robin reads such files as its own user, so a caller could
    otherwise make it read and send any file it can read. Paths are checked when the case arrives: `/client/send`
    reads the files while the request runs, and `/client/queue` builds MIME messages and copies message files into
    the queue folder before it answers, so delivery never reads a case path. Let only trusted users write under
    `caseFilesPath`: one who swaps a link there between the check and the read could point Robin outside it.
  - Response: `application/json; charset=utf-8`
  - The JSON returned is the serialized Session filtered to exclude:
    - `Session.magic`
    - `Session.savedResults`
    - `MessageEnvelope.stream`
    - `MessageEnvelope.bytes`
  - Error responses:
    - `400` for invalid/missing input
    - `500` on execution errors (e.g., assertion failures or runtime exceptions)
  - Raw MIME upload mode is also supported when `Content-Type` is one of:
    - `multipart/form-data`
    - `message/rfc822`
    - `application/octet-stream`
  - Raw upload requires query params:
    - `mail`
    - `rcpt` (comma-separated)

- **`POST /client/queue`** — Queues a client case for later delivery via the relay queue.
  - Accepts the same inputs as `/client/send`
  - Optional query parameters:
    - `protocol` - Override relay protocol (default: ESMTP)
    - `mailbox` - Override target folder for Dovecot LDA delivery (default: from dovecot config inboxFolder/sentFolder)
  - Response: `application/json; charset=utf-8`
  - Returns a confirmation with queue size, the queue item `uid` (for `/client/queue/delete`, `retry` and `bounce`) and the filtered Session object
  - HTTP status: `202 Accepted`

- **`POST /client/queue/adopt`** — Gives this node the queue rows a retired node owns, or the rows no node owns.
  - Body: `{"fromNode":"mta-1","dryRun":true}` or `{"unowned":true}`; `dryRun` defaults to false
  - Takes only rows whose files exist on this node and that no live claim holds
  - Response: `application/json; charset=utf-8`, listing rows `adopted`, rows with
    `missingFiles` and rows `notReady`; `409` when this node has no `queue.nodeId`

- **`GET /client/queue/info`** — Describes the queue this node uses.
  - Response: `application/json; charset=utf-8`
  - Returns the node ID (`null` when rows are not scoped to a node), the queue ID (`queueId`,
    the same on every node sharing the queue), the backend, the claim timeout and the item
    counts of the whole queue

- **`GET /client/queue/list`** — Lists all items currently in the relay queue.
  - Filters: `state`, `protocol`, `retryMin`, `retryMax`, `node` (the owning node) and `unowned=true` (no owner)
  - With `Accept: application/json`, returns the items as JSON, including each item's state,
    owning node and claim
  - Otherwise returns an HTML table (`text/html; charset=utf-8`) showing queued sessions with details:
    - Session UID
    - Enqueue date
    - Protocol
    - Retry count and last retry time
    - Envelope count
    - Recipients (first 5 shown)
    - Files (first 5 shown)

- **`GET /logs`** — Searches log files for lines matching a query string.
  - Query parameters:
    - `query` or `q` - Search term to find in log files (required, at least 3 characters; a shorter one is answered with 400)
  - Response: `text/plain; charset=utf-8`
  - Searches the active log and today's/yesterday's archives, including indexed gzip archives
  - The log file location is automatically determined from the log4j2 configuration
  - Returns matching lines as plain text, at most 5000 lines or 10 MiB; when cut, the last line reads
    `... results cut at <n> lines; narrow the query`. Files are searched newest first (the live file, then today's
    rolled files by number from highest, then yesterday's), so a cut drops the oldest matches. Lines over 65536
    characters are cut to that length.
  - If no query parameter is provided, returns usage information
  - Example:

- **`GET /users`** — Returns users from the active authentication backend.
  - Response: `application/json; charset=utf-8`
  - Backend selection:
    - If `dovecot.authSql.enabled=true`, users are fetched using `dovecot.authSql.usersQuery`
    - Else if `users.listEnabled=true`, users are fetched from `users.json5`
  - Returns backend source, count, and list of user identifiers

- **`GET /users/{username}/exists`** — Checks if a specific user exists.
  - Response: `application/json; charset=utf-8`
  - Returns backend source, username, and boolean `exists`

- **`POST /users/authenticate`** — Validates posted credentials.
  - Request body: JSON
    - `username` (required)
    - `password` (required)
    - `clientIp` (optional) - address of the client whose login is checked, when the caller knows it
  - Response: `application/json; charset=utf-8`
  - Returns backend source, username, and boolean `authenticated`
  - Failed logins are throttled as described in [Failed logins](#failed-logins)

- **`GET /mail/proxy-auth`** — nginx mail proxy `auth_http` endpoint.
  - Disabled unless `proxyAuth.enabled` is set in `dovecot.json5`; requires the SQL authentication backend.
  - Request headers: `Auth-Method` (`plain` or `login`), `Auth-User`, `Auth-Pass`, `Auth-Protocol` (`imap` or `pop3`), `Client-IP`
  - Logins resolve to a canonical user (exact user, then alias or auto alias pointing at an existing user)
  - Success: `Auth-Status: OK`, `Auth-Server` (backend IP), `Auth-Port`, `Auth-User` (canonical user)
  - Failure: `Auth-Status` with a reason and `Auth-Wait` (seconds); database outages report a temporary problem
  - Failed logins are throttled as described in [Failed logins](#failed-logins), by `Client-IP` and by the mailbox the
    login resolves to, so aliases of a mailbox count together. A refused login gets
    `Auth-Status: Too many failed logins, try again later`; the delay is added to `Auth-Wait`, which nginx waits out.

### Failed logins

`/users/authenticate` and `/mail/proxy-auth` count failed logins in the API's `loginFailures` section:

```json5
loginFailures: {
  enabled: true,            // false counts nothing
  windowSeconds: 900,       // failures are remembered this long from the first
  perClient: 20,            // failures from one public client address before it is refused; 0 for no limit
  perAccountAndClient: 10,  // failures for one account from one address before that pair is refused; 0 for no limit
  delayStepMillis: 500,     // each failure for an account after the first delays its failed answers this much more
  maxDelayMillis: 5000      // longest delay, at most 9000, under Cyrus's 10 second wait for the users API
}
```

Nothing counted for an account alone refuses a login, so a device with an old password, or someone who knows the
address, cannot lock the owner out: an account is refused only from the address its failures came from, and its
failures elsewhere only delay failed answers. A right password is answered at once. Delayed answers do not hold a
worker. `perClient` does not refuse a loopback, link-local or private address: webmail, and a proxy that does not
pass the client's address on, log every user in from one such address, and refusing it would lock them all out.
Those addresses are refused per account only. Refusals need the client's address: nginx sends it to `/mail/proxy-auth` as `Client-IP`, while Cyrus checks
logins through saslauthd and PAM, which pass no address, so its `/users/authenticate` calls are only delayed; put
the nginx proxy in front of Cyrus to refuse a guessing client. With a shared limit store (`distributed-rate.json5`) the
counts are shared by every node.

- **`GET /store[/path]`** — Browse local message storage directory.
  - Path parameter: relative path within the configured storage directory
  - Response content varies based on the requested path:
    - **Directory listings**: `text/html; charset=utf-8` - Interactive HTML page with clickable links
    - **Individual .eml files**: `text/plain; charset=utf-8` - Raw email content
    - **If `Accept: application/json` is sent**:
      - Directories return JSON (`path`, `items`)
      - `.eml` files return JSON (`path`, `name`, `size`, `content`); a message that is not UTF-8 has its `content`
        base64 encoded and `contentEncoding: "base64"` added
  - Only `.eml` files are served; other file types return 404
  - Empty directories (containing no `.eml` files recursively) are not shown
  - A listing shows at most 10000 entries: folders, then the newest messages by modification time, shown by name.
    Messages are named by when they arrived, so keeping the first by name would hide the newest. When cut, the HTML
    listing says so and the JSON one adds `truncated: true`
  - Directory traversal protection prevents access outside the storage path
  - Uses the storage path configured in `storage.json5` (defaults to `/tmp/store`)
  - HTML listings use the same styling as other API endpoints
  - Examples:
    - `/store/` - List storage root directory
    - `/store/example.com/` - List subdirectory
    - `/store/example.com/user/new/renamed.eml` - View email content
    ```bash
    curl "http://localhost:8090/logs?query=ERROR"
    curl "http://localhost:8090/logs?q=session"
    ```

- **`GET /health`** — Simple health check endpoint; the built-in container health check uses it.
  - Response: `application/json; charset=utf-8`
  - Returns: `{"status":"UP","uptime":"0d 0h 5m 32s"}` with HTTP 200 when `UP`, otherwise 503; see [Health status](#health-status)
  - This endpoint is always accessible without authentication and never includes statistics

Examples
--------

- Execute from a JSON body (minimal example):
  - Bash/Linux/macOS:
    ```
    # Note: Use single quotes to avoid Bash history expansion (e.g., '!') and simplify quoting.
    curl -X POST \
        -H "Content-Type: application/json" \
        -d '{"mx":["127.0.0.1"],"port":25,"envelopes":[{"mail":"tony@example.com","rcpt":["pepper@example.com"],"subject":"Urgent","message":"Send Rescue!"}]}' \
        "http://localhost:8090/client/send"
    ```
  - Windows CMD:
    ```bat
    set "DATA={\"mx\":[\"127.0.0.1\"],\"port\":25,\"envelopes\":[{\"mail\":\"tony@example.com\",\"rcpt\":[\"pepper@example.com\"],\"subject\":\"Urgent\",\"message\":\"Send Rescue!\"}]}"
    curl -X POST -H "Content-Type: application/json" -d %DATA% "http://localhost:8090/client/send"
    ```
  - PowerShell:
    ```powershell
    $body = '{"mx":["127.0.0.1"],"port":25,"envelopes":[{"mail":"tony@example.com","rcpt":["pepper@example.com"],"subject":"Urgent","message":"Send Rescue!"}]}'
    Invoke-RestMethod -Method Post -Uri 'http://localhost:8090/client/send' -ContentType 'application/json' -Body $body
    ```


Library Usage
=============

`ServiceEndpoint` can be used as a standalone library in other Java applications to expose configmetrics and monitoring endpoints.

Basic Usage
-----------

To integrate `ServiceEndpoint` into your application:

```java
import com.mimecast.robin.endpoints.ServiceEndpoint;

// In your application initialization method:
ServiceEndpoint serviceEndpoint = new ServiceEndpoint();
serviceEndpoint.

        start(8080); // Start on port 8080.
```

The endpoint will expose all standard service endpoints (`/config`, `/config/reload`, `/metrics`, `/metrics/prometheus`, `/metrics/graphite`, `/system/env`, `/system/sysprops`, `/system/threads`, `/system/heapdump`, `/health`, etc.) on the specified port when using ServiceEndpoint directly.

Health status
-------------

Both `/health` endpoints (service `:8080` and API `:8090`) report the same status, computed by `com.mimecast.robin.main.HealthStatus`:

| Status | HTTP | Meaning |
|--------|------|---------|
| `STARTING` | 503 | Startup has not finished, or an SMTP listener has not bound yet. |
| `UP` | 200 | Startup finished and every configured SMTP listener (`smtpPort`, `securePort`, `submissionPort`) is accepting connections. |
| `DOWN` | 503 | An SMTP listener failed to bind (for example, the port is in use) or stopped accepting connections. |
| `STOPPING` | 503 | The server is shutting down. |

Dependencies such as the queue database, Rspamd or Dovecot do not affect the status, so an outage there does not mark Robin unhealthy and restart it while it can still accept and defer mail. The public body contains only `status` and `uptime`; uptime is measured from JVM start.

The container image checks this status using its `--health` mode; see [Container health check](../user/server.md#container-health-check).

Extending ServiceEndpoint
-------------------------

To create a custom service endpoint with application-specific statistics, extend `ServiceEndpoint`:

```java
import com.mimecast.robin.endpoints.ServiceEndpoint;
import com.mimecast.robin.main.HealthStatus;
import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;

public class CustomServiceEndpoint extends ServiceEndpoint {
    @Override
    protected void handleHealth(HttpExchange exchange) throws IOException {
        // Keep the shared status and HTTP code so every /health endpoint agrees.
        HealthStatus.State state = HealthStatus.current();
        String customStats = "{}"; // Your custom JSON metrics here.
        String response = String.format("{\"status\":\"%s\",\"uptime\":\"%s\",\"customData\":%s}",
                state, HealthStatus.uptime(), customStats);

        sendResponse(exchange, HealthStatus.httpCode(state), "application/json; charset=utf-8", response);
    }
}
```

Protected Methods and Fields
----------------------------

`ServiceEndpoint` provides the following protected members for extension:

- `protected HttpServer server` - The underlying HTTP server instance for context creation.
- `protected void handleHealth(HttpExchange exchange)` - Override to customize the `/health` endpoint. Use `HealthStatus` for the status, uptime and HTTP code.
- `protected void createContexts()` - Override to customize the HTTP context creation.
- `protected void sendResponse(HttpExchange exchange, int code, String contentType, String response)` - Send HTTP responses.
- `protected void sendError(HttpExchange exchange, int code, String message)` - Send HTTP error responses.

API Endpoint Architecture
-------------------------

The API endpoint functionality is organized into focused handler classes following the Single Responsibility Principle:

| Handler Class | Path | Responsibility |
|---------------|------|----------------|
| `ApiEndpoint` | `/`, `/health` | Server setup, landing page, health check |
| `ClientSendHandler` | `/client/send` | Immediate SMTP message sending |
| `ClientQueueHandler` | `/client/queue` | Enqueueing messages for later relay |
| `QueueOperationsHandler` | `/client/queue/*` | Queue info, listing, delete, retry, bounce, adopt |
| `UsersHandler` | `/users/*` | User listing, existence, authentication |
| `StoreHandler` | `/store/*` | Storage browsing and mutation |
| `LogsHandler` | `/logs` | Log file searching |

### Store Handler Decomposition

The `StoreHandler` delegates to three internal helper classes for Maildir operations:

- `StoreFolderOperations` — Folder creation, rename, delete, copy, move, properties
- `StoreMessageOperations` — Message move, read-status, mark-all-read, delete-all, cleanup
- `StoreDraftOperations` — Draft creation, update, delete, attachment management

### Shared Utilities

Common functionality is centralized in `ApiEndpointUtils`:

- Request parsing (`parseQuery`, `readBody`, `parseJsonBody`)
- Response formatting (`escapeHtml`, `escapeJson`)
- File upload handling (`isRawUploadRequest`, `readUploadedEmlBytes`, `persistUploadedEml`)
- Case configuration building (`buildCaseConfig`)
- Shared Gson instances with exclusion strategies

### Handler Interface

All handlers implement or follow the `ApiHandler` interface pattern:

```java
public interface ApiHandler {
    void handle(HttpExchange exchange) throws IOException;
    String getPath();
}
```

This enables consistent registration and potential future plugin-based endpoint extensions.
