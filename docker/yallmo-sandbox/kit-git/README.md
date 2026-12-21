# Git preferences, SSH signing, GnuPG and optional host-provided identity

This mixin sets signed commits as the default for the sandbox user across all
mounted repositories, including Yallmo, `asar` and `CV`. It uses SSH for signing,
installs GnuPG for OpenPGP signature verification, and requests the host-provided
Git identity through `com.docker.sandbox/git-identity@1`. The kit does not
hard-code commit identity or contain private keys.

**Identity comes from host Git configuration, not the SBX secret store.**

## Enable on the host

On the Mac, add this entry to the existing `kits` list in `sbxenv.yaml`,
alongside `kit-ssh-agent`. The Git kit itself does not grant SSH-agent access.

```yaml
  - source: ./docker/yallmo-sandbox/kit-git
    args:
      image: docker.io/fmgp/yallmo:latest
```

The startup hook sets Git defaults in the sandbox user's home, not in the host
or repository config. The Dockerfile contributes GnuPG and pinned public keys
for signing selection and verification. No package database, user keyring or
private key is copied from the build. The workload continues to supply Git and
the sandbox's launch settings.

### Use the SSH signing key

The kit sets `user.signingkey` in the sandbox user's Git config to
`/usr/local/share/yallmo/git/sbx-signing.pub`, the pinned public half of
`M3P-sbx`. You don't need to select it again after rebuilding. Load the matching
private key into the Mac agent selected by SBX; Git uses that agent even if it
contains other keys, and fails to commit if the selected key cannot sign.
The kit does not change the Mac's Git config or copy the private key.

To choose a different signing key for the current sandbox, override
`user.signingkey` with `git config --global` **inside SBX**, not in the shared
checkout's `.git/config`.

### Check the host identity and SBX version

Run on your **host, not inside SBX**:

```bash
sbx --version
git config --global --get user.name
git config --global --get user.email
```

Local SBX supports `git-identity@1` starting with v0.48.0. Both host Git identity
settings must be present. The commands above display personal data; avoid
pasting their output into public logs. This capability is not supported in cloud
sandboxes.

The runtime supplies only the selected name/email pair. It does not expose the
host Git configuration file or copy its signing settings, credential helpers,
aliases, hooks, includes or host-specific paths. Do not mount the entire host
`.gitconfig` or hard-code personal values in this kit.

### Apply and test

From the repository root on the host, review the plan **before removing the
current sandbox**:

```bash
sbx env plan .
```

Review and approve the Git identity request when prompted. Because the capability
is optional, an unavailable or withheld identity can be skipped. Sandbox startup
or the presence of the log alias alone does not prove that identity was supplied.

An existing sandbox must receive the updated kit before this test is meaningful;
`sbx env run` reattaches to an existing sandbox without reprovisioning. Back up
important sandbox-local files and nested Docker engine data before removing it:
removal ends current sessions and may delete that data. Use the environment
files you launched the existing sandbox with for removal. After reviewing the
plan and completing backups, run the updated environment:

```bash
sbx env run .
```

Then, **inside the new sandbox**, verify:

```bash
git config --global --get user.name
git config --global --get user.email
git config --global --get alias.logs
git config --global --get commit.gpgSign # true
git config --global --get gpg.format    # ssh
git config --global --get user.signingkey
git config --global --get gpg.ssh.allowedSignersFile
ssh-add -l
gpg --version
git var GIT_AUTHOR_IDENT
git var GIT_COMMITTER_IDENT
```

The global name and email should match the host identity selected by SBX. Run
`git var` inside each repository to check its effective identity; repository-local
settings or separately configured `GIT_AUTHOR_*` / `GIT_COMMITTER_*` variables can
override the global defaults. Verification displays personal identity, so do not
paste it into public logs if you want to keep those values private.

Actual host identity propagation requires a live host-side SBX test; it cannot
be established by editing or inspecting the kit from inside the old sandbox.

## Behavior

- `git-identity@1` asks the runtime to supply global `user.name` and `user.email`.
  These defaults cover both author and committer without overriding local
  repository identities.
