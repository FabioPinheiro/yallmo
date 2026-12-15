"""Guard the token-isolation contract; never inspect host/user credential files or perform a login."""
import json
from pathlib import Path
import unittest

try:
    import yaml
except ModuleNotFoundError:
    yaml = None

ROOT = Path(__file__).resolve().parents[1] / "yallmo-sandbox"
ENVIRONMENT = ROOT.parents[1] / "sbxenv.yaml"
KIT = ROOT / "kit-yallmo"
TEMPLATES = ROOT / "kit-pi/templates"
SENTINEL = "oai-oat01-proxy-managed"


class SandboxPlaceholderTests(unittest.TestCase):
    def test_checked_in_auth_is_only_the_public_proxy_sentinel(self):
        auth = json.loads((TEMPLATES / "auth.json").read_text())
        # No assertEqual diff: do not print values if someone accidentally replaces the fixture with real credentials.
        self.assertTrue(auth == {"sbx-openai": {"type": "api_key", "key": SENTINEL}},
                        "auth.json must contain only the public proxy sentinel, never a host credential")

    def test_custom_provider_avoids_jwt_decode_and_uses_subscription_endpoint(self):
        providers = json.loads((TEMPLATES / "models.json").read_text())["providers"]
        self.assertEqual(set(providers), {"sbx-openai", "docker-mr"})
        provider = providers["sbx-openai"]
        self.assertEqual(provider["api"], "openai-responses")
        self.assertEqual(provider["baseUrl"], "https://chatgpt.com/backend-api/codex")
        self.assertFalse(provider["compat"]["supportsMaxOutputTokens"])
        self.assertFalse(provider["compat"]["supportsLongCacheRetention"])
        self.assertFalse(provider["models"][0]["samplingParams"]["store"])


@unittest.skipUnless(yaml, "PyYAML required for kit/env schema-contract tests; CI installs it")
class SandboxDeclarationTests(unittest.TestCase):

    def test_runtime_environment_contains_only_public_proxy_sentinels(self):
        environment = yaml.safe_load(ENVIRONMENT.read_text())
        # Never inspect the private application YAML or print an accidental credential.
        for key, sentinel in (("YALLMO_SBX_OPENAI_ACCESS_TOKEN", SENTINEL),
                              ("YALLMO_SBX_OPENAI_REFRESH_TOKEN", "oai-ort01-proxy-managed")):
            self.assertTrue(environment["env"].get(key) == sentinel,
                            f"{key} must contain only its public proxy sentinel")

    def test_github_access_is_optional_runtime_only_and_proxy_managed(self):
        kit = yaml.safe_load((KIT / "kit.yaml").read_text())
        credential = next(c for c in kit["capabilities"]
                          if c["type"] == "com.docker.sandbox/credential@1"
                          and c["config"]["service"] == "github")
        self.assertTrue(credential["optional"])
        config = credential["config"]
        self.assertEqual(config["phase"], "runtime")
        self.assertNotIn("oauth", config)
        self.assertEqual(config["apiKey"], {
            "name": "GH_TOKEN",
            "proxyManaged": True,
            "inject": [
                {"domain": "api.github.com", "header": "Authorization", "format": "Bearer %s"},
                {"domain": "github.com", "scheme": "basic", "username": "x-access-token"},
            ],
        })
        policy = next(c for c in kit["capabilities"]
                      if c["type"] == "com.docker.sandbox/network-policy@1")
        allowed = policy["config"]["runtime"]["allow"]
        for rule in config["apiKey"]["inject"]:
            self.assertIn(rule["domain"] + ":443", allowed)

    def test_oauth_is_required_and_sentinel_matches_without_token_passthrough(self):
        kit = yaml.safe_load((KIT / "kit.yaml").read_text())
        credential = next(c for c in kit["capabilities"] if c["type"] == "com.docker.sandbox/credential@1")
        self.assertFalse(credential.get("optional", False))
        config = credential["config"]
        self.assertEqual(config["service"], "openai")
        self.assertEqual(config["phase"], "runtime")
        self.assertNotIn("apiKey", config) # no paid-platform API-key fallback
        oauth = config["oauth"]
        self.assertFalse(oauth["passthrough"])
        self.assertEqual(oauth["sentinels"]["accessToken"], SENTINEL)
        self.assertEqual(oauth["resourceHosts"], ["chatgpt.com"])
        self.assertEqual(oauth["tokenEndpoint"], {"host": "auth.openai.com", "path": "/oauth/token"})
        policy = next(c for c in kit["capabilities"] if c["type"] == "com.docker.sandbox/network-policy@1")
        allowed = policy["config"]["runtime"]["allow"]
        self.assertIn("chatgpt.com:443", allowed)
        self.assertIn("auth.openai.com:443", allowed)
        self.assertIn("localhost:12434", allowed)
        self.assertNotIn("localhost", allowed)
        self.assertNotIn("**", allowed)


if __name__ == "__main__":
    unittest.main()
