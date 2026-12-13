# Installing Proxenos

From nothing to ChatGPT and/or Gemini Chat answering its first call on this machine. Linux only.

## Choose your client

Proxenos can serve **ChatGPT**, **Gemini Chat**, or **both concurrently** from one Runtime:

- **ChatGPT** — uses the OpenAI Secure MCP Tunnel (`tunnel-client` + `$XDG_CONFIG_HOME/proxenos/credentials`). Follow steps 1–8 below.
- **Gemini Chat** — uses a dedicated local Unix socket behind an operator-managed HTTPS gateway (no OpenAI credentials or `tunnel-client` required for a Gemini-only installation). Follow steps 1–3 below, then [docs/GEMINI_GATEWAY.md](GEMINI_GATEWAY.md) and **Connecting Gemini Chat** below.
- **Both** — configure OpenAI in steps 4–8 and add the Gemini gateway settings from [docs/GEMINI_GATEWAY.md](GEMINI_GATEWAY.md) to `config.toml`. Both clients share one Workspace registry, Access Levels, and Activity history.

In the desktop app (`bin/gui`), Step 1 of the guided setup wizard lets you pick **ChatGPT**, **Gemini**, or **Both**.

The distribution is one directory tree. Every path below that starts with `bin/` or `docs/` is
inside it, which these instructions put at `~/.local/opt/proxenos/`:

```
bin/runtime                the Runtime: serves ChatGPT, owns the tunnel child
bin/tui                    the terminal frontend; starts the Runtime when it is not running
bin/gui                    linux-x64 only: desktop frontend
bin/install-desktop-entry  linux-x64 only: opt-in application menu entry and icon
bin/wizard                 the Platform-dashboard half of first run; writes the credentials file
bin/install-tunnel-client  downloads tunnel-client and verifies it against SHA256SUMS.txt
lib/                       the jars the launchers share
docs/INSTALL.md            this file
docs/THIRD-PARTY.md        generated notices from the resolved runtime classpaths
docs/systemd/              a reference systemd user unit for optional boot startup
jre/                       the Java runtime the launchers use: bundled in linux-x64, an optional link in a portable tree
share/icons/               matching desktop SVG and ChatGPT plugin PNG
VERSION                    the release this tree is
```

`tunnel-client` is **not** in it, and it is not committed to this repository either. Step 4 fetches
the official binary and checks it before anything runs it, from the GUI or a terminal.

## 1. What the machine needs

