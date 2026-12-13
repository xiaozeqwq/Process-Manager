# Process Manager

> Architectury multi-loader mod for Minecraft 1.21.1 — one common source, two loaders.

<p align="center">
  <img alt="Minecraft" src="https://img.shields.io/badge/Minecraft-1.21.1-62B47A">
  <img alt="Loaders" src="https://img.shields.io/badge/Loaders-NeoForge%20%7C%20Fabric-1E90FF">
  <img alt="JDK" src="https://img.shields.io/badge/JDK-21-orange">
  <img alt="Gradle" src="https://img.shields.io/badge/Gradle-9.2.1-02303A?logo=gradle&logoColor=white">
</p>

<p align="center">
  <a href="https://github.com/xiaozeqwq/Process-Manager/actions/workflows/build.yml">
    <img style="border-radius: 4px;" alt="Build Status" src="https://github.com/xiaozeqwq/Process-Manager/actions/workflows/build.yml/badge.svg">
  </a>
  <a href="https://github.com/xiaozeqwq/Process-Manager/releases/latest">
    <img alt="Latest Release" src="https://img.shields.io/github/v/release/xiaozeqwq/Process-Manager">
  </a>
</p>

---

## 📦 Overview

The same common sources produce **NeoForge** and **Fabric** jars.

| Loader | Artifact |
|---|---|
| NeoForge | `neoforge/build/libs/processmanager-1.0.16.jar` |
| Fabric | `fabric/build/libs/processmanager-1.0.16.jar` |

Both loaders require **Architectury API 13.0.8+**. Fabric does **not** declare Fabric API.

---

## ⚙️ Requirements

- **JDK 21**
- **Gradle Wrapper 9.2.1**

## 🛠️ Build

```bash
./gradlew build
```

---

## 🖥️ SSH Console

Set `sshEnabled` for an instance and connect with the **instance id or name** as the SSH username over the Minecraft port:

```bash
ssh -p <mc-port> <instance>@<host>
```

The reserved username `menu` opens a **full-screen TUI menu** for managing every instance:

- start / stop / restart / force-stop (with confirmation)
- live status
- sending commands to stdin
- attaching the real-time PTY console

> `Ctrl-A` `d` returns to the menu.

The menu password is managed **from the server console only** (`/pm menu setpassword`); the menu itself can never change any password.

---

## 🧩 Commands

All mod functionality lives under a single `/pm` command tree.

- The **server console** has full access.
- Players must run `/pm verify <password>` first, which grants an authorized session (**24h** by default, managed via `/pm auth`).
- Failed attempts lock `verify` out for **60s** (5 attempts by default).
- **Command blocks are always rejected.**
- Commands marked *console* can only be run from the server console.

### General

| Command | Access | Description |
|---|---|---|
| `/pm` | anyone | Show help |
| `/pm verify <password>` | anyone | Verify the main password, start an authorized session |
| `/pm status` | authorized | Console: full status (instances + authorized players). Player: remaining session time |
| `/pm reload` | authorized | Reload instance configuration |
| `/pm set password <password>` | console | Set the main password (6–128 chars, no whitespace) |
| `/pm set password confirm <password>` | console | Confirmation form; usable while `log-commands` is on (warns in log) |
| `/pm unset password` | console | Remove the main password (disables `verify`) |
| `/pm auth list` | console | List authorized players (expiry, remaining time, IP) |
| `/pm auth grant <player> <duration>` | console | Grant a session to an online player |
| `/pm auth grantuuid <uuid> <duration>` | console | Grant a session by UUID (offline works) |
| `/pm auth revoke <player\|uuid>` | console | Revoke all sessions of a player (also invalidates their cookies) |
| `/pm menu` / `/pm menu status` | anyone | Show TUI menu status (enabled, hash algorithm, active sessions) |
| `/pm menu setpassword <password>` | console | Set the menu password (12–64 chars); disconnects active menu sessions |
| `/pm menu clearpassword` | console | Remove the menu password (rejects the `menu` SSH username) |
| `/pm hash` / `/pm hash list` | anyone | List registered password hash algorithms (`(default)` marked) |
| `/pm hash set <algorithm>` | console | Switch the default algorithm; affects new passwords only |

> `<duration>` accepts plain seconds or `30s` / `5m` / `2h` / `1d` suffixes
> (empty or invalid = default **24h**).

### Instance Commands

`<instance>` accepts the instance **id or name**. `start`, `stop`, `restart` and `forcestop` are mutually exclusive while a transition is already running.

