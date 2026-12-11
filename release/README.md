# Music Stereo signed release requests

For future signed releases, commit the code changes and update `release/music.json` in the same atomic push to `music-integration`.
Example for the NEXT release after v0.2.3 / code 104 has published successfully:

```json
{"version_name":"0.2.4","version_code":105}
```

Do not create this request until the preceding signed release is published and the next code changes are ready. Each request must increment the previous published version code by exactly one and increase the stable version name. Ordinary commits that do not change the request file do not trigger signed releases.

The Music Auto Release workflow validates the request, runs CI on the exact push SHA, and calls the existing signed Build & Deploy workflow only on success. It uses the same signing certificate and delta generator, never uploads to Play Store, and does not publish a new tag if CI fails. Existing manual Build & Deploy remains available. If a release workflow fails, inspect and rerun the failed workflow rather than publishing a duplicate version. Avoid manual releases while an automatic signed release is active.

No release request is included in the automation setup commit; it must not duplicate the already-started v0.2.3 manual build.
