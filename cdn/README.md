# Maraview enhanced HMI CDN

Serves `https://hmicdn.maramat.cz/v1/` (container `hmicdn` on edesk@10.1.1.10, `~/docker/hmicdn`, behind Caddy).

The PLC's web page downloads `manifest.json`, then the bundle it names, and runs the bundle only if its
Ed25519 signature matches the public key baked into the page (`src/main/resources/web/hmicdn.pub`).
If the server is unreachable, the signature is wrong or the bundle throws, the page keeps its built-in display.

Release:

    ./build.sh 1.1.0        # signs with ~/.maramat/hmicdn-signing.pem (back this key up; keep it off the server)
    ./deploy.sh             # uploads bundles first, manifest last

Never overwrite a published `enhanced-<version>.js`: it is cached as immutable. Changing the signing key means
re-exporting every PLC page, because the public key is part of the page.