- **Linux on x86_64 or arm64**, with Bash, standard coreutils, and `setsid` (usually in util-linux).
- **A normal login session with `XDG_RUNTIME_DIR` set**, for the Runtime’s private sockets.
- **Outbound HTTPS** and a ChatGPT workspace with developer mode and access to OpenAI Platform
  tunnels. Creating a tunnel requires Tunnels Read + Manage; using it requires Read + Use.
  See the [official tunnel guide](https://developers.openai.com/api/docs/guides/secure-mcp-tunnels).
- **Java 26 or newer, unless you use the linux-x64 archive**, which carries its own and ignores
  `JAVA_HOME`. The code is compiled for Java 26 (class file version 70), so an older
  Java refuses it with `UnsupportedClassVersionError … class file version 70.0`. Java 26 is a
  six-month release that no longer receives updates, and no long-term-support release is new
  enough yet, so install the newest Java release your distribution or
  [Eclipse Temurin](https://adoptium.net/temurin/releases/) offers. A headless runtime is enough.
  The launchers use the tree's `jre/` when there is one (see step 3), else `JAVA_HOME`, else
  `java` on `PATH`. Check with `java -version`.
- **`curl` or `wget`, `unzip` and `sha256sum`** — only for step 4.
- **`git`**, only if you want the three Git tools. Without it they answer as if there were no
  repository, and everything else works.
- **A terminal** for `bin/tui` and `bin/wizard`, and a browser for the OpenAI dashboards.
- **For `bin/gui`: x86_64, X11 or XWayland, libGL, libX11 and fontconfig.** Native Wayland without
  XWayland is unsupported. The folder chooser uses an XDG desktop portal when available; the
  Root field remains editable without one. The GUI has been tested on Omarchy/Hyprland only.
  Screen readers are unsupported. Its startup diagnostics are in
  `$XDG_RUNTIME_DIR/proxenos/gui.log`.

The GUI follows the JVM's density, which on X11/XWayland uses integer `GDK_SCALE`, even if
that differs from the monitor's scale. Set `gui_scale = 1.5` in
`$XDG_CONFIG_HOME/proxenos/config.toml` (or `~/.config/proxenos/config.toml` when unset) for
an absolute density of 1.5 pixels per dp. It scales the content and initial window together;
restart the GUI to apply it. A finite positive number is required; an invalid value gives one
sentence in stderr and `gui.log` and follows the JVM density. The Runtime ignores the key.
If `GDK_SCALE=2` makes the GUI too large on a scale-1 monitor, use `gui_scale = 1` or fix
`GDK_SCALE`.

## 2. Get the distribution

Each [release](https://github.com/kzagoris/proxenos/releases/latest) publishes two archives:

- `proxenos-<version>-linux-x64.tar.gz`: Runtime, TUI, GUI and their Java runtime, for x86_64.
- `proxenos-<version>.tar.gz`: Runtime and TUI, for any architecture, on your Java 26 or newer.

Download one together with `SHA256SUMS`, and check it before unpacking:

```sh
sha256sum --check --ignore-missing SHA256SUMS   # must print your archive name followed by OK
```

The archives also carry a build provenance attestation, which proves they were built by this
repository's release workflow rather than only that they match a list published beside them:

```sh
gh attestation verify proxenos-<version>-linux-x64.tar.gz --repo kzagoris/proxenos
```

Or build it from a checkout. The build brings its own JDK 26 toolchain if the machine has none
, so this needs only a JDK to launch Gradle:

```sh
git clone https://github.com/kzagoris/proxenos.git
cd proxenos
./gradlew distTar           # → build/distributions/proxenos-0.0.0-dev.tar.gz
./gradlew bundledDistTar    # → build/distributions/proxenos-0.0.0-dev-linux-x64.tar.gz
```

`./gradlew installDist` lays out a development tree with the GUI in
`build/install/proxenos/`; it uses your installed Java 26 or newer. The linux-x64 archive adds `jre/`.

## 3. Unpack it

```sh
mkdir -p ~/.local/opt
tar -xzf proxenos-<version>-linux-x64.tar.gz -C ~/.local/opt
mv ~/.local/opt/proxenos-<version>-linux-x64 ~/.local/opt/proxenos
```

The checkout is not needed to run the installed application.

On the portable archive, if your default `java` is older than 26 but a newer one is installed
beside it, link that Java's home into the tree as `jre/` rather than changing the machine's
default or exporting `JAVA_HOME` in a profile:

```sh
ln -s /usr/lib/jvm/java-27-openjdk ~/.local/opt/proxenos/jre   # the home that holds bin/java
```

Every launcher uses `jre/bin/java` when it is there, however it is started, a systemd unit
included. Replacing the tree on upgrade removes the link, so make it again.

The tree must stay together: `bin/tui` starts the Runtime it finds at `bin/runtime` beside it. To
type `tui` from anywhere, link the launcher rather than copying it — the launcher follows the
link back to its own tree:

```sh
mkdir -p ~/.local/bin
ln -s ~/.local/opt/proxenos/bin/tui ~/.local/bin/tui
```

For an application menu entry, run this from the linux-x64 tree:

```sh
~/.local/opt/proxenos/bin/install-desktop-entry
```

It writes `~/.local/share/applications/proxenos.desktop` and a matching icon under
`~/.local/share/icons/hicolor/`, or under `$XDG_DATA_HOME` when set. The entry uses the tree's
absolute `bin/gui` path. Run the installer again after moving the tree to update that path.
This is opt-in and does not create an autostart entry.
The running window uses the same Proxenos icon even without the menu entry. After upgrading,
run the installer again to refresh an existing menu icon.

## 4. Install tunnel-client, verified

On linux-x64, open **Proxenos** from the application menu or run `bin/gui`. In
**Welcome → Before you start**, choose **Install tunnel-client** if the requirement is missing.
The GUI shows installer progress and details, prevents concurrent installs, and automatically
rechecks requirements after success. If it fails, correct the reported problem and click
**Install tunnel-client** again. **Check local requirements** only checks; opening setup never
installs anything. An already available executable needs no installation.

This runs the distribution’s existing pinned, checksum-verified installer, with no root access,
`PATH` changes, or Runtime startup. It honours `state_dir` from `config.toml` as well as the
environment overrides. If you configured a missing `tunnel_client` explicitly, correct or remove
that override first so the Runtime can discover the installed client.

For the terminal flow, run the same installer directly:

```sh
~/.local/opt/proxenos/bin/install-tunnel-client
```

It downloads the release this build pins — `tunnel-client` **v0.0.14**, from
[openai/tunnel-client](https://github.com/openai/tunnel-client/releases/tag/v0.0.14) — together
with that release's `SHA256SUMS.txt`, and refuses to install unless the archive's SHA-256 matches
its line there. A missing line is a refusal, not a pass. Nothing is written until the check
passes, and it says the hash it checked.

**Where it lands: the state directory's `tools/`**, which is
`$XDG_STATE_HOME/proxenos/tools/tunnel-client`, else
`~/.local/state/proxenos/tools/tunnel-client`. Not `PATH`. The Runtime looks on `PATH`
first and in `tools/` second, and `tools/` is the place that:

- needs no root and no edit to a shell profile;
- is found the same way whether the Runtime was started from a terminal, by `bin/tui`, or by a
  systemd `--user` manager whose `PATH` is short;
- sits beside the rest of the Runtime's per-user state, and goes when it goes.

A `tunnel-client` you already keep on `PATH` still wins, and the installer says so if it sees one.
If you moved the state directory with `PROXENOS_STATE_DIR`, the installer honours it; a
`state_dir` set only in `config.toml` is not read by the installer, so set the variable for that
one run.

**By hand**, if you would rather not run a script that downloads things:

The following block runs in a subshell that stops on any download, checksum, or extraction
failure. It checks exactly the requested archive and installs only after successful extraction.

```bash
(
  set -euo pipefail
  v=0.0.14; a=amd64     # arm64 on an ARM machine
  base=https://github.com/openai/tunnel-client/releases/download/v$v
  archive=tunnel-client-v$v-linux-$a.zip
  work=$(mktemp -d)
  trap 'rm -rf "$work"' EXIT
  cd "$work"
  curl -fLO "$base/$archive" -fLO "$base/SHA256SUMS.txt"
  awk -v name="$archive" '$2 == name || $2 == "*" name { print }' SHA256SUMS.txt > selected.sha256
  sha256sum --check selected.sha256  # must print your archive name followed by OK
  unzip -p "$archive" tunnel-client > tunnel-client
  state="${PROXENOS_STATE_DIR:-${XDG_STATE_HOME:-$HOME/.local/state}/proxenos}"
  (umask 077 && mkdir -p "$state/tools")
  staged=$(mktemp "$state/tools/.tunnel-client.XXXXXX")
  trap 'rm -rf "$work"; rm -f "$staged"' EXIT
  install -m 755 tunnel-client "$staged"
  mv -f "$staged" "$state/tools/tunnel-client"
)
```

An absent checksum line fails the check. Other release assets are neither downloaded nor checked.
As with the installer, export `PROXENOS_STATE_DIR` if `config.toml` alone moves your state.

What the check proves: the archive you have is the one the release published. It does not prove
who published the release — `SHA256SUMS.txt` comes from the same place. For v0.0.14 linux-amd64
the recorded hash, measured when this design was tested, is
`15bd17e805cad39d412199115bb9e10a978dd35258a114cdf25dd2ae6681c7d3`.

## 5. Create the tunnel and write the credentials

On linux-x64, open `bin/gui` for guided setup. It walks you through creating or reusing a
Platform tunnel, associating the intended ChatGPT workspace, and saving a runtime key locally.
It then registers a Workspace at Read, shows the ChatGPT plugin settings, and waits for a
successful ChatGPT Root listing. Use **Finish later** to return to management and **Continue
setup** in Connection to resume. Progress survives closing the window; unsaved credential fields
do not. No key is included in setup progress or the ChatGPT plugin settings.

The Tunnel step includes expandable illustrated guides for the creation form, finding a tunnel
ID, editing ChatGPT workspace associations, and creating or replacing a runtime API key. Each
guide links to its official instructions; the illustrations use example values and work offline.
Create the key under [Runtime API keys](https://platform.openai.com/settings/organization/api-keys),
separately from the tunnel. Choose **Restricted**, with Tunnels **Read + Use**; the key’s owner
also needs these permissions. Reuse a saved key or create a replacement for an existing tunnel:
Platform does not reveal a previously created secret again. Keep the same tunnel ID. See
OpenAI’s [tunnel permissions and key instructions](https://github.com/openai/tunnel-client/blob/master/docs/permissions.md).

Install the tunnel client from Welcome (§4), then continue in the same window. Saving
credentials requires an absent Runtime and
writes the same mode-0600 file as the terminal wizard. To change credentials while it runs, use
**Stop Runtime…** explicitly first, then **Save & connect**. Stop ends running Operations as
Uncertain; registrations and Access Levels survive.

After a successful save, the credential fields are replaced by a saved summary; the secret is
never shown in that summary. Saving confirms local storage, while **Tunnel · Connected** confirms
the tunnel link. **Choose a Workspace** becomes the next action once Connected. If Runtime
startup is refused, the saved summary remains and the reason appears beside **Start with saved
credentials**. Use **Change credentials** to enter replacement values. A refused save keeps the
typed values available for correction.

For the terminal flow:

```sh
~/.local/opt/proxenos/bin/wizard
```

It walks the OpenAI Platform dashboard with you — create a tunnel, associate it with your ChatGPT
workspace, create a runtime key, check custom MCP access in ChatGPT settings —
and writes the one file the Runtime will not start without,
`$XDG_CONFIG_HOME/proxenos/credentials` (default `~/.config/proxenos/credentials`),
at mode `0600`. The key is read hidden and never echoed.
This happens once; re-run it to rotate the key.

## 6. Register a Workspace

Nothing is reachable until you register a directory. In the GUI, **Add Workspace** (`Ctrl+N`)
registers one; in the TUI, `[n]`; or, with the Runtime stopped:

```sh
~/.local/opt/proxenos/bin/runtime register ~/code/some-project --name some-project
```

Every Workspace starts at **Read**. Raise it in the GUI or the TUI when you mean to.

## 7. Start it, and create the connector

On the linux-x64 tree, open **Proxenos** from the application menu, or run:

```sh
~/.local/opt/proxenos/bin/gui
```

The GUI starts the Runtime if it is not running and attaches to it. Its sidebar has three
views: **Workspaces** (`Ctrl+1`), where a selected Workspace's **Access**, **Tools** and
**Registration** tabs set its level, list and **Try…** the tools ChatGPT is served, and rename,
move or forget it; **Activity** (`Ctrl+2`), with running commands, their output and **Stop
command…**; and **Connection** (`Ctrl+3`), one row each for **Runtime**, **Tunnel** and
**Connector**. The status line shows all three from every view. Closing the window leaves the
Runtime and every Access Level as they were.

On a fresh install the status line shows **Connector · Unconfirmed**. Under **Connection →
Connector** are the instructions: **use ChatGPT on the web at [chatgpt.com](https://chatgpt.com/)**,
open **Plugins from the main sidebar → Add → Add custom MCP server**, set **Connection** to
**Tunnel**, enter **the same tunnel ID from the tunnel you created in OpenAI Platform and saved
in Proxenos**, and choose **No authentication**. Create the plugin, review its tools, and click
**Connect** for the plugin when prompted. Select **I updated the
connector** once you have completed setup; this records your confirmation, not a
connectivity measurement. **Connection → Runtime** has **Stop Runtime…**, and **Start Runtime**
while it is stopped.

**Settings → Plugins** on the web manages installed plugins. Creation is on the main
**Plugins** page, as described in OpenAI's
[connection guide](https://developers.openai.com/plugins/deploy/connect-chatgpt). If custom MCP
access is unavailable there, check with your ChatGPT workspace administrator.

During plugin creation, use `share/icons/proxenos.png` from the unpacked Proxenos archive
as the plugin's icon. With the installation layout above, upload
`~/.local/opt/proxenos/share/icons/proxenos.png`. Both archives include this 512 × 512 PNG,
which matches the desktop icon.

From a terminal, or on the portable archive, use the TUI:

```sh
~/.local/opt/proxenos/bin/tui
```

The TUI starts the Runtime if it is not running and opens the workspace list. Use `[n]` to
add a Workspace and `[m]` to manage the selected one. `[a]` opens Activity for this Runtime
run only; previous runs stay stored in the Runtime but are not shown in either frontend.

In the TUI, `[i]` opens **Review**: one row per link — **Runtime**, **Tunnel**, **Connector** — each with
its own state, and `[Enter]` opens the selected row's detail. On a fresh install the status
line shows **Connector · Unconfirmed**; the Connector detail carries the instructions:
**ChatGPT on the web → Plugins from the main sidebar → Add → Add custom MCP server**, set
**Connection** to **Tunnel**, enter **the same tunnel ID from your OpenAI Platform tunnel**, and
choose **No authentication**. Press `[C]` there once you have
completed setup; this records your confirmation, not a connectivity measurement.
A connection failure and the tunnel's own words are on the Tunnel row and its detail. A stage
below a Runtime that is not running reads **Can't tell** rather than a fault, because there is
nothing to measure.

The Tunnel segment reads **Connected** once the tunnel's poll succeeds. `[Esc]` returns to the
workspace list, and `[q]` closes the dashboard while the Runtime keeps running. Stop the Runtime
explicitly with `[i]`, selecting the Runtime row, `[Enter]`, then `[X]` and `[y]`; `[S]` starts it
again from the Runtime detail or from the workspace list while it is not running.

## 8. The first call

In a ChatGPT conversation with your connector enabled, ask it to list your workspaces. It calls
`list_workspaces`, the call appears in Activity in the GUI or the TUI, and ChatGPT answers with the Workspace
you registered in step 6.

## Automatic startup before login

Automatic startup is off by default. Downloading, unpacking, installing a menu entry or opening
a frontend does not enable it. Without it, start the Runtime after a reboot by opening either
frontend or running `bin/tui start`; until then ChatGPT's calls fail.

In the GUI, open **Connection → Runtime → Start Runtime at boot**, then **Enable**. In the TUI,
press `i`, select Runtime, Enter, then `e` and confirm with `y`. Enabling configures the next
boot; it never restarts a Runtime that is already running. Both frontends show the actual
registration and provide Refresh; `tui status --json` includes the same facts under `startup`.

This installs a systemd user unit and enables account lingering, so the Runtime runs under
your account before login and continues after logout. Local authorization policy may require
an operating-system authentication prompt. Lingering also allows your other enabled user
services to run before login. It is left enabled when you disable Proxenos startup.

Saved Workspace Access Levels and the saved Connect/Disconnect choice apply at boot. The
Runtime does not become Connected merely by starting. The installed release, Java, tunnel
client and configuration must be accessible before login; storage unlocked only at login
cannot provide this. Commands use the user manager's environment, not your shell profile.
Selected nonsecret Proxenos path settings and Java are recorded in the unit; credentials remain
only in the existing owner-only credentials file.

**Disable** (`d` in the TUI Runtime detail) prevents future boot startup and leaves the current
Runtime unchanged. It retains the unit for supervised manual Start. **Stop Runtime** is
separate: it ends the current Runtime and running Operations, does not disable boot startup,
and is not restarted automatically. A later Start, opening a frontend or the next enabled boot
starts it again. A crash is supervised; a configuration refusal is not repeatedly restarted.

Keep the installed tree at a stable location such as `~/.local/opt/proxenos`. Replacing a release
there preserves startup. After moving it, open a frontend from the new tree and choose **Use
this installation** (`u` in the TUI) to update registration without restarting the Runtime.
Customized or external units are reported and preserved; resolve those conflicts before
using the managed setting. Review a failed unit with `systemctl --user status proxenos.service`.
The shipped `docs/systemd/proxenos.service` remains a reference for manual administration.

## Checking from a terminal, or from a coding agent

`bin/tui` has commands that look and exit, for a script or a coding agent setting Proxenos up
on your behalf. None of them starts the Runtime, raises an Access Level, confirms the connector
or prints the runtime key:

```sh
bin/tui check                                  # launcher, tunnel-client, credentials; fails unless all are there
bin/tui status --json                          # Runtime, Tunnel, Connector, Workspaces and the checks, as JSON
bin/tui register ~/code/some-project --name some-project   # at Read, while the Runtime runs
bin/tui await-listing some-project --timeout 300           # waits for ChatGPT to list that Root
```

`status --json` is a versioned contract (`"version": 1`); fields are added, never renamed.
`await-listing` prints the request to give ChatGPT, then succeeds only on a successful
ChatGPT `list_directory` of that Root made after it began — the same evidence desktop setup's
**Try it** step waits for. A **Try…** from a frontend does not count. It exits 0 on that
listing, 2 when the time runs out (wait again), and 1 with the reason when waiting cannot
succeed. `bin/tui start` and `bin/tui stop` start and stop the Runtime itself.

## Upgrading and removing

Stop the Runtime before upgrading; there is no version handshake between a frontend and a
Runtime from different trees. Stopping ends running Operations as Uncertain, so let them finish
first. Keep the old tree until the new one works:

```sh
~/.local/opt/proxenos/bin/tui stop
rm -rf ~/.local/opt/proxenos.previous
mv ~/.local/opt/proxenos ~/.local/opt/proxenos.previous
tar -xzf proxenos-<version>-linux-x64.tar.gz -C ~/.local/opt     # after checking SHA256SUMS
mv ~/.local/opt/proxenos-<version>-linux-x64 ~/.local/opt/proxenos
~/.local/opt/proxenos/bin/install-tunnel-client   # a new release may pin a newer tunnel-client
~/.local/opt/proxenos/bin/install-desktop-entry   # if you use the menu entry
```

On the portable archive, link `jre/` again if you had one (step 3). Your Workspaces, Activity
and credentials live outside the tree and stay. If the new version's tool catalog differs, the
status line shows **Connector · Unconfirmed**, because the connector in ChatGPT still holds the
old tool list. Open the plugin's **Manage** page in ChatGPT, choose **Refresh tools**, review the
tools and test in a new conversation, then select **I updated the connector** (TUI: `[C]` in the
Connector detail). Create the plugin again only if refresh fails. Once the new version works, delete `~/.local/opt/proxenos.previous`; to go back instead,
stop the Runtime and move it back into place.

To remove everything: first Disable boot startup, then stop the Runtime. If you used managed
startup, run `systemctl --user disable proxenos.service`, remove
`${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user/proxenos.service` and
`${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user/proxenos-startup.properties`, and run
`systemctl --user daemon-reload`. Leave account lingering unchanged if other user services need
it. Run `bin/install-desktop-entry --remove` from the
linux-x64 tree if you installed the menu entry, then delete `~/.local/opt/proxenos/`,
`~/.local/state/proxenos/` and `~/.config/proxenos/`, revoke the runtime key in the
Platform dashboard, and delete the connector in ChatGPT.

### Attachment tools

The PNG/PDF transfer release adds `import_attachment` (Write) and `export_file` (Read), bringing
the catalog to 15 tools. Refresh tools, review them in a new ChatGPT conversation, then acknowledge
the updated connector locally. Both directions are limited to 1 MiB; imports need genuine host
file references and exports can require ChatGPT file-materialization approval. See the
[attachment contract, limits, and expired-reference workflow](ATTACHMENTS.md).
