#!/bin/bash
# ko.sh <base pb> <tag prefix> <jit mode> <replay env (space-separated VAR=value, or "-")> <edits;edits;...>: for each
# ';'-separated edit list (pbedit.py arguments, space-separated; "base" = no edit) an edited copy, one replay
# (exp.sh), the copy deleted. Results /tmp/cj/exp/<prefix>-<n>.{json,log}. Run under heavy.sh.
set -u
base="$1"; prefix="$2"; mode="$3"; renv="$4"; lists="$5"
[ "$renv" = "-" ] && renv=""
IFS=';' read -ra sets <<< "$lists"
n=0
for s in "${sets[@]}"; do
    n=$((n + 1))
    tmp=/tmp/cj/pb/ko-$$.pb
    if [ "$s" = "base" ]; then
        cp "$base" "$tmp"
    else
        # shellcheck disable=SC2086
        python3 /tmp/cj/pbedit.py "$base" "$tmp" $s > "/tmp/cj/exp/$prefix-$n.edit" 2>&1
    fi
    echo "$s" >> "/tmp/cj/exp/$prefix-$n.edit"
    # shellcheck disable=SC2086
    /tmp/cj/exp.sh "$tmp" "$prefix-$n" "$mode" $renv
    rm -f "$tmp"
done
