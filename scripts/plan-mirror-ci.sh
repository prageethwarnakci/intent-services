#!/usr/bin/env bash
#
# Plans which jobs of the mirror's CI run for a pushed branch.
#
# The mirror holds one snapshot of the published files per branch, and its CI has one job for each of the five services
# (ia-ms, ic-ms, icb-ms, id-ms, ii-ms) and one for the contract-conformance run. A branch that changes one service does not
# need the other jobs. This script turns the list of the paths the branch changed into the choice of jobs, and the first job
# of the run (the plan) passes the choice on. It needs no git, no network and no token: the caller makes the list and the
# script only reads it, so the whole mapping can be tested with plain files.
#
# The rule is that a doubt runs everything. The plan is never smaller than the work the branch needs, and a path the mapping
# does not know is a reason to run all six jobs, never a reason to run none.
#
# Usage:
#   plan-mirror-ci.sh <event> <ref> [--no-diff]
#     event      the name of the event that started the run (`push`, `workflow_dispatch`, ...)
#     ref        the full ref the run is for (`refs/heads/feat/x`, `refs/heads/main`, `refs/tags/v1`)
#     --no-diff  the caller could not make the list (the fetch or the diff failed): standard input is not read and all six
#                jobs are selected. The third argument is this word exactly, or it is a usage error.
#   Both words are compared exactly, in lower case.
#
# Standard input: the changed paths, each ended by a NUL byte, as the paths of the mirror (`codebases/ia-ms/pom.xml`, with
# no leading folder of the source repository). The caller writes them with `git diff -z --no-renames --name-only`, so a
# name with a space, a newline or a non-ASCII byte arrives intact, and a moved file lists both its old and its new path.
# Each path is the whole string between two NUL bytes, as bytes: nothing is trimmed, unquoted or normalised, and the last
# path need not end with a NUL byte. An empty element (two NUL bytes in a row) is a path the mapping does not know.
#
# Mapping of a path (each is compared as text from its start; the slash after a folder name matters, so the folder
# `codebases/ia-ms-x/` is not `codebases/ia-ms/`):
#   codebases/ia-ms/                          ia-ms
#   codebases/ic-ms/                          ic-ms
#   codebases/icb-ms/                         icb-ms
#   codebases/id-ms/                          id-ms
#   codebases/ii-ms/                          ii-ms
#   sdd/validation/fixtures/id-ms-chart/      ic-ms (its tests read the two fixture files kept there)
#   contracts/                                ii-ms and conformance (ii-ms copies the schemas into its jar and reads the
#                                             examples and the expected failures; the conformance run reads the contracts)
#   any other path                            all six: the toolchain pin, the workflow, the scripts, a new folder, a service
#                                             that is not in the list
#   no path                                   none
#
# Everything is selected, whatever is on standard input, when the ref is `refs/heads/main`, when the event is not `push`,
# when the ref is not a branch (it does not start with `refs/heads/` and a name), and with `--no-diff`.
#
# Standard output, exactly seven lines, each ended by a newline, so the step can append them to the job's output file:
#   ia-ms=<true|false>
#   ic-ms=<true|false>
#   icb-ms=<true|false>
#   id-ms=<true|false>
#   ii-ms=<true|false>
#   conformance=<true|false>
#   selection=<names>   the names whose line says true, in the order above, separated by single spaces; or the word `none`
# A path is never printed. Nothing is printed on standard output when the arguments are wrong.
#
# Exit status:
#   0  the plan was printed
#   2  wrong use, a message on standard error and nothing on standard output: fewer than two or more than three arguments,
#      an empty event, an empty ref, or a third argument that is not exactly `--no-diff`
# Nothing else makes it fail: any list of paths gives a plan.
#
# Needs bash 3.2 or later (no associative arrays, no mapfile) and no other program. Tested in the source repository, under
# bash 3.2 and bash 5 (plain files on standard input; no repository, no network).

set -euo pipefail

usage() {
  echo "usage: plan-mirror-ci.sh <event> <ref> [--no-diff]" >&2
  exit 2
}

if [ "$#" -lt 2 ] || [ "$#" -gt 3 ]; then
  usage
fi
event="$1"
ref="$2"
if [ -z "$event" ] || [ -z "$ref" ]; then
  usage
fi
read_paths=true
if [ "$#" -eq 3 ]; then
  if [ "$3" != "--no-diff" ]; then
    usage
  fi
  read_paths=false
fi

ia_ms=false
ic_ms=false
icb_ms=false
id_ms=false
ii_ms=false
conformance=false

select_everything() {
  ia_ms=true
  ic_ms=true
  icb_ms=true
  id_ms=true
  ii_ms=true
  conformance=true
}

# The cases in which the list of paths cannot narrow the plan, so it is not read at all.
if [ "$read_paths" = "false" ] || [ "$event" != "push" ] || [ "$ref" = "refs/heads/main" ]; then
  select_everything
  read_paths=false
else
  case "$ref" in
    refs/heads/?*) ;;
    *)
      select_everything
      read_paths=false
      ;;
  esac
fi

# One pass over the NUL-separated paths with the shell's own read and case, so a long list costs no process per path. The
# path is only ever the subject of a case, never a pattern, so a glob character in it stays a character.
if [ "$read_paths" = "true" ]; then
  while IFS= read -r -d '' path || [ -n "$path" ]; do
    case "$path" in
      codebases/ia-ms/*) ia_ms=true ;;
      codebases/ic-ms/*) ic_ms=true ;;
      codebases/icb-ms/*) icb_ms=true ;;
      codebases/id-ms/*) id_ms=true ;;
      codebases/ii-ms/*) ii_ms=true ;;
      sdd/validation/fixtures/id-ms-chart/*) ic_ms=true ;;
      contracts/*)
        ii_ms=true
        conformance=true
        ;;
      *) select_everything ;;
    esac
  done
fi

selection=""
add_to_selection() {
  if [ "$2" = "true" ]; then
    selection="${selection:+${selection} }$1"
  fi
}
add_to_selection ia-ms "$ia_ms"
add_to_selection ic-ms "$ic_ms"
add_to_selection icb-ms "$icb_ms"
add_to_selection id-ms "$id_ms"
add_to_selection ii-ms "$ii_ms"
add_to_selection conformance "$conformance"

printf 'ia-ms=%s\nic-ms=%s\nicb-ms=%s\nid-ms=%s\nii-ms=%s\nconformance=%s\nselection=%s\n' \
  "$ia_ms" "$ic_ms" "$icb_ms" "$id_ms" "$ii_ms" "$conformance" "${selection:-none}"
