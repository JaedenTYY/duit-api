"""Verify and stage the frozen single-VM release without deploying it."""
import argparse
from contextlib import contextmanager
import fcntl
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import stat
import subprocess
import tarfile
import tempfile
import urllib.request
import zipfile

HERE = Path(__file__).resolve().parent
PINS = json.loads((HERE / 'release.json').read_bytes())
AZURE_CONFIG = 'staticwebapp.config.json'


def require(condition, message):
    if not condition:
        raise SystemExit(message)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def file_hash(path):
    with path.open('rb') as file:
        return hashlib.file_digest(file, 'sha256').hexdigest()


def manifest(path):
    raw = path.read_bytes()
    require(digest(raw) == PINS['manifestSha256'], 'Frontend manifest checksum mismatch')
    files = json.loads(raw)
    require(len(files) == PINS['staticFiles'] and AZURE_CONFIG in files, 'Unexpected frontend manifest')
    for name, checksum in files.items():
        parts = PurePosixPath(name).parts
        require(
            parts and all(re.fullmatch(r'[A-Za-z0-9_-][A-Za-z0-9_.-]*', p) for p in parts)
            and '/'.join(parts) == name and re.fullmatch(r'[a-f0-9]{64}', checksum),
            'Unsafe frontend manifest entry',
        )
    return files


def directory(path):
    found = {}
    for entry in path.rglob('*'):
        require(not entry.is_symlink(), 'Frontend directory contains a link')
        if entry.is_file():
            found[entry.relative_to(path).as_posix()] = file_hash(entry)
        else:
            require(entry.is_dir(), 'Frontend directory contains a special file')
    return found


@contextmanager
def locked(root):
    root.mkdir(parents=True, exist_ok=True)
    descriptor = os.open(root, os.O_DIRECTORY)
    try:
        fcntl.flock(descriptor, fcntl.LOCK_EX)
        yield
    finally:
        os.close(descriptor)


def public_files(files):
    return {name: sha for name, sha in files.items() if name != AZURE_CONFIG}


def stage(root, archive, manifest_file):
    files = manifest(manifest_file)
    public = public_files(files)
    require(len(public) == PINS['publicFiles'], 'Unexpected public file count')
    require(file_hash(archive) == PINS['frontendZipSha256'], 'Frontend ZIP checksum mismatch')
    with zipfile.ZipFile(archive) as source:
        entries = source.infolist()
        require(len(entries) == len(files) and {e.filename for e in entries} == set(files), 'Unexpected ZIP file set')
        for entry in entries:
            require(not entry.is_dir() and not stat.S_ISLNK(entry.external_attr >> 16), 'Invalid ZIP member')
            require(digest(source.read(entry)) == files[entry.filename], f'Frontend checksum mismatch: {entry.filename}')
        with locked(root):
            releases = root / 'releases'
            releases.mkdir(exist_ok=True)
            target = releases / PINS['frontend']
            manifests = root / 'manifests'
            manifests.mkdir(exist_ok=True)
            if target.exists():
                require(not target.is_symlink() and directory(target) == public, 'Existing frontend release differs')
            else:
                temporary = Path(tempfile.mkdtemp(prefix='.stage-', dir=releases))
                try:
                    for name in public:
                        path = temporary / name
                        path.parent.mkdir(parents=True, exist_ok=True)
                        path.write_bytes(source.read(name))
                    temporary.chmod(0o755)
                    os.rename(temporary, target)
                finally:
                    if temporary.exists():
                        shutil.rmtree(temporary)
            (manifests / (PINS['frontend'] + '.json')).write_text(json.dumps(public, sort_keys=True) + '\n')
    print(f'FRONTEND_STAGE_PASS original={len(files)} public={len(public)} sha={PINS["frontend"]}')


def installed(root, release):
    require(re.fullmatch(r'releases/[a-f0-9]{40}', release), 'Unsafe frontend release link')
    path = root / release
    marker = root / 'manifests' / (path.name + '.json')
    require(path.is_dir() and not path.is_symlink() and marker.is_file() and not marker.is_symlink(), 'Unknown frontend release')
    return directory(path), json.loads(marker.read_bytes())


def replace_pointer(path, destination):
    temporary = path.with_name('.' + path.name + '.next')
    if temporary.is_symlink():
        temporary.unlink()
    temporary.symlink_to(destination)
    try:
        os.replace(temporary, path)
    finally:
        temporary.unlink(missing_ok=True)


def switch(root, release, rollback=False):
    with locked(root):
        current = root / 'current'
        previous = root / 'previous'
        old = os.readlink(current) if current.is_symlink() else None
        if rollback:
            require(previous.is_symlink() and old, 'No previous local release. Use the approved DNS rollback.')
            release = os.readlink(previous)
        actual, expected = installed(root, release)
        require(len(actual) > 0 and actual == expected and AZURE_CONFIG not in actual, 'Installed payload failed verification')
        require(current.is_symlink() or not current.exists(), 'Current path is not a release link')
        if old and old != release:
            past, previous_manifest = installed(root, old)
            require(past == previous_manifest, 'Current release is not fit for rollback')
        if old and old != release:
            replace_pointer(previous, old)
        replace_pointer(current, release)
    print(f'FRONTEND_SWITCH_PASS release={release.split("/")[-1]}')


