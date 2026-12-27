from __future__ import annotations

import logging
import re
from typing import Iterable

_AUTH_HEADER_RE = re.compile(r"(Bearer\s+)([A-Za-z0-9._\-~+/=]+)", re.IGNORECASE)
_COOKIE_KV_RE = re.compile(r"(Cookie\s*[:=]\s*)([^\r\n;]+(?:;\s*[^\r\n;]+)*)", re.IGNORECASE)
_API_KEY_PARAM_RE = re.compile(r"((?:api_key|apikey|token)=)([^&\s]+)", re.IGNORECASE)


class SecretRedactionFilter(logging.Filter):
    """Logging filter that redacts configured secrets, tokens, cookies, and API keys."""

    def __init__(self, secrets: Iterable[str]) -> None:
        super().__init__()
        self._secrets = sorted({s for s in secrets if s and len(s) >= 4}, key=len, reverse=True)

    def redact(self, text: str) -> str:
        result = text
        for secret in self._secrets:
            if secret in result:
                result = result.replace(secret, "[REDACTED]")
        result = _AUTH_HEADER_RE.sub(r"\1[REDACTED]", result)
        result = _COOKIE_KV_RE.sub(r"\1[REDACTED]", result)
        result = _API_KEY_PARAM_RE.sub(r"\1[REDACTED]", result)
        return result

    def filter(self, record: logging.LogRecord) -> bool:
        try:
            rendered = record.getMessage()
        except Exception:
            rendered = str(record.msg)
        redacted = self.redact(rendered)
        if redacted != rendered:
            record.msg = redacted
            record.args = ()
        return True


def configure_logging(level: str, secrets: Iterable[str]) -> SecretRedactionFilter:
    """Attach secret redaction filter to root and uvicorn loggers."""
    numeric_level = getattr(logging, level.upper(), logging.INFO)
    redactor = SecretRedactionFilter(secrets)

    root = logging.getLogger()
    root.setLevel(numeric_level)
    if not root.handlers:
        handler = logging.StreamHandler()
        handler.setFormatter(logging.Formatter("%(asctime)s %(levelname)s [%(name)s] %(message)s"))
        root.addHandler(handler)

    for logger_name in ("", "uvicorn", "uvicorn.access", "uvicorn.error", "httpx", "metadata_gateway"):
        lg = logging.getLogger(logger_name)
        lg.filters = [f for f in lg.filters if not isinstance(f, SecretRedactionFilter)]
        lg.addFilter(redactor)
        for handler in lg.handlers:
            handler.filters = [f for f in handler.filters if not isinstance(f, SecretRedactionFilter)]
            handler.addFilter(redactor)

    return redactor
