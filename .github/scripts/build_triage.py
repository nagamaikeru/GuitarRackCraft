#!/usr/bin/env python3
"""Fast triage of trusted push builds. Never execute triggering source/logs."""
import json
import os
import re
import subprocess
import sys
from pathlib import Path

ALLOWED = {
    "CI": {"music-integration"},
    "Music Auto Release": {"music-integration"},
    "SPARTA compatibility VST3": {"sparta-compat-test"},
}
TRANSIENT = re.compile(
    r"(?i)(temporary failure in name resolution|could not resolve host|"
    r"connection reset by peer|connection timed out|"
    r"HTTP (?:status(?: code)? )?(?:502|503|504)\b|"
    r"the runner has received a shutdown signal|"
    r"the runner has lost communication with the server)"
)
SETUP_STEPS = {"Set up job", "Run actions/checkout@v4", "Checkout"}

def classify(run, jobs, logs):
    failed = [j for j in jobs if j.get("conclusion") in ("failure", "timed_out")]
    if run.get("conclusion") == "success":
        return "success"
    if run.get("conclusion") not in ("failure", "timed_out"):
        return "ignored"
    # Do not retry signed distribution or any run where build work failed.
    if run.get("name") == "Music Auto Release" or run.get("run_attempt") != 1:
        return "needs_review"
    if not failed:
        return "needs_review"
    for j in failed:
        steps = [s for s in j.get("steps", []) if s.get("conclusion") in ("failure", "timed_out")]
        if not steps or any(s.get("name") not in SETUP_STEPS for s in steps):
            return "needs_review"
        if not TRANSIENT.search(logs.get(j["id"], "")):
            return "needs_review"
    return "retry_infrastructure"

def self_test():
    run = {"name": "CI", "run_attempt": 1, "conclusion": "failure"}
    job = {"id": 10, "conclusion": "failure", "steps": [{"name": "Set up job", "conclusion": "failure"}]}
    assert classify(run,[job],{10:"connection timed out"}) == "retry_infrastructure"
    assert classify(run,[job],{10:"authentication failed"}) == "needs_review"
    assert classify(dict(run,run_attempt=2),[job],{10:"connection timed out"}) == "needs_review"
    assert classify(dict(run,name="Music Auto Release"),[job],{10:"connection timed out"}) == "needs_review"
    assert classify(run,[dict(job,steps=[{"name":"Compile","conclusion":"failure"}])],{10:"connection timed out"}) == "needs_review"
    assert classify(dict(run,conclusion="success"),[],{}) == "success"
    assert classify(dict(run,conclusion="cancelled"),[],{}) == "ignored"
    print("Triage policy tests passed")

def gh(*args, expect_json=True):
    result = subprocess.run(["gh","api",*args],capture_output=True,check=True,timeout=50)
    return json.loads(result.stdout) if expect_json else result.stdout.decode("utf-8",errors="replace")

def main():
    repo = os.environ["GITHUB_REPOSITORY"]
    run = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())["workflow_run"]
    branch = run["head_branch"]
    name = run["name"]
    sha = run["head_sha"]
    rid = int(run["id"])
    attempt = int(run["run_attempt"])
    if (run.get("head_repository",{}).get("full_name") != repo
        or run.get("event") != "push" or branch not in ALLOWED.get(name,set())
        or not re.fullmatch(r"[0-9a-f]{40}",sha)):
        print("Ignoring out-of-scope build")
        return
    current = gh(f"repos/{repo}/branches/{branch}")["commit"]["sha"]
    if current != sha:
        print("Ignoring superseded commit")
        return
    actual = gh(f"repos/{repo}/actions/runs/{rid}")
    if actual["status"] != "completed" or actual["run_attempt"] != attempt:
        print("Ignoring superseded or already retried attempt")
        return
    jobs = []
    for page in range(1,21):
        batch = gh(f"repos/{repo}/actions/runs/{rid}/attempts/{attempt}/jobs?per_page=100&page={page}")["jobs"]
        jobs.extend(batch)
        if len(batch)<100:
            break
    else:
        raise RuntimeError("Too many jobs to classify safely")
    logs = {}
    if name != "Music Auto Release" and attempt == 1 and run["conclusion"] in ("failure","timed_out"):
        for j in jobs:
            if j.get("conclusion") not in ("failure","timed_out"):
                continue
            steps = [s for s in j.get("steps",[]) if s.get("conclusion") in ("failure","timed_out")]
            if steps and all(s.get("name") in SETUP_STEPS for s in steps):
                try:
                    logs[j["id"]] = gh(f"repos/{repo}/actions/jobs/{int(j['id'])}/logs",expect_json=False)
                except (subprocess.SubprocessError,ValueError):
                    pass
    decision = classify(run,jobs,logs)
    if decision == "ignored":
        return
    url = f"https://github.com/{repo}/actions/runs/{rid}"
    summary = [f"### Build triage: {name}",f"- Branch: {branch}",f"- Commit: {sha}",f"- Attempt: {attempt}",f"- Decision: {decision}",f"- [Original run]({url})"]
    # Never print arbitrary logs or source. Job names are shown only as escaped Markdown.
    for j in jobs:
        if j.get("conclusion") in ("failure","timed_out"):
            summary.append(f"- Failed job: [job {int(j['id'])}]({url}/job/{int(j['id'])})")
    if decision == "retry_infrastructure":
        # Re-check branch and attempt before the side effect.
        latest = gh(f"repos/{repo}/actions/runs/{rid}")
        if gh(f"repos/{repo}/branches/{branch}")["commit"]["sha"] != sha or latest["status"]!="completed" or latest["run_attempt"]!=attempt:
            print("Run or branch changed before retry")
            return
        gh("-X","POST",f"repos/{repo}/actions/runs/{rid}/rerun-failed-jobs",expect_json=False)
        summary.append("- One retry requested; no source edits.")
    else:
        summary.append("- No automatic source edits. Code failures require source-aware repair.")
    with open(os.environ["GITHUB_STEP_SUMMARY"],"a",encoding="utf-8") as f:
        f.write("\n".join(summary)+"\n")
    state = "success" if decision=="success" else "pending" if decision=="retry_infrastructure" else "failure"
    context = "fast-triage/" + {"CI":"ci","Music Auto Release":"music-release","SPARTA compatibility VST3":"sparta"}[name]
    gh("-X","POST",f"repos/{repo}/statuses/{sha}","-f",f"state={state}","-f",f"context={context}","-f",f"target_url={url}","-f",f"description={decision}")
    if decision=="needs_review":
        print("::error::Build failed; source-aware repair required. See original run.")
        sys.exit(1)

if __name__=="__main__":
    if "--self-test" in sys.argv:
        self_test()
    else:
        main()
