"""Token, code and rate-limit helpers. Secrets are only ever stored as SHA-256 hashes."""
import base64
import hashlib
import hmac
import secrets
import threading
import time


def new_token(prefix):
    return prefix + secrets.token_urlsafe(32)


def new_id(prefix):
    return prefix + secrets.token_hex(8)


def six_digit():
    return f"{secrets.randbelow(10**6):06d}"


def h(value):
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def pkce_ok(verifier, challenge):
    if not verifier or not challenge:
        return False
    if not 43 <= len(verifier) <= 128:
        return False
    digest = hashlib.sha256(verifier.encode("ascii", "ignore")).digest()
    calc = base64.urlsafe_b64encode(digest).rstrip(b"=").decode()
    return hmac.compare_digest(calc, challenge)


class RateLimiter:
    """Token bucket per key: `per_min` tokens a minute, bursts up to `burst`."""

    def __init__(self, per_min, burst=None):
        self.rate = per_min / 60.0
        self.burst = float(burst if burst is not None else max(1, per_min // 6))
        self.buckets = {}
        self.lock = threading.Lock()

    def allow(self, key):
        now = time.monotonic()
        with self.lock:
            tokens, last = self.buckets.get(key, (self.burst, now))
            tokens = min(self.burst, tokens + (now - last) * self.rate)
            if tokens < 1:
                self.buckets[key] = (tokens, now)
                return False
            self.buckets[key] = (tokens - 1, now)
            if len(self.buckets) > 5000:
                self.buckets.clear()
            return True
