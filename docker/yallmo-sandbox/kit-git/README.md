# Git preferences, GnuPG and optional host-provided identity

This mixin configures Git for the sandbox user across all mounted repositories,
including Yallmo, `asar` and `CV`. It installs GnuPG for commit-signature
verification and requests the runtime's host-provided Git identity through
`com.docker.sandbox/git-identity@1`. Neither the kit nor
`sbxenv.yaml` contains a personal name or email.

**Identity comes from host Git configuration, not the SBX secret store.**

## Enable on the host

Keep this entry in the existing `kits` list in the root `sbxenv.yaml`:

```yaml
  - source: ./docker/yallmo-sandbox/kit-git
    args:
      image: docker.io/fmgp/yallmo:latest
```

The alias command is inline in `kit.yaml`. The Dockerfile installs `gnupg`
against the matching workload image, then exports only installed/updated package
files into a scratch mixin. No package database, user keyring, personal identity
or private key is copied from the build. The workload continues to supply Git
and the sandbox's launch settings.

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
`sbx env run .` alone reattaches an existing sandbox without reprovisioning.
Back up important sandbox-local files and nested Docker engine data before
recreating: removal ends current sessions and may delete that data.

After reviewing the plan and completing backups, recreate on the host:

```bash
sbx env rm .
sbx env plan .
sbx env run .
```

Then, **inside the new sandbox**, verify:

```bash
git config --global --get user.name
git config --global --get user.email
git config --global --get alias.logs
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
- A startup hook sets `alias.logs = log --show-signature` using `--replace-all`,
  avoiding duplicate values on repeated boots.
- Neither the hook nor the kit logs or embeds personal identity values.
- The kit preserves unrelated Git safety, ignore/include, credential-helper and
  signing settings.

Name/email are commit attribution, not authentication credentials; they are
visible to sandbox processes and recorded in commits. GitHub authentication
remains a separate host-managed credential capability in the workload kit.

## Signature verification and signing

`git logs` runs `git log --show-signature`. GnuPG provides the `gpg` executable
needed to verify OpenPGP commit signatures. Installing it fixes `cannot run gpg:
No such file or directory`, but verification also needs the signer's public key.
If GnuPG reports `No public key`, import a public key obtained through a trusted
channel, after confirming its fingerprint:

```bash
gpg --import /path/to/signer-public-key.asc
git logs
```

Only the public key is needed for verification; do not copy private keys into
the image. Public keys imported interactively are sandbox-local state unless
persisted separately. A verified signature does not by itself establish trust
in the signer's identity.

The kit does not enable or disable signing, set `user.signingkey`, mount private
keys, or request a signing agent. Installing GnuPG and knowing a signing-key
fingerprint are not a complete signing setup. If signing is configured
separately but unavailable, commits can still fail.

## Disable

Remove the kit entry on the **host** and recreate the sandbox to stop requesting
its capabilities. Removing it does not guarantee erasure of Git settings already
materialized in retained sandbox storage. This never updates the host's Git
configuration or removes stored host secrets.

## References

- [SBX capability support](https://docs.docker.com/ai/sandboxes/customize/author/capabilities/)
- [Git identity capability specification](https://github.com/docker/sandbox-kit-spec/blob/main/docs/spec/capabilities/com.docker.sandbox/git-identity%401.md)
