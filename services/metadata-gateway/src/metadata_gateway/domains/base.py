from __future__ import annotations

from typing import Protocol


class MediaDomainModule(Protocol):
    """Extension contract for vertical media domains (video, music, artist, album, audiobook)."""

    domain_name: str
    api_prefix: str
