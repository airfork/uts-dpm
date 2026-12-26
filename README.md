# UTS DPM

Backend for UTS DPM. Frontend can be found [here](https://github.com/airfork/uts-dpm-frontend).

This is a Spring Boot app built with Maven, and be run/built using the maven wrapper.
Database scripts are in [db_scripts](/db_scripts) and database settings go in [src/main/resources](/src/main/resources).
There are a few secrets that are placed in an applications.properties file in the [config](config) directory.
There is an [application.properties.example](config/application.properties.example) file that holds the expected structure.

Application is hosted on Heroku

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

# Start with a specific profile
./start.sh prod
```

The start script reads `.env` and passes the values as JVM system properties to Spring Boot.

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

## Reviewed catalog and daily AutoGen batch

Use schema 7 with the matching frontend. Stop old writers before upgrading. See [paired verification](docs/paired.md) for an isolated environment. The old catalog PUT and direct AutoGen submit routes are retired.

- Admins review the catalog at `GET /api/dpms/catalog`. The original catalog and draft are checked again at commit. Manual entry keeps using `GET /api/dpms/list`.
- Staff review the current Eastern day at `GET /api/autogen`. The service fetches shifts again before registration and execution, outside the transaction. The remote feed can still change after its final response. The database transaction checks the catalog, links, current permissions and day, then commits the exact reviewed records together.
- Both resources use `POST /requests` for registration, then `POST /requests/{id}/execute` or `/cancel` under that resource. Resolve interrupted work through `GET /requests` and `GET /requests/{id}`. Only retry the same request and input. Acknowledge a terminal result with `POST /requests/{id}/ack`.
- Old markers and days whose snapshot was removed with a recipient still block another batch. Source shift IDs remain reserved within the company even across day changes. Only confirmed employee links are reused. A different person with the same name still requires confirmation.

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
