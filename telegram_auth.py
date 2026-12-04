import json
import os
import re
from base64 import urlsafe_b64decode
from time import time
from urllib.parse import parse_qsl

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey

MAX_INIT_DATA_BYTES = 8192
MAX_INIT_DATA_AGE = 3600
TELEGRAM_KEY = Ed25519PublicKey.from_public_bytes(bytes.fromhex(
    "e7bf03a2fa4602af4580703d88dda5bb59f32ed8b02a56c187fe7d34caed242d"
))


def is_telegram_admin(init_data):
    bot_id = os.getenv("TELEGRAM_BOT_ID", "").strip()
    admin_id = os.getenv("TELEGRAM_ADMIN_ID", "").strip()
    if not all(re.fullmatch(r"[1-9][0-9]{0,15}", value) for value in (bot_id, admin_id)):
        return False

    try:
        pairs = parse_qsl(init_data, keep_blank_values=True, strict_parsing=True,
                          errors="strict", max_num_fields=40)
        fields = dict(pairs)
        if len(fields) != len(pairs) or any(
            not re.fullmatch(r"[a-z][a-z0-9_]*", key) or "\n" in value or "\r" in value
            for key, value in pairs
        ):
            return False

        signature = fields.pop("signature")
        if not re.fullmatch(r"[A-Za-z0-9_-]{86}(?:==)?", signature):
            return False
        fields.pop("hash", None)
        auth_date = fields["auth_date"]
        if not re.fullmatch(r"[0-9]{1,12}", auth_date):
            return False
        age = time() - int(auth_date)
        if not -30 <= age <= MAX_INIT_DATA_AGE:
            return False

        # Telegram's signature binds all these fields to the configured bot.
        lines = [f"{bot_id}:WebAppData"]
        lines.extend(f"{key}={value}" for key, value in sorted(fields.items()))
        TELEGRAM_KEY.verify(urlsafe_b64decode(signature.rstrip("=") + "=="),
                            "\n".join(lines).encode("utf-8"))
        user = json.loads(fields["user"])
        return isinstance(user, dict) and type(user.get("id")) is int and str(user["id"]) == admin_id
    except (InvalidSignature, KeyError, ValueError):
        return False
