"""Check the static production contract over TLS, with optional pre-cutover DNS override."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile
from urllib.parse import quote, urlsplit

from release import PINS, require


def verify(origin, manifest, ip, ca):
    parsed = urlsplit(origin)
    require(parsed.scheme == 'https' and parsed.hostname == 'app.duit-now.my' and not any((parsed.username, parsed.password, parsed.path, parsed.query, parsed.fragment)), 'Use the trusted app HTTPS origin only')
    require(len(manifest) == PINS['publicFiles'] and 'staticwebapp.config.json' not in manifest, 'Unexpected public manifest')
    args = ['curl', '--silent', '--show-error', '--compressed', '--max-time', '15']
    if ip:
        args += ['--resolve', f'{parsed.hostname}:{parsed.port or 443}:{ip}']
    if ca:
        args += ['--cacert', str(ca)]
    first_byte_ms = None
    with tempfile.TemporaryDirectory() as tmp:
        headers = Path(tmp) / 'headers'
        body = Path(tmp) / 'body'

        def fetch(path):
            status, first_byte = subprocess.check_output([
                *args, '--dump-header', str(headers), '--output', str(body),
                '--write-out', '%{http_code} %{time_starttransfer}', origin + '/' + quote(path),
            ], text=True, timeout=17).split()
            values = dict(line.split(': ', 1) for line in headers.read_text().lower().splitlines() if ': ' in line)
            return int(status), round(float(first_byte) * 1000, 1), values, hashlib.sha256(body.read_bytes()).hexdigest()

        for path, checksum in (manifest | {name: manifest['index.html'] for name in ('', 'login', 'dashboard', 'settings/avatar')}).items():
            status, latency, values, actual = fetch(path)
            require(status == 200 and actual == checksum, f'{path}: HTTP {status} or checksum mismatch')
            for name in ('strict-transport-security', 'x-content-type-options', 'x-frame-options',
                         'referrer-policy', 'permissions-policy', 'content-security-policy'):
                require(name in values, f'{path}: missing {name}')
            require(values['x-content-type-options'] == 'nosniff', f'Unexpected security headers for {path}')
            require(values['x-frame-options'] == 'deny', f'Unexpected security headers for {path}')
            require("script-src 'self'" in values['content-security-policy'], f'Unexpected security headers for {path}')
            require('https://api.duit-now.my' in values['content-security-policy'], f'Unexpected security headers for {path}')
            if path.startswith('assets/') and path.endswith(('.js', '.css')):
                require(values['cache-control'] == 'public, max-age=31536000, immutable', path)
                expected_mime = ('text/css',) if path.endswith('.css') else ('text/javascript', 'application/javascript')
                require(values['content-type'].split(';')[0] in expected_mime, path)
            if path in ('', 'index.html', 'login', 'dashboard', 'settings/avatar'):
                require(values['cache-control'] == 'public, max-age=0, must-revalidate', path)
                require(values['content-type'].startswith('text/html'), path)
            if not path:
                first_byte_ms = latency
        for path in ('api', 'api/ping', 'auth/login', 'actuator/health', 'gmail/callback',
                     'v3/api-docs', 'swagger-ui/index.html', 'assets/', 'assets/missing.js',
                     'missing.css', 'merchants', 'financial-habits', 'unrecognized-route', 'staticwebapp.config.json', 'vercel.json', '.env', '.git/config', 'src/main.ts'):
            status, _, values, _ = fetch(path)
            require(status == 404 and 'immutable' not in values.get('cache-control', ''), f'{path}: expected uncached 404, got {status}')
    print(f'HTTPS_SITE_PASS files={len(manifest)} spa=4 denied_or_missing=18 root_ttfb_ms={first_byte_ms}')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('origin')
    parser.add_argument('manifest', type=Path)
    parser.add_argument('--resolve-to')
    parser.add_argument('--ca', type=Path)
    args = parser.parse_args()
    verify(args.origin, json.loads(args.manifest.read_bytes()), args.resolve_to, args.ca)
