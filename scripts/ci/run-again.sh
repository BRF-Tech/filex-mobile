#!/bin/sh
# Starts the jobs of a run again that never got a runner:
#
#   scripts/ci/run-again.sh OWNER/REPO RUN ATTEMPT       (DRY_RUN=1 only says so)
#
# A job cancelled by a newer push also has no step; what tells the two apart is
# GitHub's own note on the job ("not acquired by Runner"). Starting a
# superseded run again would cancel the newer one.
#
# A job that did run and failed stays failed. GitHub starts single jobs of a
# run one at a time: with a second one waiting, the next attempt's end brings
# this script here again, and it is found then.
set -eu
REPO=${1:?usage: scripts/ci/run-again.sh OWNER/REPO RUN ATTEMPT}
RUN=${2:?the run}
ATTEMPT=${3:?its attempt}
# Pushed to since: the newer commit has a run of its own, which this one would cancel.
head=$(gh api "repos/$REPO/actions/runs/$RUN" --jq '"\(.head_branch) \(.head_sha)"')
now=$(gh api "repos/$REPO/branches/${head% *}" --jq .commit.sha) || now=
if [ "$now" != "${head##* }" ]; then
  echo "run $RUN: not the newest commit of ${head% *} any more"
  exit 0
fi
again=
ran=
for job in $(gh api "repos/$REPO/actions/runs/$RUN/attempts/$ATTEMPT/jobs?per_page=100" \
  --jq '.jobs[] | select(.conclusion != "success" and .conclusion != "skipped") | "\(.id):\(.steps | length)"'); do
  id=${job%%:*}
  if [ "${job##*:}" = 0 ] && gh api "repos/$REPO/check-runs/$id/annotations" --jq '.[].message' | grep -q 'not acquired by Runner'; then
    again="$again $id"
  else
    ran="$ran $id"
  fi
done
if [ -z "$again" ]; then
  echo "run $RUN, attempt $ATTEMPT: every job had a runner"
  exit 0
fi
echo "run $RUN, attempt $ATTEMPT: no runner for$again"
[ -z "${DRY_RUN:-}" ] || exit 0
if [ -z "$ran" ]; then
  gh api -X POST "repos/$REPO/actions/runs/$RUN/rerun-failed-jobs" >/dev/null
  exit 0
fi
for id in $again; do
  gh api -X POST "repos/$REPO/actions/jobs/$id/rerun" >/dev/null
  echo "job $id starts again"
  break
done
