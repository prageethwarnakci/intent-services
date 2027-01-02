#!/usr/bin/env bash
#
# Posts the `mirror-ci` commit status to the source repository.
#
# Derived from an earlier mirror script of the same kind, which this CI mirror adapts. What changed:
#   - the two named results of that script are six: one per service job and one for the contract-conformance job
#     (RESULT_IA_MS, RESULT_IC_MS, RESULT_ICB_MS, RESULT_ID_MS, RESULT_II_MS, RESULT_CONFORMANCE);
#   - the loop variables are named apart from the owner/name variables, so the two cannot be confused;
#   - the final status follows the CI plan: a first job of the run (the plan) selects the services that the branch
#     changed, and only the jobs it selected count (PLAN_RESULT and PLAN_SELECTION, below);
#   - the call prints nothing: the answer of the API names the source repository and the user of the token, and the
#     log of the mirror is public;
#   - the call, the context, the Source-Commit rule and the error handling are the earlier script's, unchanged.
#
# CI runs in the mirror repository. The mirror holds one snapshot commit per published branch, and that commit's
# message ends with `Source-Commit: <sha of the source commit>` (written by the publisher that fills the mirror).
# This script reads that line from the commit checked out in the current directory (HEAD) and writes the status to
# that commit in the source repository, so it shows on the pull request there. No sha is taken from the
# environment: the status can only go to the commit the snapshot names. The mirror's ci.yml runs this from two
# mirror-only jobs:
#   post-mirror-ci-status.sh pending   at the start of the run
#   post-mirror-ci-status.sh final     after the other jobs, with the plan's and their results in PLAN_* and RESULT_*
#
# Environment:
#   GH_TOKEN     token that can write commit statuses on SOURCE_REPO (the SOURCE_STATUS_TOKEN secret)
#   SOURCE_REPO  owner/name of the repository the status goes to
#   RUN_URL      link to the mirror run; shown as the status's Details link
#   PLAN_RESULT  final only: the result of the plan job (`needs.plan.result`)
#   PLAN_SELECTION
#                final only: the plan job's `selection` output: the names of the jobs it selected, each of ia-ms, ic-ms,
#                icb-ms, id-ms, ii-ms and conformance, separated by single spaces, or the one word `none`
#   RESULT_IA_MS, RESULT_IC_MS, RESULT_ICB_MS, RESULT_ID_MS, RESULT_II_MS, RESULT_CONFORMANCE
#                final only: the result of each CI job (`needs.<job>.result`): the five service jobs and the
#                contract-conformance job; a name of the selection reads the variable of the same job (ia-ms reads
#                RESULT_IA_MS, and so on)
#
# The results are six named variables and not one list, so a selected job that did not report cannot hide behind the
# others. The state of the final status, in this order:
#   1. PLAN_RESULT is not exactly `success` (failed, cancelled, skipped, empty, not reported): error, whatever the rest.
#   2. PLAN_SELECTION cannot be read: error. It is read only when it is the one word `none`, or known names, each once,
#      separated by single spaces (no other separator, no leading or trailing space, no name next to `none`).
#   3. `none`: success, because no service changed; the six results are not read.
#   4. Names: only the results of the selected jobs count; a job that was not selected is ignored, whatever its result,
#      and the order of the names does not matter. The state is success only when every selected result is `success`;
#      failure when any selected result is `failure` (even next to a cancelled, skipped or missing one); error otherwise
#      (cancelled, skipped, empty, not reported, or a word this script does not know).
# It never reports success for something it could not read: a plan or a selection it cannot trust is an error, never
# "nothing to run", and the selection is compared as text, never expanded as a pattern.
#
# Tested in the source repository (real git, a `gh` stub; no network).

set -euo pipefail

CONTEXT="mirror-ci"

# The variable that holds the result of the job a name of the plan's selection stands for. It sets job_var, and sets it
# empty for a name that is none of the six, so a name this script does not know never maps to a variable by accident.
set_job_var() {
  case "$1" in
    ia-ms) job_var="RESULT_IA_MS" ;;
    ic-ms) job_var="RESULT_IC_MS" ;;
    icb-ms) job_var="RESULT_ICB_MS" ;;
    id-ms) job_var="RESULT_ID_MS" ;;
    ii-ms) job_var="RESULT_II_MS" ;;
    conformance) job_var="RESULT_CONFORMANCE" ;;
    *) job_var="" ;;
  esac
}

