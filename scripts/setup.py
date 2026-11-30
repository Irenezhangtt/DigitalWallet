#!/usr/bin/env python3
"""Create local-only secrets. Never overwrite an existing environment file."""
from pathlib import Path
import secrets
root = Path(__file__).resolve().parents[1]
destination = root / '.env'
if destination.exists():
    print('.env already exists; left unchanged.')
else:
    text = (root / '.env.example').read_text()
    lines = []
    for line in text.splitlines():
        if line.endswith('=replace_me'):
            line = line.split('=', 1)[0] + '=' + secrets.token_urlsafe(24)
        lines.append(line)
    destination.write_text('\n'.join(lines) + '\n')
    destination.chmod(0o600)
    print('Created .env with local secrets. Read ADMIN_USERNAME / ADMIN_PASSWORD there to sign in as administrator.')