def verify_oci(archive):
    require(file_hash(archive) == PINS['ociArchiveSha256'], 'OCI archive checksum mismatch')
    with tarfile.open(archive) as source:
        index = json.load(source.extractfile('index.json'))
        descriptors = index['manifests']
        require(len(descriptors) == 1 and descriptors[0]['digest'] == PINS['ociManifestDigest'], 'Unexpected OCI manifest')
        def verify_blob(descriptor):
            sha = descriptor['digest']
            require(re.fullmatch(r'sha256:[a-f0-9]{64}', sha), 'Invalid OCI blob checksum')
            entry = source.getmember('blobs/sha256/' + sha[7:])
            require(entry.isfile() and entry.size == descriptor['size'], 'OCI blob size mismatch')
            with source.extractfile(entry) as stream:
                require(hashlib.file_digest(stream, 'sha256').hexdigest() == sha[7:], 'OCI blob checksum mismatch')
            return entry
        image = json.load(source.extractfile(verify_blob(descriptors[0])))
        require(image['config']['digest'] == PINS['ociConfigDigest'], 'OCI config digest mismatch')
        config = json.load(source.extractfile(verify_blob(image['config'])))
        require((config['os'], config['architecture']) == ('linux', 'amd64'), 'Incorrect image platform')
        require(config['config']['Labels']['org.opencontainers.image.revision'] == PINS['backend'], 'Wrong OCI revision')
        require(config['config']['User'] == 'duit', 'Unexpected image runtime user')
        for layer in image['layers']:
            verify_blob(layer)
    print(f'BACKEND_OCI_PASS revision={PINS["backend"]} layers={len(image["layers"])}')


def config(base, output):
    api = base.read_bytes()
    require(digest(api) == PINS['caddyBaseSha256'], 'Base Caddyfile differs from the frozen API release')
    content = api + b'\n' + (HERE / 'frontend.caddy').read_bytes()
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=output.parent, delete=False) as combined:
        temporary = Path(combined.name)
        combined.write(content)
    temporary.chmod(0o644)
    temporary.replace(output)


def verify_runs():
    owner = 'JaedenTYY'
    for repo, runs in PINS['runs'].items():
        front = repo == 'duit-web'
        for run, name in runs.items():
            result = json.loads(subprocess.check_output(
                ['gh', 'api', f'repos/{owner}/{repo}/actions/runs/{run}'], timeout=30,
            ))
            require(
                (result['head_sha'], result['head_branch'], result['event'], result['status'],
                 result['conclusion'], result['path']) ==
                (PINS['frontend' if front else 'backend'], 'deploy-azure-production' if front else 'main',
                 'push', 'completed', 'success', f'.github/workflows/{name}.yml'),
                f'Incorrect CI evidence: {repo}/{name}/{run}',
            )
            print(f'CI_PASS repo={repo} workflow={name} run={run}')
    front = f'https://raw.githubusercontent.com/{owner}/duit-web/{PINS["frontend"]}/'
    with urllib.request.urlopen(front + 'openapi.provenance.json', timeout=15) as response:
        provenance = json.load(response)
    with urllib.request.urlopen(front + 'openapi.json', timeout=15) as response:
        contract = digest(response.read(2 * 1024 * 1024))
    require((provenance['backendCommit'], provenance['openApiSha256'], contract) ==
            (PINS['backend'], PINS['openApiSha256'], PINS['openApiSha256']), 'OpenAPI provenance mismatch')
    print('OPENAPI_PASS')


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest='command', required=True)
    for name, args in (
        ('stage', ('root', 'archive', 'manifest')),
        ('activate', ('root', 'manifest')),
        ('rollback', ('root',)),
        ('verify-oci', ('archive',)),
        ('config', ('base', 'output')),
        ('verify-ci', ()),
    ):
        command = sub.add_parser(name)
        for argument in args:
            command.add_argument(argument, type=Path)
    args = parser.parse_args()
    if args.command == 'stage':
        stage(args.root, args.archive, args.manifest)
    elif args.command == 'activate':
        release = 'releases/' + PINS['frontend']
        actual, recorded = installed(args.root, release)
        require(actual == recorded == public_files(manifest(args.manifest)), 'Activation manifest mismatch')
        switch(args.root, release)
    elif args.command == 'rollback':
        switch(args.root, None, rollback=True)
    elif args.command == 'verify-oci':
        verify_oci(args.archive)
    elif args.command == 'config':
        config(args.base, args.output)
    else:
        verify_runs()


if __name__ == '__main__':
    main()
