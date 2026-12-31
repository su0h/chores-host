<img title="Logo" alt="Logo" src="/screenshots/Chores-Logo.png">

# Chores Host (`chores-host`)

Spring Boot backend for **Chores** — providing public chore display + QR check-in endpoints alongside authenticated admin endpoints (JWT + rotating `HttpOnly` refresh cookies, supporting both local Argon2id password login and Pocket ID OIDC/OAuth 2.0 with PKCE).

## Running with Docker

```bash
docker build -t chores-host .
docker run -p 8080:8080 \
  -e DB_URL=jdbc:postgresql://host.docker.internal:5432/chores \
  -e DB_USER_NAME=postgres \
  -e DB_PASSWORD=secret \
  -e JWT_SECRET="<at-least-32-random-bytes>" \
  -e ADMIN_BOOTSTRAP_USERNAME=admin \
  -e ADMIN_BOOTSTRAP_PASSWORD="<strong-password-12+-chars>" \
  -e FRONTEND_URL=https://chores.home.arpa \
  -e CORS_ORIGINS=https://chores.home.arpa \
  chores-host
```

## Authentication & Security Configuration

The backend fails closed on startup if `JWT_SECRET` is missing/weak (< 32 UTF-8 bytes), if `CORS_ORIGINS` contains `*`, or if neither local login nor Pocket ID is properly configured.

| Variable | Default | Notes |
|---|---|---|
| `JWT_SECRET` | *(required)* | HS256 signing key, minimum 32 UTF-8 bytes |
| `JWT_ISSUER` | `chores-host` | JWT `iss` claim |
| `JWT_AUDIENCE` | `chores-admin` | JWT `aud` claim |
| `JWT_ACCESS_TTL_MINUTES` | `15` | Short-lived access JWT lifetime |
| `JWT_REFRESH_TTL_DAYS` | `7` | Rotating opaque refresh cookie lifetime |
| `JWT_MAX_SESSION_DAYS` | `30` | Absolute maximum session family lifetime across rotations |
| `JWT_REFRESH_GRACE_SECONDS` | `10` | Short grace window for concurrent refreshes of a just-rotated token (`0` disables) |
| `AUTH_COOKIE_NAME` | `chores_refresh_token` | Refresh cookie name |
| `AUTH_COOKIE_SECURE` | `true` | Set `false` only for local HTTP development |
| `AUTH_COOKIE_SAMESITE` | `Lax` | Requires same-site frontend/API; set `Strict` when served same-origin behind Nginx |
| `AUTH_LOCAL_ENABLED` | `true` | Enable/disable local username/password sign-in |
| `ADMIN_BOOTSTRAP_USERNAME` | — | Initial local admin username (used only when `admin_user` is empty) |
| `ADMIN_BOOTSTRAP_PASSWORD` | — | Initial plaintext password (min 12 chars, hashed with Argon2id on boot) |
| `ADMIN_BOOTSTRAP_PASSWORD_HASH` | — | Alternative pre-hashed password (`{argon2}...` or `{bcrypt}...`) |
| `AUTH_MAX_FAILED_ATTEMPTS` | `5` | Consecutive failures before account lockout |
| `AUTH_LOCKOUT_MINUTES` | `15` | Account lockout duration |
| `AUTH_RATE_LIMIT_MAX_ATTEMPTS` | `10` | Per-IP login attempts allowed per window |
| `AUTH_RATE_LIMIT_WINDOW_SECONDS` | `300` | Sliding window duration in seconds |
| `FORWARD_HEADERS_STRATEGY` | `native` | Enables proxy `X-Forwarded-*` handling so login rate limits track real client IPs |
| `TRUSTED_PROXIES` | *(RFC1918 + loopback CIDRs)* | Comma-separated CIDRs/regex of reverse proxies trusted for `X-Forwarded-For` |
| `FRONTEND_URL` | `http://localhost:4200` | Frontend redirect base (must match an entry in `CORS_ORIGINS`) |
| `CORS_ORIGINS` | `http://localhost:4200,http://127.0.0.1:4200,https://chores.home.arpa` | Comma-separated explicit origins (no `*`; replaces legacy `CORS_ORIGIN`) |
| `DB_DDL_AUTO` | `update` | Set `none` if applying DDL manually |
| `ERROR_INCLUDE_MESSAGE` | `never` | Avoid leaking internal exception details |

### Migrating from `CORS_ORIGIN`

The legacy `CORS_ORIGIN` environment variable (which previously defaulted to `*`) is no longer read by `chores-host`. Replace it with `CORS_ORIGINS` containing a comma-separated list of explicit `http://` or `https://` origins (wildcards are rejected because credentials/cookies are enabled).

### Reverse Proxy & Rate Limiting

`chores-host` enables `server.forward-headers-strategy=native` by default so Tomcat extracts the real client IP from `X-Forwarded-For` when running behind Traefik, Caddy, or Nginx. By default `TRUSTED_PROXIES` trusts RFC1918/private and loopback CIDRs only; in production, narrow `TRUSTED_PROXIES` to your reverse proxy's exact IP or subnet so untrusted peers cannot spoof `X-Forwarded-For`. Set `FORWARD_HEADERS_STRATEGY=none` if exposing the app directly without a reverse proxy.

### Cookie `SameSite` & Frontend/API Topology

