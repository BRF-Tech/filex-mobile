#!/bin/sh
# Starts the jobs of a run again that never got a runner:
#
#   scripts/ci/run-again.sh OWNER/REPO RUN ATTEMPT       (DRY_RUN=1 only says so)
#
# A job cancelled by a newer push also has no step; what tells the two apart is
# GitHub's own note on the job ("not acquired by Runner"). Starting a
# superseded run again would cancel the newer one.
set -eu
REPO=${1:?usage: scripts/ci/run-again.sh OWNER/REPO RUN ATTEMPT}
RUN=${2:?the run}
ATTEMPT=${3:?its attempt}
again=
for job in $(gh api "repos/$REPO/actions/runs/$RUN/attempts/$ATTEMPT/jobs?per_page=100" \
  --jq '.jobs[] | select(.conclusion != "success" and .conclusion != "skipped" and (.steps | length) == 0) | .id'); do
  if gh api "repos/$REPO/check-runs/$job/annotations" --jq '.[].message' | grep -q 'not acquired by Runner'; then
    again="$again $job"
  fi
done
if [ -z "$again" ]; then
  echo "run $RUN, attempt $ATTEMPT: every job had a runner"
  exit 0
fi
echo "run $RUN, attempt $ATTEMPT: no runner for$again"
[ -n "${DRY_RUN:-}" ] || gh api -X POST "repos/$REPO/actions/runs/$RUN/rerun-failed-jobs" >/dev/null
