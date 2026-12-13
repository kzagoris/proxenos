# Gemini Chat HTTPS Gateway Setup and Operations

Proxenos serves Gemini Chat over a dedicated local Unix domain socket. For the first release, an
operator-managed HTTPS gateway on the Runtime host terminates TLS and OAuth and forwards only
Streamable HTTP requests at `/mcp` to that socket.

## 1. Isolation and Socket Provisioning

Run the gateway under a dedicated Linux user account (distinct from the Runtime user) and a
gateway-only group:

```bash
sudo groupadd --system proxenos-gemini
sudo useradd --system --gid proxenos-gemini --no-create-home --shell /usr/sbin/nologin proxenos-gemini-gw

# Provision a dedicated socket directory outside the Runtime's 0700 directory:
sudo mkdir -p /run/proxenos-gemini
sudo chown "$USER:proxenos-gemini" /run/proxenos-gemini
sudo chmod 2710 /run/proxenos-gemini
```

When the Runtime binds `gemini_socket` inside `/run/proxenos-gemini`, it binds privately (`0600`),
verifies the socket's owner and group, and only then grants `0660`. On every accepted connection,
the Runtime checks the peer UID with `SO_PEERCRED` against `gemini_gateway_uid` before reading any
HTTP bytes.

Never relax permissions on the existing ChatGPT MCP socket or management control socket, and never
route either of them through the gateway.

## 2. Runtime Configuration (`config.toml`)

Add the Gemini settings to `$XDG_CONFIG_HOME/proxenos/config.toml`:

```toml
gemini_socket = "/run/proxenos-gemini/mcp.sock"
gemini_gateway_uid = 995 # UID of proxenos-gemini-gw (`id -u proxenos-gemini-gw`)
gemini_logical_host = "proxenos-gemini.internal"
# Optional:
# gemini_allowed_origins = "https://gemini.google.com"
# gemini_command_budget_seconds = 45
# gemini_reservation_quota = 4096
# gemini_max_body_bytes = 4194304
```

Gemini starts **disabled** on new installations and upgrades. Enabling it locally generates a
fresh nonsecret binding ID (shown in the TUI/GUI and `tui status --json`).

## 3. Gateway Requirements

Configure the HTTPS gateway (for example, nginx/Caddy with an OAuth2/OIDC validation layer) to:

1. **Terminate TLS and validate OAuth on every `/mcp` request** before forwarding. Pin the issuer,
   audience, single owner identity (`sub`), and required scopes. Reject missing, expired, revoked,
   or wrong-owner credentials.
2. **Forward only `/mcp`** to `unix:/run/proxenos-gemini/mcp.sock`. Return `404` for all other
   paths.
3. **Set upstream `Host`** to `gemini_logical_host` (`proxenos-gemini.internal`). Reject
   unexpected external `Host` headers and untrusted browser `Origin` headers.
4. **Strip caller-supplied `X-Proxenos-Binding`** and inject the configured local binding ID only
   after OAuth authentication succeeds.
5. **Disable retries and request buffering** on `/mcp` so mutation requests are never silently
   replayed by the proxy layer.
6. **Enforce request size, concurrency, and timeout limits** (default Runtime ceiling is 4 MiB).
7. **Disable logging of request/response bodies, `Authorization` headers, and session IDs.**
8. **Store TLS and OAuth secrets under the gateway account**, outside any checkout and unreadable
   by the Runtime user.

## 4. Linking, Refreshing, Unlinking, and Credential Rotation

- **Enable & Link:** Enable Gemini in the TUI or GUI (after reviewing the complete Workspace
  exposure, History retention, and Command authority). Copy the generated `bindingId` into the
  gateway's `X-Proxenos-Binding` header configuration, reload the gateway, add the HTTPS `/mcp`
  URL in Gemini web under Connected Apps, and verify with `tui await-listing <workspace> --origin gemini`.
- **Catalog Refresh:** When the Gemini catalog changes, refresh or recreate the custom app in
  Gemini web and acknowledge the updated Gemini catalog in the TUI or GUI.
- **Unlink & Revocation:** Unlinking in the TUI or GUI immediately and durably invalidates the
  local binding ID and closes the listener, even if the gateway is offline. External revocation is
  shown as **pending** until you revoke the OAuth grant/sessions at the issuer and remove the old
  binding from the gateway, verify old tokens fail, and confirm revocation in the TUI or GUI.
  Relinking requires a fresh grant and generates a fresh binding ID.
- **Removal:** Disable/unlink Gemini in the TUI or GUI, stop and remove the gateway service and its
  credentials, remove `gemini_*` keys from `config.toml`, and delete `/run/proxenos-gemini`.

## 5. Upgrade, Downgrade, and Reservation Recovery

- **Pre-upgrade backup:** Before upgrading, back up `$XDG_STATE_HOME/proxenos` (especially
  `activity` and `registry.properties`). Restart the Runtime and frontends together so their
  versions match.
- **Downgrade:** Older releases use `Origin.valueOf` and cannot read `Gemini` entries in
  `activity`. Before downgrading to a release without Gemini support, stop the Runtime and export
  a compatible `activity` file offline (never discard newer Activity without archiving it first).
- **Durable reservation capacity exhaustion (ADR 0004):** Gemini mutations reserve keyed digests
  in `$XDG_STATE_HOME/proxenos/gemini-reservations` (bounded by `gemini_reservation_quota`,
  default 4096). If the store reaches capacity or encounters an I/O error, new Gemini mutations
  fail closed. To recover: stop the Runtime, inspect Activity for any unresolved entries, archive
  or remove `gemini-reservations` (or unlink Gemini to rotate the binding), and restart the
  Runtime.
