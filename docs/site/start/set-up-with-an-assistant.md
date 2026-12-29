# Set up with your AI assistant

Automatic setup supports **macOS and Claude Code in an interactive terminal**. For Linux,
Windows, other assistants, or teams that install software themselves, use the
[manual install](../install.md) and [client connection instructions](../connect-an-llm.md).

## 1. Ask

Install the plugin in Claude Code if you have not already:

```text
/plugin marketplace add telaminai/claude-plugins
/plugin install fluxtion-analyser@telamin
```

If Claude Code asks, run `/reload-plugins --force` or start a new session to load the plugin.
Then say:

> **Set up the Fluxtion Analyser and connect it to this assistant.**

## 2. Approve

The assistant lists the changes and their destinations before making them. Choose
**yes**, **yes, but without the Fluxtion sign-in**, or **no**. No changes nothing.
You do not need to install Java or JBang first. Setup asks again for changes outside the list you approved;
Claude Code and your operating system may also ask for permission.

Compiler sign-in is optional for setup and needed for processor generation. Signing in charges nothing;
free-plan limits apply. If you choose it, approve the short code in your browser. Never paste a token or
credential file into the conversation.

## 3. Restart once and check

After setup installs or updates the connection, the assistant asks for one restart.
In Claude Code, enter:

```text
/exit
```

Then, from the terminal in the same directory and profile, run:

```bash
claude --continue
```

Say **finish the Analyser setup**. Restarting clears old connections that the previous session may still hold.

Ask the assistant to call its native **`analyser_context`** tool and check for **`ok: true`**.
Setup is complete only after that call succeeds; the setup helper's diagnostic check is not enough.
A no-change or sign-in-only rerun keeps an already confirmed connection.

## What is installed

Setup installs **the Analyser release pinned by your installed plugin**, verifies its download against
the pinned checksum, opens it and enables external access for local clients. Updating the plugin alone
does not upgrade the app: ask for setup and approve its plan to install the pinned release.

JBang is installed if missing. When a usable Java 21 is not selected, JBang downloads it.
Installation may also add PATH, the j! alias and JAVA_HOME to shell startup files; the approval question
names these changes because they can affect future Java builds. You see progress as each step finishes.

The plugin declares its own connection. Setup does not add a second user-scope MCP registration.
If one already exists, it offers to remove just that entry with your consent and a private backup.
Optional compiler sign-in saves an owner-only build credential in `~/.fluxtion/credentials` by default.

## Next: your first audited run

Ask for a project, for example:

> **Create a small Fluxtion project from the AOT starter, build and run it, and show me its audit in the analyser.**

This generation step needs compiler sign-in and uses its plan allowance. The assistant downloads
an audited [starter template](templates-and-examples.md), builds and runs it, then opens its audit beside the graph.

The starter writes `logs/audit-<processor>.yaml` as separate YAML documents for records published after Init;
Init remains on stdout. Open the untouched export beside its generated GraphML.

**No Java on your machine?** If no JDK 21+ is available, the assistant selects the same Java 21 that
JBang downloaded, separately for each build or run command. This Java selection does not change your
shell profile. To build outside the assistant, select this JDK with JAVA_HOME and PATH, or install a JDK 21 or newer.

## Privacy and undo

- Everything setup changes is listed in the question first, and each run keeps a private receipt in
  `~/.fluxtion-analyser/setup-runs/` saying what it did and how to undo it.
- The setup helper downloads tooling and the app, optionally signs in to the compiler, reads account usage and
  checks the local analyser connection. It does not upload project source files. Your assistant's own provider
  and permissions govern what it reads and sends.
- Later code generation sends a graph model and generation configuration, not Java source files. The model can
  include configured values, including private fields; do not put secrets in it. See
  [What is stored where, what leaves](../admin/data.md).

??? info "Details: without the plugin"

    ## Claude Code without the plugin: the setup instructions

    Give Claude Code this prompt:

    > **Set up the Fluxtion Analyser and connect it to this assistant. Follow
    > https://fluxtion-playground.dev/skills/analyser-setup/SKILL.md and ask me before changing anything.**

    That route registers the connection in Claude Code's user configuration, and needs one restart
    (`/exit`, then `claude --continue`) before the assistant can use the analyser's tools.