- The identity grant is optional. If SBX cannot provide it, the kit can run without
  a runtime-provided identity; Git commits may then fail if no other identity is
  configured.
- A startup hook sets `alias.logs = log --show-signature`, `gpg.format = ssh`,
  and `commit.gpgSign = true`. It uses `--replace-all` to avoid duplicates on
  repeated boots. Repository-local settings override these defaults; this is
  not an enforcement mechanism.
- The startup hook selects `M3P-sbx` via `user.signingkey` without querying the
  agent. If Git cannot sign with that key, it fails rather than falling back to
  unsigned.
- The kit does not set author or committer identity itself and preserves unrelated
  Git settings.

Name/email are commit attribution, not authentication credentials; they are
visible to sandbox processes and recorded in commits. GitHub authentication
remains a separate host-managed credential capability in the workload kit.

## Signature verification and signing

`git logs` runs `git log --show-signature`. For SSH signatures, the kit sets
`gpg.ssh.allowedSignersFile` in the sandbox user's Git config to
`/usr/local/share/yallmo/git/allowed_signers`. The file authorizes the pinned
GitHub signing key (`SHA256:Ia2+nHRd67YpGcp4u4ZaK8uGHge2SLfkoHHkGIQY3uw`)
for `fabiomgpinheiro@gmail.com` in the `git` namespace. Verification works without
an SSH agent and does not select a key for signing. A repository that needs
other signers can configure its own allowed-signers file.

GnuPG provides the `gpg` executable needed to verify OpenPGP commit signatures.
Installing it fixes `cannot run gpg:
No such file or directory`, but verification also needs the signer's public key.
On startup `kit-git` imports a pinned copy of Fabio Pinheiro's M3P public key
(`AEEB0D01E75236F5FAC91E98E6897022B5C8C395`) from the image into the sandbox
user's keyring. It does not fetch keys at startup or change GPG trust settings.
A good signature can still show `[unknown]` if the key's owner is not trusted.

For commits signed with other keys, if GnuPG reports `No public key`, import the
signer's public key from a trusted source after confirming its fingerprint:

```bash
gpg --import /path/to/signer-public-key.asc
git logs
```

Only the public key is needed for verification; do not copy private keys into
the image. Public keys imported interactively are sandbox-local state unless
persisted separately. A verified signature does not by itself establish trust
in the signer's identity.

The kit enables SSH commit signing and selects the public signing key, but it
does not mount private keys or request a signing agent. GitHub HTTPS
authentication cannot sign commits.

For SSH-format signing with a host-held key, Git needs the public key and an
agent that can sign with the corresponding private key. The default workload
does not request `ssh-agent@1`. For the sandbox shell, enable the separate
[SSH-agent mixin](../kit-ssh-agent/kit.yaml) in the environment file.
When both kits are present and SBX supplies its agent socket at bootstrap,
`yallmo-dev.service` bind-mounts only that socket into its private `/run` and
seeds its private home with the pinned public signing and verification defaults.
It does not copy the outer Git config. The repository must supply a commit
identity (for example via its existing local `user.name` and `user.email`).
The unrestricted agent grant applies to the service as well as the shell. For
OpenPGP, SSH-agent forwarding is not a substitute for a GnuPG signer.

If provisioning a signer inside the sandbox instead, use a dedicated
signing-only key and a private location outside the checkout that is visible
to the service. Do not copy a personal private key into the checkout, a kit
image, or server configuration. Configure `gpg.format` and `user.signingkey`
for the repository and test from the same user and namespace as the service
before enabling [Yallmo's `gitCommit` function](../../../docs/SERVICE_TOOLS_WIRING.md#signed-commits).

## Disable

Remove the kit entry on the **host** and recreate the sandbox to stop requesting
its capabilities. Removing it does not guarantee erasure of Git settings already
materialized in retained sandbox storage. This never updates the host's Git
configuration or removes stored host secrets.

## References

- [SBX capability support](https://docs.docker.com/ai/sandboxes/customize/author/capabilities/)
- [Git identity capability specification](https://github.com/docker/sandbox-kit-spec/blob/main/docs/spec/capabilities/com.docker.sandbox/git-identity%401.md)
