# Config providers in SBX

## DeepSeek

https://platform.deepseek.com/usage

```shell
sbx secret set-custom --sandbox yallmo-sandbox --host api.deepseek.com --env YALLMO_SBX_DEEPSEEK_TOKEN --header Authorization --placeholder sbx-cs-deepseek-proxy-managed
```

## OpenAI subscription via the SBX OAuth integration

Run `sbx secret set openai --oauth` on the host. The kit handles OAuth and refresh for `chatgpt.com`. Yallmo sends the configured access placeholder; it does not need the refresh placeholder or an expiry in its config.

## A separate ChatGPT access token

If SBX can match a separate `Authorization` placeholder for the same host, register Rosa's access JWT in the host secret store:

```shell
sbx secret set-custom --sandbox yallmo-sandbox --host chatgpt.com --header Authorization --placeholder oai-access-rosa-proxy-managed
```

The outgoing header must be `Authorization: Bearer <JWT>` with exactly one `Bearer` prefix. Do not put the JWT or refresh token in YAML, docs, or Git. Use only the access placeholder in Yallmo:

```yaml
providers:
  sbx-openai-rosa:
    providerType: ChatGPT
    credentials:
      accessToken: oai-access-rosa-proxy-managed
```

With no `refreshToken`, Yallmo neither decodes the placeholder nor refreshes it. The standalone access token must be replaced in SBX when it expires. Yallmo omits `chatgpt-account-id` unless `credentials.chatgptAccountId` is set. If account selection requires the header and the proxy does not supply it, set this to the access JWT's `chatgpt_account_id` claim (not the user ID). Verify the proxy selects Rosa's binding rather than the built-in OAuth account before relying on the two profiles being separate.
