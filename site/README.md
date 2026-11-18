# OC Remote website

Static product landing page for OC Remote. It has no build step or runtime dependencies.

## Preview

Serve the repository root so relative assets resolve correctly:

```bash
python3 -m http.server 8080 --directory site
```

Then open `http://localhost:8080`.

The page can be deployed to any static host by publishing the contents of `site/`.
