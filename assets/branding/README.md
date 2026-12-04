# OC Remote branding

The editable source is `oc-remote-mark.svg`: two paths and the `data-background` palette attribute.

- Background: `#07110F`, near black with a mint tint.
- Upper half: `#F7F2E8`.
- Lower half: `#87EDD4`.
- No gray inset or outline.

Regenerate from the repository root:

```sh
python3 -m venv /tmp/oc-remote-branding-venv
/tmp/oc-remote-branding-venv/bin/python -m pip install -r scripts/requirements-branding.txt
/tmp/oc-remote-branding-venv/bin/python scripts/generate_branding.py
```

Use `--check` to verify generated assets without writing. Android builds use the checked-in assets and do not require these Python packages.

The generator updates Android vector resources, adaptive and themed launcher icons, legacy PNGs, `site/assets/logo.svg`, `site/assets/icon.png`, and `play-icon-512.png`.

The source shape is vertically centered for icon use. Adaptive foregrounds use a 0.60 scale on the 108 dp canvas, leaving generous space inside the 66 dp safe circle; their background is a separate unmasked layer. Legacy launcher PNGs use a matching 0.90 scale on the full icon tile. These launcher-specific scales are independent of the website, in-app logo and store export. The launcher controls the final mask. The in-app image is clipped by Compose, while web and legacy images use rounded backgrounds. The Google Play export is a full 512 px square with no baked-in mask or shadow.

The notification silhouette is white on transparency. Its gap is slightly widened for legibility at 24 dp. Themed launcher icons use a separate monochrome layer; the system may recolor them.
