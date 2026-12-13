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

## Software and firmware updates (`/updates/`)

MaraFlow and Maraview check `https://hmicdn.maramat.cz/updates/manifest.json` at start-up (Help > Check for
Updates). MaraFlow also compares a PLC's firmware with it on every connect, like the RTC drift check. The server
is not trusted: the manifest is one file `{"payload", "sig"}` signed with the release key
(`~/.maramat/update-signing.pem`, separate from the HMI key, never on the server), and every file is checked
against the sha256 in it. The public key is `src/main/resources/update-signing.pub` in both apps; a build
without that file does not check for updates.

To release, run `cdn/updates/release-wizard.sh` and pick the products and versions. It bumps `VERSION`
(or `PLC_HAL_FW_VERSION_*`), commits, tags `v<x.y.z>` and pushes; builds the macOS DMG or the firmware from a
clean checkout of the tag; waits for CI's Setup.exe and AppImage on the GitHub release; signs everything in
with `release.mjs` and publishes with `deploy.sh`. After a failure, run it again and pick the unfinished
version. `DRY_RUN=1` shows the plan and changes nothing. The steps by hand:

    node updates/release.mjs keygen                                  # once; back the key up offline
    node updates/release.mjs add maraflow windows-x64 MaraFlow-1.2.0-Setup.exe --notes "What changed"
    node updates/release.mjs add maraview windows-x64 Maraview-1.2.0-Setup.exe
    node updates/release.mjs add firmware bin F407PLC.bin              # version and model come from the image
    ./updates/deploy.sh                                              # files first, manifest last (atomic)

The manifest expires a year after signing (`release.mjs sign` + `deploy.sh` renews it). Windows installers run
with `/S /UPDATE`: they wait for the app to exit, replace it and start it again. Firmware is flashed with
MaraFlow's USB DFU flasher; bump `PLC_HAL_FW_VERSION_*` in the firmware for every release.