| Command | Access | Description |
|---|---|---|
| `/pm <instance>` | anyone | Show the sub-command list of the instance |
| `/pm <instance> start` | authorized | Start the instance (async) |
| `/pm <instance> stop` | authorized | Graceful stop (sends the stop command, then waits) |
| `/pm <instance> restart` | authorized | Restart the instance |
| `/pm <instance> forcestop` | authorized | Force kill the instance |
| `/pm <instance> status` | authorized | Console: text status. Player: live status GUI (CPU / memory / network) |
| `/pm <instance> set history <lines>` | anyone | Output history buffer limit (1–10000), applies immediately |
| `/pm <instance> set exitcode <code>` | anyone | Custom exit code (0–255), requires restart |
| `/pm <instance> set autorestart enable\|disable` | anyone | Toggle auto restart |
| `/pm <instance> set help` | anyone | Show `set` sub-command help |

### Instance SSH Console

| Command | Access | Description |
|---|---|---|
| `/pm <instance> ssh` | authorized | Show SSH status (auth mode, credentials, service, sessions) |
| `/pm <instance> ssh enable` | authorized | Enable the SSH console (credentials ready + instance stopped) |
| `/pm <instance> ssh disable` | authorized | Disable the SSH console (instance stopped); disconnects sessions |
| `/pm <instance> ssh setpassword <password>` | console | Set the SSH password (12–64 chars); disconnects sessions |
| `/pm <instance> ssh auth password\|publickey` | console | Switch auth mode (instance stopped); default instance stays password-only |
| `/pm <instance> ssh keys` | authorized | List public keys (index, type, fingerprint, comment) |
| `/pm <instance> ssh addkey <key>` | console | Add an OpenSSH public key (e.g. `ssh-ed25519 AAAA... comment`) |
| `/pm <instance> ssh delkey <index>` | console | Remove a public key by index |
| `/pm <instance> ssh default` | console | Show the default fallback instance |
| `/pm <instance> ssh default set` | console | Make this instance the SSH default (SSH on + password mode + password set) |
| `/pm <instance> ssh default clear` | console | Clear the default instance |

---

## 🔐 Password Hashing Modules

All passwords are hashed through the built-in `PasswordCipher` implementations.

**Built-in (always available):**

- `bcrypt`
- `pbkdf2-sha512`

**Optional (only in the Full build, requires Bouncy Castle):**

- `argon2id`

For security, Process Manager no longer loads third-party hash-algorithm jars at runtime. Switch the default between the built-in algorithms with `/pm hash set`; existing hashes keep verifying via **automatic format detection**. In the Full build, `argon2id` is registered automatically and used as the default for new hashes; the Lite build silently falls back to `bcrypt`.

---

## 📦 Build Artifacts (Full vs Lite)

Each loader ships two thin jars (no bundled JNA — Minecraft 1.21.1 provides it):

- **`*-full.jar`** — bundles Bouncy Castle and enables `argon2id`, **ML-KEM** (FIPS 203) and **ML-DSA** (FIPS 204).
- **`*-lite.jar`** — no Bouncy Castle; only `bcrypt` / `pbkdf2-sha512`. Post-quantum and Argon2 capabilities are unavailable and the mod falls back silently.

The main code never imports `org.bouncycastle.*` directly: all Bouncy Castle usage is loaded via reflection (`BcReflection`), so a single codebase produces both artifacts. The Full build relocates Bouncy Castle under `com.xiaoze_qwq_.processmanager.shadow.bouncycastle`, and reflection resolves both relocated and original names.

---

## 🌐 SSH Transport

The embedded SSH server runs on **Apache MINA sshd 3.0.0**. In the **Full** build, Bouncy Castle is bundled, so post-quantum hybrid KEX such as `mlkem768x25519-sha256` and `sntrup761x25519-sha512` are enabled by default. The **Lite** build omits Bouncy Castle and uses only the JCE default KEX.

For security, Process Manager no longer loads third-party transport-algorithm jars: the sshd algorithm factories are fixed to the built-in defaults, and there is no `ssh-ext/` scanning or `/pm ext list` command.

---

## 🧪 Dev Runs

```bash
./gradlew :neoforge:runClient
./gradlew :neoforge:runServer
./gradlew :fabric:runClient
./gradlew :fabric:runServer
```

---

## 📜 Mapping Names

This project uses the official **Mojang mappings** for methods and fields in the Minecraft codebase.

> **License Notice**  
> These mappings are covered by Microsoft’s specific license. All modders should be aware of this license.  
> For the latest license text, refer to the mapping file itself, or the official reference copy here:  
> <https://github.com/neoforged/NeoForm/blob/efc10a08/Mojang.md>