# Reads PLAN_SELECTION and returns 1 when it cannot be read. Otherwise it returns 0 and sets none_selected (true for the
# one word `none`) and selected_vars (the result variables of the selected jobs, separated by spaces).
# The value is split with parameter expansion and compared as text only. It is never word-split or used as a pattern,
# so a glob character in it stays a character, and cannot name a file of the current directory or pass for a job.
read_selection() {
  local rest="${PLAN_SELECTION-}" name
  none_selected=false
  selected_vars=""
  if [ "$rest" = "none" ]; then
    none_selected=true
    return 0
  fi
  # Empty, or a leading, trailing or doubled space: names are separated by single spaces and nothing else.
  case "$rest" in
    "" | " "* | *" " | *"  "*) return 1 ;;
  esac
  while [ -n "$rest" ]; do
    case "$rest" in
      *" "*)
        name="${rest%% *}"
        rest="${rest#* }"
        ;;
      *)
        name="$rest"
        rest=""
        ;;
    esac
    set_job_var "$name"
    if [ -z "$job_var" ]; then
      return 1
    fi
    case " $selected_vars " in
      *" $job_var "*) return 1 ;;
    esac
    selected_vars="${selected_vars:+${selected_vars} }${job_var}"
  done
  return 0
}

mode="${1:-}"
case "$mode" in
  pending | final) ;;
  *)
    echo "usage: post-mirror-ci-status.sh pending|final" >&2
    exit 2
    ;;
esac

: "${GH_TOKEN:?the SOURCE_STATUS_TOKEN secret is not set, so the ${CONTEXT} status cannot be posted to the source repository}"
: "${SOURCE_REPO:?SOURCE_REPO is not set}"
: "${RUN_URL:?RUN_URL is not set}"

# The source commit: the one Source-Commit line of the checked-out snapshot's message. It goes into an API path, so
# it must be exactly a lower-case 40-character hash, and there must be exactly one such line.
message="$(git log -1 --format=%B HEAD 2>/dev/null)" || {
  echo "Cannot read the Source-Commit line: this directory has no checked-out commit." >&2
  exit 1
}
trailers="$(printf '%s\n' "$message" | grep -c '^Source-Commit:' || true)"
SHA="$(printf '%s\n' "$message" | sed -n 's/^Source-Commit: \([0-9a-f]\{40\}\)$/\1/p')"
if [ "$trailers" != "1" ] || ! [[ "$SHA" =~ ^[0-9a-f]{40}$ ]]; then
  echo "The checked-out commit needs exactly one 'Source-Commit: <40 hex characters>' line in its message (found ${trailers})." >&2
  exit 1
fi

# This goes into an API path too: accept only what an owner/name looks like.
if ! [[ "$SOURCE_REPO" =~ ^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$ ]]; then
  echo "SOURCE_REPO is not of the form owner/name." >&2
  exit 1
fi
repo_owner="${SOURCE_REPO%%/*}"
repo_name="${SOURCE_REPO#*/}"
if [ "$repo_owner" = "." ] || [ "$repo_owner" = ".." ] || [ "$repo_name" = "." ] || [ "$repo_name" = ".." ]; then
  echo "SOURCE_REPO is not of the form owner/name." >&2
  exit 1
fi

if [ "$mode" = "pending" ]; then
  state="pending"
  description="CI is running in the mirror repository"
elif [ "${PLAN_RESULT:-}" != "success" ]; then
  # Without a plan that succeeded there is no trustworthy list of jobs, so no result of a job is read.
  state="error"
  description="CI plan did not complete in the mirror repository"
elif ! read_selection; then
  state="error"
  description="CI plan selection could not be read"
elif [ "$none_selected" = true ]; then
  state="success"
  description="No service changed in the mirror"
else
  # Only the selected jobs count: the plan skipped the others on purpose, so their results say nothing.
  saw_failure=false
  all_success=true
  none_reported=true
  for result_var in $selected_vars; do
    result="${!result_var:-}"
    if [ -n "$result" ]; then
      none_reported=false
    fi
    case "$result" in
      success) ;;
      failure)
        saw_failure=true
        all_success=false
        ;;
      *) all_success=false ;;
    esac
  done
  if [ "$saw_failure" = true ]; then
    state="failure"
    description="CI failed in the mirror repository"
  elif [ "$all_success" = true ]; then
    state="success"
    description="CI passed in the mirror repository"
  elif [ "$none_reported" = true ]; then
    state="error"
    description="CI reported no job results from the mirror repository"
  else
    state="error"
    description="CI did not complete in the mirror repository (a job was cancelled, skipped or not reported)"
  fi
fi

# The answer of the call names the private repository and the user of the token, and the log of the mirror is public, so
# nothing of it is printed: `--silent` stops the client from printing the answer, and the redirect makes sure of it on
# standard output. A failing call still fails the script (set -e), and the client's own error line on standard error stays.
gh api --silent --method POST "repos/${SOURCE_REPO}/statuses/${SHA}" \
  -f state="$state" \
  -f context="$CONTEXT" \
  -f description="${description:0:140}" \
  -f target_url="$RUN_URL" > /dev/null