The default `AUTH_COOKIE_SAMESITE=Lax` (and `Strict`) only sends the refresh cookie when `chores-web` and `chores-host` are **same-site** — either the same origin (e.g., proxying `/api/` through the frontend Nginx container) or sibling subdomains of the same registrable domain (e.g., `chores.example.com` and `api.example.com`). If your frontend and API live on different sites, either:
- Proxy `/api/` through the frontend origin (**recommended** — also lets you use `AUTH_COOKIE_SAMESITE=Strict`), or
- Set `AUTH_COOKIE_SAMESITE=None` together with `AUTH_COOKIE_SECURE=true` over HTTPS.

### Pocket ID (OIDC / OAuth 2.0 + PKCE) Setup

1. In Pocket ID, go to **Administration → Clients → Add client**.
2. Choose **Confidential** (recommended, with PKCE enabled) or **Public** (PKCE enforced automatically).
3. Add the Callback URL:
   `https://<your-chores-host>/api/v1.0/auth/oidc/pocket-id/callback`
   (for local dev: `http://localhost:8080/api/v1.0/auth/oidc/pocket-id/callback`).
4. Configure environment variables on `chores-host`:

| Variable | Example | Notes |
|---|---|---|
| `POCKET_ID_ISSUER_URI` | `https://id.example.com` | Base Pocket ID issuer URL |
| `POCKET_ID_CLIENT_ID` | `<uuid>` | Client ID from Pocket ID |
| `POCKET_ID_CLIENT_SECRET` | `<secret>` | Optional; omit for Public PKCE clients |
| `POCKET_ID_REDIRECT_URI` | `https://api.example.com/api/v1.0/auth/oidc/pocket-id/callback` | Must match Pocket ID exactly |
| `POCKET_ID_SCOPES` | `openid profile email groups` | Requested OIDC scopes |
| `POCKET_ID_ALLOWED_GROUPS` | `chores-admins` | Comma-separated Pocket ID groups allowed |
| `POCKET_ID_ALLOWED_EMAILS` | `admin@example.com` | Comma-separated verified emails allowed (`email_verified: true` required) |
| `POCKET_ID_ALLOWED_SUBJECTS` | — | Comma-separated OIDC `sub` values allowed |
| `POCKET_ID_ALLOW_ALL_CLIENT_USERS` | `false` | Set `true` only if relying strictly on Pocket ID's client Allowed Groups |

### Manual PostgreSQL DDL (when `DB_DDL_AUTO=none`)

```sql
CREATE TABLE IF NOT EXISTS admin_user (
    id BIGSERIAL PRIMARY KEY,
    username VARCHAR(100) NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    failed_attempts INTEGER NOT NULL DEFAULT 0,
    locked_until TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL
);

CREATE TABLE IF NOT EXISTS refresh_token (
    id BIGSERIAL PRIMARY KEY,
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    family_id VARCHAR(64) NOT NULL,
    subject VARCHAR(255) NOT NULL,
    username VARCHAR(255) NOT NULL,
    auth_method VARCHAR(32) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    family_expires_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ,
    replaced_by_hash VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL,
    ip_address VARCHAR(64),
    user_agent VARCHAR(255),
    oidc_email VARCHAR(255),
    oidc_groups VARCHAR(2000)
);

CREATE INDEX IF NOT EXISTS idx_refresh_token_family ON refresh_token (family_id);
CREATE INDEX IF NOT EXISTS idx_refresh_token_subject ON refresh_token (subject);

-- Upgrade snippet for existing refresh_token tables:
ALTER TABLE refresh_token ADD COLUMN IF NOT EXISTS family_expires_at TIMESTAMPTZ;
ALTER TABLE refresh_token ADD COLUMN IF NOT EXISTS oidc_email VARCHAR(255);
ALTER TABLE refresh_token ADD COLUMN IF NOT EXISTS oidc_groups VARCHAR(2000);
```

## API Endpoints (`/api/v1.0`)

| Group | Method & Path | Auth |
|---|---|---|
| **Public** | `GET /task-assignments` | Public |
| | `GET / POST /task-assignments/acknowledge/{taskId}` | Public (QR check-in) |
| **Auth** | `GET /auth/config` | Public |
| | `POST /auth/login` | Public (rate-limited) |
| | `POST /auth/refresh` | Refresh cookie + `X-Requested-With: chores-web` + `Origin`/`Referer` |
| | `POST /auth/logout` | Refresh cookie + `X-Requested-With: chores-web` + `Origin`/`Referer` |
| | `GET /auth/oidc/pocket-id/login` | Public |
| | `GET /auth/oidc/pocket-id/callback` | `state` + binding cookie |
| | `GET /auth/me` | `Bearer JWT` (`ROLE_ADMIN`) |
| | `POST /auth/change-password` | `Bearer JWT` (`ROLE_ADMIN`, local accounts only) |
| **Rotation** | `POST /task-assignments/shift` | `Bearer JWT` (`ROLE_ADMIN`) |
| | `POST /task-assignments/unshift` | `Bearer JWT` (`ROLE_ADMIN`) |
| **Admin CRUD** | `GET / POST / PUT /{id} / DELETE /{id}` on `/admin/persons` | `Bearer JWT` (`ROLE_ADMIN`) |
| | `GET / POST / PUT /{id} / DELETE /{id}` on `/admin/tasks` | `Bearer JWT` (`ROLE_ADMIN`) |
| | `GET / POST / PUT /{id} / DELETE /{id}` on `/admin/task-assignments` | `Bearer JWT` (`ROLE_ADMIN`) |
| | `POST /admin/task-assignments/swap` | `Bearer JWT` (`ROLE_ADMIN`) |

`DELETE /admin/persons/{id}` and `DELETE /admin/tasks/{id}` return `409 Conflict` when currently assigned unless `?unassign=true` is passed.