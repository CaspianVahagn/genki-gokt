# 06 · Vault: secrets and data

## Goal

Encrypted secrets and plain config data, released to a run only when the repo is bound to them, every access audited.

## Envelope encryption

```mermaid
flowchart LR
  MK[Master key KEK v_n: env GENKI_MASTER_KEY or key file 0600] --> Wrap[AES-256-GCM wrap]
  DEK[random 32B DEK per secret] --> Wrap
  Wrap --> WDEK[(wrapped_dek + kek_version)]
  DEK --> Enc[AES-256-GCM encrypt value, AAD = secret id + name]
  Val[plaintext value] --> Enc
  Enc --> CT[(ciphertext + nonce)]
```

- Library: `go.crypto.aes`, `go.crypto.cipher`, `go.crypto.rand` (showcase: Go stdlib interop, `ByteArray` ↔ `[]byte`)
- Boot: the Sentinel opens the database, boots the vault and only then listens; a refusal prints one line (`vault locked` / `wrong key`) and exits 1. The generated key file's path is printed once (never the key). `/api/health` reports `"vault":"unlocked"`
- Master key never stored in SQLite; only `kek_version` ids and a key check value (HMAC-SHA256 of the constant `genki-vault-key-check-v1` under the KEK)
- Key: 32 random bytes as standard base64, in `GENKI_MASTER_KEY` or in `$GENKI_HOME/master.key` (one line, created 0600, never overwritten); the environment wins over the file
- Value: ciphertext + nonce columns, AAD = `<secret id>:<name>`. DEK: `wrapped_dek` = nonce || sealed DEK, AAD = `dek:<secret id>:<name>`. A row whose name or id changed, or whose payload was moved to another row, fails to open
- A put creates the row, then seals under its id, all in one transaction (the id is part of the AAD); a replace re-seals with a fresh DEK and nonce
- Blob columns cross the SQL driver as hex (`unhex(?)` in, `hex(col)` out)
- `audit_event` (migration 002) also keeps `secret_name` (the row's `secret_id` is nulled when the secret is deleted) and `repo_id`

## Boot

```mermaid
flowchart TD
  Boot([start]) --> Key{master key present?}
  Key -->|no| Init{vault initialized in DB?}
  Init -->|no| Gen[generate key, write key file 0600, print once] --> Ok
  Init -->|yes| Abort([refuse start: vault locked])
  Key -->|yes| Init2{vault initialized in DB?}
  Init2 -->|no| Setup[initialize kek_version 1 with this key] --> Ok
  Init2 -->|yes| Check{key check value matches?}
  Check -->|no| Abort2([refuse start: wrong key])
  Check -->|yes| Ok([vault unlocked])
```

## Secret request from a run

```mermaid
sequenceDiagram
  autonumber
  participant Ag as Agent
  participant Su as Supervisor
  participant V as Vault
  participant DB as SQLite

  Ag->>Su: request(kind=secret, name)
  Su->>DB: binding for (run.repo, name)? repo scope first, then global
  alt no binding
    Su->>DB: audit(denied)
    Su-->>Ag: response(ok=false, denied)
  else bound
    Su->>V: decrypt(secret)
    V->>DB: load wrapped_dek, ciphertext
    V-->>Su: plaintext
    Su->>Su: add to mask list (value, base64, url-encoded)
    Su->>DB: audit(granted, run, stage)
    Su-->>Ag: response(ok=true, value)
  end
```

## Git credential of a repo

`repo.git_credential_secret` names a secret; the Sentinel uses it for its own `git` calls (checkout, `ls-remote` of a poll) on that repo (D16).

```mermaid
sequenceDiagram
  autonumber
  participant C as Supervisor / Trigger poll
  participant GC as GitCredentials
  participant V as Vault
  participant G as git subprocess
  participant DB as SQLite

  C->>GC: open(repo)
  alt repo names no secret
    GC-->>C: no credential, git runs as before
  else secret missing or not decryptable
    GC->>DB: audit(git.credential, error)
    GC-->>C: error (run Errored checkout, or last_error of the trigger)
  else found (repo scope first, then global)
    GC->>V: reveal(secret)
    GC->>DB: audit(git.credential, granted, run) (not for a poll)
    alt https url
      GC->>GC: temp dir 0700 with an askpass script, the token only in the git environment
    else ssh url
      GC->>GC: temp dir 0700 with the key file 0600, GIT_SSH_COMMAND
    end
    C->>G: clone / fetch / ls-remote with that environment
    C->>GC: close, temp dir removed
  end
```

- Value for an `https://` url: a token, or `user:token` (without a user the name is `x-access-token`). For `ssh://` and `user@host:path`: the private key (PEM or OpenSSH, no passphrase); an unknown host key is accepted once and pinned in `known_hosts` (`accept-new`)
- `http://` is refused except for a loopback host; any other url with a credential is an error
- The askpass script answers only for the host of the repo's url, so a redirect to another host gets nothing. The credential helpers of the host user are switched off for these calls
- The credential is never in the url, the arguments, `.git/config`, an error text or the environment of the agent. A pipeline that pushes asks for its own `secret(name)`, which needs a binding
- No binding is needed for the Sentinel's own use: only an admin sets the field. A successful poll writes no audit row (one per interval would flood the trail)

## KEK rotation

```mermaid
sequenceDiagram
  autonumber
  actor Adm as Admin
  participant CLI as genki sentinel vault rotate
  participant V as Vault
  participant DB as SQLite

  Adm->>CLI: rotate --new-key-file
  CLI->>V: load old + new KEK
  V->>DB: begin tx
  loop each secret
    V->>V: unwrap DEK with old, wrap with new
    V->>DB: update wrapped_dek, kek_version
  end
  V->>DB: kek_version current = n+1, new check value
  V->>DB: commit
  CLI-->>Adm: done, retire old key file
```

- `rotate --new-key-file <path>`: the current key comes from `GENKI_MASTER_KEY` or `master.key`; the new key file is read, or generated 0600 when it does not exist. Refused: current key wrong, new key equal to the old one, any DEK that cannot be unwrapped (the transaction rolls back, nothing changes). The old `kek_version` row stays with `current = 0`. Stop the Sentinel first; afterwards it needs the new key (move the file to `master.key` or set the variable)

## Secrets and bindings (REST)

- Bindings are made by secret name (repo scope first, then global). A secret value is written with PUT and never read back; metadata is `id`, `name`, `scope` (`global` | `repo`), `repoId`, `kekVersion`, `updatedAt`
- The audit trail (`secret.put`, `secret.delete`, `secret.bind`, `secret.unbind`, later `secret.get`) names the actor (`user:<name>`, `run:<id>` or `plugin:<name>`), the secret name and the repo (none for a plugin, which reads global secrets only: `VaultReader`, spec 10; outcome `granted`, `denied` for a missing or repo-scoped secret, `error`); denied or invalid requests write no row
- Lookup for a run: the secret named N bound to the repo, repo scope first, then global (`SecretRepo.boundFor`); data: repo entry, else global (`DataRepo.resolve`)

## Data store

- Key/value, plain text (JSON or string), scope `global` or `repo`. Keys: `^[A-Za-z0-9][A-Za-z0-9._/-]*$`, at most 256 bytes, no `..`, no `//`, no trailing `/` (`hosts/prod` is fine)
- Agent reads via `data("hosts/prod")` → `request(kind=data)`; repo scope overrides global
- No binding needed; any run of the repo can read repo + global data
- LocalHost equivalent: `.genki/data/<key>` files; secrets: `.genki/secrets.local.env` (gitignored)

## Constraints

- Secret names `^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$`, validated via `go.regexp`; case-sensitive, the lookup is an exact match (`DEMO_TOKEN` and `demo_token` are two secrets) (Kotlin `Regex` unsupported; ergonomics → finding)
- Secret values never returned by REST/WS; write-only API, metadata readable
- Mask list per run lives only in memory. A secret's masked forms (`genki.dsl.Masker`, agent and host side): the value, its query-escaped and path-escaped forms, its base64 (standard and URL alphabet, padded and raw), the base64 of the value plus a trailing newline (`echo $T | base64`), and the base64 prefix of the full 3-byte groups (at least 8 characters). Logs, REST bodies and WebSocket frames contain none of them; the audit row of a request is `secret.get` by `run:<id>` with outcome `granted` or `denied`, and never the value
