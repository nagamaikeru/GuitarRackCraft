# Fast build failure triage

Installed on the default branch so GitHub's workflow_run completed event can trigger without a polling delay. Restricted to same-repository push runs of CI, Music Auto Release, and SPARTA compatibility VST3 on the two development branches. Superseded commits and attempts are ignored.

The monitor records a separate commit status and job summary, links to failed jobs, and requests one retry of failed jobs only for an explicitly recognized transient setup/checkout failure on the first attempt. Signed Music Auto Release runs are never retried by this monitor. No source code is rewritten, no logs are executed or published, and no release signing secrets are accessed. The monitoring workflow deliberately fails for errors requiring source repair so the error is visible in Actions. GitHub notification delivery depends on the user's notification settings.

The existing ChatGPT scheduled repair task remains responsible for source-aware fixes. There is no configured event bridge to ChatGPT or AI API key; this is immediate detection and limited retry, not immediate arbitrary AI code repair. GitHub may suppress downstream events caused by GITHUB_TOKEN; if a retry does not trigger a fresh monitor run the pending status may remain until a subsequent check. Always inspect the original run for the authoritative result.

The policy tests run before each event handling operation.
