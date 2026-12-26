# UTS DPM

Backend for UTS DPM. Frontend can be found [here](https://github.com/airfork/uts-dpm-frontend).

This is a Spring Boot app built with Maven, and be run/built using the maven wrapper.
Database scripts are in [db_scripts](/db_scripts) and database settings go in [src/main/resources](/src/main/resources).
There are a few secrets that are placed in an applications.properties file in the [config](config) directory.
There is an [application.properties.example](config/application.properties.example) file that holds the expected structure.

Application is hosted on Heroku. **Release on hold.** Read the [startup and recovery requirements](docs/rehearsal/README.md#release-preparation--startup-hold) before preparing a production build.

When running locally, swagger docs can be accessed by visiting: http://localhost:8080/swagger-ui/index.html

## Running the Application

### Setup

Prerequisites:
- Java 21
- Docker Desktop

1. Copy the environment template:
   ```bash
   cp .env.example .env
   ```

2. Fill in the values in `.env` with your credentials

3. Start the local database:
   ```bash
   docker compose up -d postgres
   ```

### Start the Server

```bash
# Start with local profile (default)
./start.sh
```

The start script reads `.env` and passes the values as JVM system properties to Spring Boot. The production release switch is read only from the process environment. Keep it unset for local work.

If the local database was partially initialized, reset it and let the init scripts run again:

```bash
docker compose down -v
docker compose up -d postgres
```

## Running Tests

Tests use Testcontainers with PostgreSQL. Docker must be running.

```bash
# Run all tests
./mvnw test

# Run specific test class
./mvnw test -Dtest=AutogenServiceTest

# Run multiple test classes
./mvnw test -Dtest=AutogenServiceTest,MockShiftProviderTest
```

## Refresh older clients

Admins read an account at `GET /api/users/{id}/profile` and edit it at
`PATCH /api/users/{id}`. Authorized calls to `GET /api/users/{id}`
with a numeric ID and `GET /api/autogen` return HTTP 410 with
`{"message":"Refresh UTS DPM to continue."}`. Reload the paired frontend before
continuing. These old reads do not return a profile or fetch shifts.

## Reviewed catalog and daily AutoGen batch

Use schema 9 with the matching frontend. Password recovery and invitation resends require migration 014. Stop old writers before upgrading. See [paired verification](docs/paired.md) for an isolated environment. The old catalog PUT and direct AutoGen submit routes are retired.

- Admins review the catalog at `GET /api/dpms/catalog`. The original catalog and draft are checked again at commit. Manual entry keeps using `GET /api/dpms/list`.
- Staff review the current Eastern day at `GET /api/autogen/preview`. The service fetches shifts again before registration and execution, outside the transaction. The remote feed can still change after its final response. The database transaction checks the catalog, links, current permissions and day, then commits the exact reviewed records together.
- Use `/api/dpms/catalog` and `/api/autogen` as the command base paths. Under each base, register with `POST /requests`, then use `POST /requests/{id}/execute` or `POST /requests/{id}/cancel`. Resolve interrupted work through `GET /requests` and `GET /requests/{id}`. Only retry the same request and input. Acknowledge a terminal result with `POST /requests/{id}/ack`.
- Old markers and days whose snapshot was removed with a recipient still block another batch. Source shift IDs remain reserved within the company even across day changes. Only confirmed employee links are reused. A different person with the same name still requires confirmation.

## Reviewed Excel reports

Use `POST /api/datagen/preview` with `{"report":"USERS"}` or a DPM filter such as
`{"report":"DPMS","basis":"CREATED","range":"LAST_30"}`. The other basis is
`SERVICE`. Ranges include `THIS_MONTH` through today, `LAST_MONTH`, `ALL` and
`CUSTOM` with at least one inclusive ISO day (`from` or `to`). Presets use Eastern
calendar days. Admins and analysts see all users. Managers see their current roster.

Send the returned `snapshotId` and exact `filter` to `POST /api/datagen/download`.
Old GETs for `dpms` and `users` are retired. The XLSX retains header positions
and adds text account IDs at the right. Points are signed numbers. An unknown
amount stays blank. DPMs include all statuses and cannot be summed as balances.

- A preview freezes the entire authorized result for up to five minutes. No report
  rows are persisted. Each process keeps up to 128 previews with estimated limits
  of 32 MiB per preview and 64 MiB total. Use one process or route both requests
  to the same instance. Restart, eviction, expiration or a changed scope can
  return 409. Refresh and review again before downloading.
- Each process allows two concurrent captures and one download. A 503 means retry
  later. A 422 means the report exceeds a limit, including Excel cell limits or
  the 16 MiB workbook cap. The server never returns a truncated report.
- Schema 8 tracks access changes, transfers and record erasure. Workbook generation
  runs outside a transaction. Final authorization holds the writer advisory lock
  and a SHARE lock on users through response flush. Writes may briefly wait.
  Lock acquisition has a five-second timeout per statement. Output checks elapsed
  time between chunks and Tomcat uses a server-wide ten-second connection timeout.
  Rehearse slow clients and peak memory on the target instance before rollout.

## Password recovery limits

Public password recovery accepts, per rolling hour, 3 requests for each email address, 20 for each client address and 1,000 in total. An IPv6 /64 counts as one client. Requests over a limit still return 202. Admin resends have a separate allowance of 100. The client address comes from the last `X-Forwarded-For` entry, which Heroku's router adds. If another proxy is placed in front of the API, update `server.forward-headers-strategy` and the trusted proxies, or everyone behind it will share its limits.

## Mail support contact

Set `app.email.support` to a staffed address before opening production. It is empty by default.
DPM notices and balance emails name the recipient's manager. They use this address when that
manager is disabled or no longer has a manager or admin role. Without either contact, a DPM
notice stays `UNCONFIRMED` and is never retried, and a balance email is `HELD`.

## AutoGen mock mode

The autogen endpoint can operate in mock mode for local development, bypassing When2Work API calls.

### Configuration

| Property | Default | Description |
|----------|---------|-------------|
| `app.autogen-mock-enabled` | `false` | Enable mock mode |
| `app.w2w-company` | `uts` | Stable company namespace for shift IDs and employee links. Keep it fixed when rotating the API key. Use a separate namespace and database for synthetic data. |

In `application-local.properties`, mock mode is enabled by default:
```properties
app.autogen-mock-enabled=true
```

### Behavior

When enabled:
- A warning is logged at startup
- `getAssignedShifts()` returns mock data using real users from the database
- Each user gets a mock shift with cycling W2WColor assignments
- No external API calls are made

When disabled:
- Real When2Work API calls are made
- Requires valid `app.w2wKey` configuration
