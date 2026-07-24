# Runtime secrets

Place the production Google service-account file at
`secrets/google-service-account.json` on the VM and set its mode to `600`.
Set its owner to UID/GID `10001`, matching the non-root API container user.

Everything in this directory except this README and `.gitkeep` is ignored by
Git. Never commit service-account JSON files.
