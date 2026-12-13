# Gemini Chat access to Proxenos Workspaces

Proposed implementation, 2026-12-13. Give an eligible personal Gemini Chat user
the same 15 tools, Access Levels, Operation outcomes and local controls as ChatGPT.
Both can use one Runtime concurrently. The release target includes writes, Commands
and file transfers. A synthetic handshake is an implementation milestone only.

## Availability and release decision

[Google's custom app instructions](https://support.google.com/gemini/answer/17209137?hl=en)
currently require a US user aged 18 or older, a personal account, English and History on.
No Cyprus or EU date is confirmed. Recheck that page and the
[release notes](https://gemini.google/release-notes/) before live testing. An announcement
for one EU country establishes eligibility there only. Record the country, account type,
date and result of adding a custom MCP URL. Keep Cyprus support unverified until an
eligible account there completes the end-to-end check below.

Use the official Gemini web app. Exclude browser automation, location workarounds,
Antigravity credentials, paid model API calls and automatic quota switching. Google
controls usage accounting. A successful tool call alone cannot establish which quota
was charged.

## Connection and trust

1. First prove interoperability with a disposable server returning synthetic data.
   Follow Google's [HTTPS requirements](https://developers.google.com/connected-apps/gpc/prerequisites)
   and [Developer Mode guide](https://developers.google.com/connected-apps/mcp/dev-mode/usage).
   Verify the personal custom app flow supports authenticated discovery and calls.
   Record the OAuth discovery and client registration method, redirects, token renewal,
   revocation, negotiated MCP version and accepted schemas. Published app support alone
   is insufficient evidence. If authentication fails, stop before exposing a Workspace.
2. Use an operator-managed HTTPS gateway on the Runtime host for the first release. It owns
   TLS and OAuth validation. Pin the issuer, audience, owner identity and
   the authorization for the complete catalog. Deny insufficient scope. The local
   Access Level still limits each Workspace.
   Reject missing, expired, revoked or invalid credentials on every MCP request before
   forwarding. Bind sessions to the owner. Reject unexpected hosts and untrusted
   browser origins. Enforce request size, concurrency and time limits. Verify rejection
   with the gateway used in the live test. Document its exact configuration before release.
3. Forward only Streamable HTTP at `/mcp` to the Gemini Unix socket in the
   dedicated directory described below. Set the upstream Host to the configured LogicalHost.
   Keep the existing ChatGPT socket and management socket unreachable through the
   gateway. Never accept a client-supplied Origin as the Operation's provenance.
   The gateway can see file contents and must be trusted by the user. Disable logging of bodies,
   Authorization headers and session identifiers. Keep TLS and OAuth secrets under
   the gateway account, outside the checkout and inaccessible to the Runtime user.
   Keep the existing OpenAI credentials file and parser unchanged.
4. Start disabled on new installations and upgrades. Enabling Gemini locally
   authorizes one owner to use all current and future Workspaces at their actual
   Access Levels. Show the complete exposure before confirmation, including Root
   paths, potential History retention and the full Linux account authority of
   Command. Disable closes the listener and sessions and blocks new Deliveries.
   Already admitted Operations continue as on Disconnect. Stop retains its existing
   meaning for both clients. Unlink immediately invalidates the local
   owner binding. No previously returned data can be recalled.

### Gateway isolation and relinking

Run the gateway under a separate Linux UID. Provision a dedicated directory
outside the existing 0700 Runtime directory, owned by the Runtime user with a
gateway-only group, setgid and mode 2710. Bind the socket privately and grant
0660 only after checking owner and group. Require the configured gateway UID via
`SO_PEERCRED` before accepting HTTP. Prove this with the chosen Ktor transport
or add a peer-checking Unix listener before enabling it. Check Host, browser
Origin and streamed body limits again at the listener. Never relax permissions
on the existing sockets. Commands still control the Runtime user's account.

For each link, generate a fresh nonsecret binding ID locally. Pin it to one
issuer and subject in the gateway configuration. Strip caller-supplied binding
headers and inject the configured ID only after authentication. Reject absent
or mismatched IDs and bind each session immutably to its original ID. A change
of owner requires unlinking. Invalidate the ID durably before reporting local
unlink complete, even if the gateway is offline. Show external revocation as
pending until the operator revokes the grant and sessions at the gateway and
issuer. Require a fresh grant and proof the old credentials fail before relinking.
Keep unresolved entries from the old binding available for local acknowledgement.

## Catalog contract

Use the same core OperationCatalog and argument validation for both clients.
Preserve defaults, limits, annotations, errors and structured and text results.
Adapter changes may translate host representations only. Verify each row over MCP.

| Access | Tools | Required behavior |
| --- | --- | --- |
| Discovery | `list_workspaces` | Same names, Roots, Access Levels and Git status as ChatGPT. |
| Read | `list_directory`, `read_file`, `read_files`, `search` | Preserve paging, batch errors, ranges and bounded output. |
| Read | `git_status`, `git_diff`, `git_log` | Preserve Scoped results for a Root nested in a repository. |
| Write | `write_file`, `edit_file`, `create_directory` | Preserve overwrite and parent rules, edit previews, conflicts and atomicity. |
| Command | `run_command` | Same working directory, output, timeout, cancellation and promotion rules. Command can affect files outside the Root. |
| Command | `get_result` | Same polling and claim behavior for the originating client's Handle. |
| Write and Read respectively | `import_attachment`, `export_file` | Original PNG and PDF bytes in both directions up to 1 MiB, with integrity checks and optional PNG vision output. |

### File transfer compatibility

Prove both directions first with disposable files in the personal Gemini app.
Identify the documented host-supplied reference, permitted download origins, expiry
and output representation that produces a downloadable original. Confirm both
size and SHA-256 independently. A thumbnail or model-generated URL fails this test.
Keep OpenAI-specific file metadata and trusted hosts on the ChatGPT path. Translate
Gemini references and results at the MCP seam. Bind download policy to the trusted
Origin and apply the [existing transfer safeguards](../../ATTACHMENTS.md), including
address checks, redirect refusal, streaming limits, signature checks and redaction.
Pass the bound Origin through dispatch to select separate trusted host lists.
Check admission and Delivery before network access. Never accept arbitrary URLs.
If Gemini supplies inline bytes, bound them before decoding and retain only their
digest and comparison metadata in Delivery records.

If Google cannot supply or return original files, record the missing contract and
keep the affected tool out of live discovery. Mark parity blocked and report the
gap before release. Never silently substitute text or claim full support.

## Runtime changes

- In `:runtime` Main keep the ChatGPT wiring and add a second `McpEndpoint` with
  its own socket and `pipeline.operationsFor(Origin.Gemini)`. Isolate listener
  failures. Use one registry, Activity history, mutation locks and Operation pipeline.
  Inject listener lifecycle callbacks from `:runtime` into management so `:core`
  stays independent of `:mcp`. Validate socket path length, reject collisions,
  acquire the socket instance lock and clean up owned sockets on Disable and Stop.
- Support Gemini-only installations. Make OpenAI credentials and tunnel executable
  conditional in Configuration, setup checks and GUI auto-start. Keep refusing
  invalid explicitly enabled configurations without silently exposing another
  client. Replace `tunnel.join()` as process lifetime with a Runtime shutdown
  signal. Run the tunnel only when configured. Keep secrets out of Command
  environments. Persist explicit enablement across restarts. Explain before
  enabling either boot startup or Gemini that both together expose Workspaces
  before login, subject to gateway availability (ADR 15).
- On Disable atomically close admission before shutting down transport. Run
  admitted work in a Runtime-owned scope independent of HTTP cancellation.
  Track response loss for non-command Operations too. Mark completed replies
  known to be lost as Undelivered and settle on successful repeat Delivery.
  Preserve normal promotion, Stop and Lost semantics. Test a delayed write and
  an import through listener shutdown, including the actual effects on disk.
- Add Gemini to `:core-api` Origin and update persistence, Activity and both
  frontend readers. Preserve existing serialized values. Check older frontend
  compatibility and follow [ADR 13](../../adr/0013-tui-status-json-is-a-versioned-contract.md)
  for versioned status changes. Update [domain language](../../../CONTEXT.md)
  for both clients when implementing. Require matching Runtime and frontend
  releases. Restart them together on upgrade. Guard unknown Origins when folding
  Activity and never classify them as local. Older releases use `Origin.valueOf`
  and cannot read Gemini entries. Document a pre-upgrade state backup and require
  an offline compatible export before downgrade. Never discard newer Activity.
- Keep one Access Level per Workspace. Enforce it in the core at admission,
  including on established sessions. None stays absent from discovery and error
  suggestions and returns `NoSuchWorkspace`. Broken retains `WorkspaceBroken`
  per [ADR 6](../../adr/0006-a-withheld-workspace-reads-as-absent.md). Preserve
  confinement for path Operations. Management remains local.
- In `:core` bind Gemini Delivery records and Handles to the authenticated owner
  binding and Origin. Keep that binding stable across reconnects and token renewal,
  rotate on unlink, and preserve legacy ChatGPT and local behavior. Check ownership
  before returning or settling any recorded result. Foreign Handles look unknown.
  Keep local Activity inspection and acknowledgement available. Persist ownership
  on Activity open records and in-flight Commands. Append a durable promotion
  fact before issuing a Gemini Handle so restart recovery can verify it.
  In both paths of
  `CommandRuntime.collect`, verify the entry is a promoted Command and the caller
  owns it before comparing Workspace names or recording a claim. Return
  `NoSuchHandle` for foreign or invalid entries. Never infer Gemini ownership
  for historical entries.
- Keep the caller-supplied key from [ADR 4](../../adr/0004-caller-supplied-key-for-repeat-deliveries.md).
  Within the binding, require the existing request_id on mutations. Resolve repeats
  before fresh admission even after an Access Level reduction. Return the original
  reply or Handle without repeating effects. Keep argument mismatch, failed claim
  release, Uncertain, Lost, Undelivered and Unclaimed behavior. Never automatically
  issue a fresh key after a timeout. Measure Gemini's call deadline and transport
  redelivery with synthetic work before choosing the promotion budget.
- Select promotion budgets by Origin. Keep ChatGPT's 45 seconds. Measure the
  Gemini deadline with reply headroom and bound search, Git and import work
  accordingly. Verify maximum text and binary envelopes through the gateway.
- Amend ADR 4 before implementation to partition the Runtime-wide key space.
  Keep the existing ChatGPT and local namespace. Give Gemini independent key
  and reply capacities per binding so it cannot evict ChatGPT records.
  An independent HTTPS gateway can outlive the Runtime. Disable gateway retries
  and buffering of mutation requests.
  Before any new Gemini mutation can take effect, durably reserve a keyed digest
  of the owner binding and request_id under the Runtime state directory. Serialize
  claims with the in-memory Delivery store. Release only on confirmed failure with
  no effects. After restart refuse an already reserved key with an explicit
  instruction to inspect Activity before acting again. Never reconstruct success
  from a reservation. Keep reply bodies in memory only. Fail closed on storage
  errors or capacity exhaustion. Document the bound and local recovery procedure
  before shipping. Keep ChatGPT's in-memory retention unchanged.
- In `:mcp` render from the core catalog. Keep provider metadata, catalog fingerprints,
  refresh evidence and acknowledgement independent. Check the real Gemini schema
  and confirmation flow for destructive tools and Commands. Treat annotations as
  hints. Enforce Access Levels regardless of the host's prompts.
  Preserve the exact ChatGPT fingerprint input and existing connector file.
  Store Gemini acknowledgement separately against its actual rendered catalog,
  including translated descriptions, schemas, metadata and tool omissions.
  Exercise `outputSchema`, references, unions, nullability and structured errors.
  Permit equivalent schema rewrites only after checking accepted and rejected
  inputs and both reply forms. Loss of validation or structured results blocks
  parity.

## Setup and local controls

Provide setup, status, enable, disable, unlink and catalog refresh guidance in
both TUI and GUI. Show which clients each Access Level change affects. Keep
Connected and Disconnect specific to OpenAI. Show Gemini listener state, last
successful Root listing and last Operation separately. A bound socket proves local
readiness only. Closing a frontend leaves the Runtime serving. Display the Origin
in Activity and retain existing inspection and acknowledgement.
Document gateway setup, credential rotation and removal. In Gemini web, add the
HTTPS URL under Connected Apps, authorize the owner and verify discovery and a
real Operation. Document the observed refresh steps after testing.

Extend `rootListing` and `tui await-listing` with an Origin selector defaulting to
ChatGPT. Require a successful delivered `list_directory` at `.` for the chosen
Workspace and unchanged Root, current Runtime start, current link and setup window.
A gateway login or `tools/list` alone cannot satisfy this check. Use exhaustive
Origin labels in both frontends and revise shared setup and boot wording.

Use version 2 of `tui status --json` for the new contract. Add `openaiConfigured`
and a `gemini` object with enabled, listener, lastRootListingAt, lastOperationAt
and revocationPending fields. With a running Gemini-only Runtime, report
`openaiConfigured=false` and null tunnel and connector readings. Preserve the
absent Runtime distinction and document the version transition for consumers.

## Delivery and release checks

1. Prove OAuth, tool schemas, confirmations, timeouts and original file transfer
   against synthetic data before connecting real Workspaces. Test invalid, expired,
   revoked and wrong-owner credentials, unreachable control routes, session replay,
   oversized requests, wrong peer UID, forged binding, offline unlink, old tokens
   after relinking and log redaction.
2. Run the same behavior cases through both real Unix sockets on equivalent
   temporary Workspaces. Exercise every catalog row at its required level and below,
   None, Broken, changed levels mid-session, symlink escapes, concurrent edits and
   independent client shutdown. Compare effects on disk as well as replies.
3. Drop a mutation reply and repeat the same key concurrently. Verify one effect
   and one Activity entry. Use that key from the other client and verify independent
   execution. Test foreign Handle refusal, promotion and retrieval, disable during
   work, Stop, abrupt death, restart, unlink and reauthorization.
4. Run `./gradlew build`. Upgrade an existing installation. Verify unchanged
   ChatGPT setup and catalog acknowledgement, old Activity, both frontend flows
   and Gemini disabled by default. Exercise each client while the other is down.
   Install without OpenAI credentials or executable. Test boot before login,
   matching frontend versions, status JSON, setup evidence and rollback handling.
5. On an eligible account use disposable Workspaces to exercise every row through
   Gemini Chat, including a Command with an observable single effect, promoted
   result retrieval and original PNG and PDF round trips at the limit. Measure
   the serialized 1 MiB PNG export with `vision=true` against the 3 MiB envelope
   and Gemini's observed ceiling. Verify the downloadable original as well. Refuse
   cap-plus-one without changing the destination. Revoke authorization and verify
   the same chat cannot obtain a changed marker. Record redacted evidence, region,
   observed host limits and any gaps. Require all rows before claiming parity.