??? info "Details: setup steps and status messages"

    ## What happens

    In **Manual mode**, Claude Code asks before commands that are not already allowed. A remembered
    `analyser-setup plan *` rule covers matching plans in that project; `analyser-setup apply *` is a separate
    approval. Neither approves the other, and other commands may still prompt. Counts depend
    on existing rules and the commands used. Your permission mode determines the prompts; setup does not change it.
    See [Claude Code permissions](https://code.claude.com/docs/en/permissions).

    1. **One question.** Before it changes anything, the assistant lists every change and where it goes (JBang, the
       analyser, its settings folder, the optional sign-in), and asks:
       *yes / yes, but without the Fluxtion sign-in / no*. **No** changes nothing.
    2. **Install.** If JBang is missing, it is installed. When a usable Java 21 is not selected, JBang downloads one Java 21 (approximately 190 MB compressed / 335 MB on disk),
       used by JBang, setup and the analyser, and by your builds if you have no JDK 21+. An explicit
       JBang Java-version override can change the download. The analyser release pinned by the setup instructions is installed and its download is checked against a pinned checksum. You see progress as each step
       finishes. Installation may also add PATH, the j! alias and JAVA_HOME to shell startup files; the
       question discloses this because it can affect future Java builds. Allow about 420 MB to download, about 580 MB on disk, including the analyser. Sizes vary by platform and version.
    3. **Open.** The analyser window opens with external access turned on. While the app is closed, setup records
       Claude Code as your AI client if no choice is saved. It preserves an existing choice. On the URL route, if the app is already
       open without a choice, use **AI ▸ Set up AI…**, pick **Your own AI client connects** (not **Claude inside**),
       then **Claude Code**. On the plugin route, the connection comes from the plugin: do not use that registration
       flow just to change the start-screen label. The label can still reflect a previous saved choice.
    4. **Sign in (optional for setup; needed for processor generation, free).** Your browser opens on the Fluxtion compiler's sign-in page with a short code, which the
       assistant also shows you. Approve it there. A build credential, readable only by you, is saved in
       `~/.fluxtion/credentials` by default. Signing in charges nothing; free-plan limits apply. Skipping or
       declining sign-in leaves the analyser setup in place.
    5. **Restart once.** After installation, bridge preparation or removal of an old user entry, enter `/exit`,
       then run `claude --continue` in the same directory and profile. Say **finish the Analyser setup**.
       A no-change or sign-in-only rerun keeps an already confirmed connection. The URL route uses the same restart.
    6. **Confirm.** The assistant calls `analyser_context` itself and requires `ok: true`. Setup is complete only
       after this native call, not the setup program's diagnostic check.

    Asking again later only adds what is missing, for example the sign-in, and never registers a second copy. If an
    older `fluxtion-analyser` entry is in your Claude Code configuration, the plugin route offers to remove that entry
    and keeps a backup.

    ## What the assistant reports

    | Status | Meaning |
    |---|---|
    | Installed | the pinned analyser version is in place and checksum-verified |
    | Open | the analyser is running |
    | External access on | local clients can use its action API |
    | Registered | URL route only: Claude Code has a user-scope server configured |
    | Plugin declared | plugin server declaration checked; current session not inspected |
    | Connected | the host bridge answered; the assistant's own check is still pending |
    | Confirmed | the assistant itself called `analyser_context` and got `ok: true` |
    | Signed in | a compiler build credential is saved; any validation limitation is reported (build overrides can select a different account from the shared sign-in) |
    | Not signed in | no usable sign-in for the selected compiler; skipped, declined or refused |

    "Registered" or "Plugin declared" is not "Confirmed": only a successful call from the assistant counts.

??? info "Details: reopen or upgrade an installation"

    ## Next day: the analyser is closed

    The plugin connects only to a **running** analyser. If you start Claude Code while it is closed, `/mcp` shows the
    plugin's server as failed. Then:

    1. Say **set up the Fluxtion Analyser** and review its plan. It normally opens the existing app and may refresh
       the saved Java path for the bridge. Any extra changes follow the same consent rules. Alternatively, open
       the installed launcher at `${JBANG_DIR:-$HOME/.jbang}/bin/analyser`.
    2. Run `/mcp reconnect plugin:fluxtion-analyser:fluxtion-analyser`.
    3. Ask the assistant to call its native `analyser_context` and require `ok: true`.

    To run `analyser` from a terminal by name, ensure the actual JBang `bin` directory is on your `PATH`.
    Installation may have added it; setup does not assume that it did.

    ### Upgrading an older installation

    Ask for setup, review its plan and approve the update to the release pinned by your installed plugin.
    Then follow the restart and native `analyser_context` check above. Older Analyser releases that do not
    understand the starter catalogue's build-sign-in declaration can offer a failing legacy check;
    update before creating a project from that catalogue.

??? info "Details: existing connections and tool permissions"

    ## Already connected the analyser another way?

    An earlier external Claude Code connection may have left a user-scope `fluxtion-analyser` entry. The plugin
    provides its own connection, so setup checks for that entry and offers removal with your consent and a private
    backup. If you decline, stop and choose which connection to keep; leaving both loaded can expose duplicate tools.

    With the plugin installed, you do not need the analyser's own *Set up AI… ▸ Your own AI client connects ▸ Claude Code* to
    connect Claude Code. If you use it anyway and it adds a `fluxtion-analyser` entry again, rerun plugin setup
    to review removal with a backup. Alternatively, after confirming it is the extra user-scope entry, remove it yourself:

    ```bash
    claude mcp remove --scope user fluxtion-analyser
    ```

    After removing the old entry, restart once with `/exit`, then `claude --continue` in the same directory and
    profile. Do not choose between two similar loaded server names: the old session may still hold the removed
    connection. Ask for the native `analyser_context` check after restarting.

    **Tool names differ with the plugin.** They start `mcp__plugin_fluxtion-analyser_fluxtion-analyser__` instead of
    `mcp__fluxtion-analyser__`. If your Claude Code settings allow the analyser's tools by name, or a script calls
    them by name, add the plugin's prefix, for example:

    ```json
    { "permissions": { "allow": ["mcp__plugin_fluxtion-analyser_fluxtion-analyser__*"] } }
    ```

    This allows every tool on that plugin server; setup does not add the permission rule for you. See
    [Claude Code MCP permissions](https://code.claude.com/docs/en/permissions#mcp).

??? info "Details: managed installation and supported hosts"

    ## Teams: pre-install the plugin

    Administrators can pre-install the plugin for everyone through Claude Code's managed settings: add the `telaminai/claude-plugins` marketplace
    under `extraKnownMarketplaces` and set `"fluxtion-analyser@telamin": true` under `enabledPlugins`. This is not
    yet tested with this plugin, and requires the marketplace to be published. These keys are documented in
    [Claude Code's organisation plugin controls](https://code.claude.com/docs/en/plugins/org#pre-install-and-require-plugins).
    The marketplace key is its name, `telamin`:

    ```json
    {
      "extraKnownMarketplaces": {
        "telamin": {"source": {"source": "github", "repo": "telaminai/claude-plugins"}}
      },
      "enabledPlugins": {"fluxtion-analyser@telamin": true}
    }
    ```

    See [Managed policy](../admin/managed-policy.md) for the analyser's own policy controls.

    ## What is not covered yet

    - Linux and Windows: use the [manual install](../install.md).
    - Assistants other than Claude Code: automatic setup is not supported; use the manual installation and
      [client connection instructions](../connect-an-llm.md).
    - Managed pre-install is untested.
    - Claude Code's desktop app and non-interactive runs (`claude -p`): plugin connections take effect in the next
      session.

??? info "Details: Claude inside the Analyser and compiler sign-in"

    ### Also use Claude inside the Analyser

    Open **Set up AI** from the onboard **Assistant panel** (or its header dropdown), then choose
    **Both** to keep your external client and add onboard Claude. Close an already-open setup window
    before using this route. With an external client selected, the top **AI > Set up AI** menu can jump
    straight to the external-client screen instead of the choice screen. Keep the plugin connection;
    do not create another user-scope registration to complete the onboard setup.

    Regeneration needs compiler sign-in only: `mvn com.telamin.fluxtion:fluxtion-maven-plugin:1.3.5:login`
    (saved under `~/.fluxtion/credentials`; in CI, `FLUXTION_API_TOKEN`). **AI ▸ Compiler account…** shows your compiler account (plan, usage, signed-in email); it shares the machine sign-in with builds; environment and property overrides can select another account. The old Fluxtion API key route is closed, and
    `context` carries nothing about it.

    ## Let the assistant help you sign in

    Ask the assistant to build or to sign in. With the new sign-in tools, it starts an attempt and gives you the
    verification address and short user code. Approve in your browser; the assistant checks that same attempt and then
    continues your original build. You never need to show it a token or credential file.

    If the tools are not installed, the assistant can use the project's Maven login. If a sign-in tool returns an error,
    use that fallback only when the result says `recovery: "maven_login"`. Run Maven login in a background terminal,
    show its address and code, then wait for Maven's result. Do not bypass service-switch refusals, environment overrides, CI restrictions or cancellations through Maven. For other errors, explain the result and stop. It should explain a refusal or expiry and stop retrying if you cancel.
    Changing compiler service replaces the one machine sign-in, so it must ask you before confirming that change.
    An existing Analyser-only sign-in can be migrated from the dialog; headless Maven login can create a shared sign-in
    without that GUI step and leaves the previous Analyser copy unchanged.
    The Analyser's account view and a build can still differ when an environment or property override is active.
