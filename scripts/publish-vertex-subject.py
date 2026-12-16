#!/usr/bin/env python3
"""Publish a VM identity assertion to the API's read-only tmpfs bind mount."""

import base64
import json
import os
from pathlib import Path
import sys
import tempfile
import time
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener


DIRECTORY = Path("/run/duit-vertex-subject")
AZURE_IMDS = "http://169.254.169.254/metadata/identity/oauth2/token"


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def validate_assertion(token, tenant, principal, audience, now):
    if not isinstance(token, str) or not token.isascii() or any(c.isspace() for c in token):
        raise ValueError("invalid assertion")
    _, payload, _ = token.split(".")
    claims = json.loads(base64.urlsafe_b64decode(payload + "=" * (-len(payload) % 4)))
    if (claims["tid"], claims["oid"], claims["aud"]) != (tenant, principal, audience):
        raise ValueError("unexpected assertion identity")
    if not isinstance(claims["exp"], int) or claims["exp"] <= now + 300:
        raise ValueError("assertion near expiry")
    # Google validates the signature, issuer and expiration independently.


def main():
    tenant = os.environ["VERTEX_AZURE_TENANT_ID"]
    principal = os.environ["VERTEX_AZURE_PRINCIPAL_ID"]
    audience = os.environ["VERTEX_AZURE_APP_ID_URI"]
    client_id = os.environ["VERTEX_AZURE_CLIENT_ID"]
    if not all((tenant, principal, audience, client_id)):
        raise ValueError("incomplete host configuration")
    query = urlencode({"api-version": "2018-02-01", "resource": audience, "client_id": client_id})
    request = Request(f"{AZURE_IMDS}?{query}", headers={"Metadata": "true"})
    with build_opener(ProxyHandler({}), NoRedirect()).open(request, timeout=5) as response:
        token = json.loads(response.read(32769))["access_token"]
    validate_assertion(token, tenant, principal, audience, time.time())
    with tempfile.NamedTemporaryFile(mode="w", dir=DIRECTORY, delete=False) as output:
        temporary = Path(output.name)
        try:
            os.fchmod(output.fileno(), 0o640)
            output.write(token)
            output.flush()
            os.replace(temporary, DIRECTORY / "azure.jwt")
        finally:
            temporary.unlink(missing_ok=True)


if __name__ == "__main__":
    try:
        main()
    except Exception:
        print("VERTEX_SUBJECT_REFRESH_FAILED", file=sys.stderr)
        sys.exit(1)
    print("VERTEX_SUBJECT_REFRESH_OK")
