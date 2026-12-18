"""Relay settings. Everything comes from environment variables (see .env.example).

The product name lives only here (TAPPILOT_APP_NAME) so it can change in one place.
"""
import os

def _read_version() -> str:
    """Version lives only in the VERSION file (repo root; install.sh copies it next to this file)."""
    here = os.path.dirname(os.path.abspath(__file__))
    for p in (os.path.join(here, "VERSION"), os.path.join(here, "..", "VERSION")):
        try:
            with open(p, encoding="utf-8") as f:
                v = f.read().strip()
            if v:
                return v
        except OSError:
            pass
    return "0.0.0"


VERSION = _read_version()

# MCP protocol versions this relay understands, newest first.
SUPPORTED_PROTOCOLS = ["2025-11-25", "2025-06-18", "2025-03-26"]


def load_dotenv(path):
    """Tiny .env reader (KEY=VALUE lines). Existing environment wins."""
    if not path or not os.path.isfile(path):
        return
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            value = value.strip().strip('"').strip("'")
            os.environ.setdefault(key.strip(), value)


class Settings:
    def __init__(self, **override):
        def get(key, default):
            if key in override:
                return override[key]
            return os.environ.get("TAPPILOT_" + key.upper(), default)

        self.app_name = str(get("app_name", "TapPilot"))
        self.public_url = str(get("public_url", "https://relay.example.com")).rstrip("/")
        self.data_dir = str(get("data_dir", "./data"))
        self.host = str(get("host", "127.0.0.1"))
        self.port = int(get("port", "8792"))
        self.cmd_timeout = float(get("cmd_timeout", "15"))
        self.approval_timeout = float(get("approval_timeout", "45"))
        self.reconnect_wait = float(get("reconnect_wait", "10"))
        self.rate_per_min = int(get("rate_per_min", "60"))
        self.cimd = str(get("cimd", "1")) == "1"
        self.access_ttl = int(get("access_ttl", "3600"))
        self.refresh_ttl = int(get("refresh_ttl", str(30 * 86400)))
        self.trust_proxy = str(get("trust_proxy", "1")) == "1"

    @property
    def mcp_url(self):
        return self.public_url + "/mcp"

    @property
    def db_path(self):
        return os.path.join(self.data_dir, "relay.db")
