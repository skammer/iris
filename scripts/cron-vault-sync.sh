#!/usr/bin/env bash
# One writer per directory. Never reset, force-push or include unrelated edits.
set -euo pipefail
export GIT_TERMINAL_PROMPT=0 GIT_EDITOR=false
vault=${1:?missing vault}
owner=${2:?missing writer}
[[ $owner == agent || $owner == miniagent ]]
cd -- "$vault"
[[ $(git rev-parse --show-toplevel) == "$(pwd -P)" ]]
[[ $(git branch --show-current) == master ]]
[[ -d $owner/daily && ! -L $owner && ! -L $owner/daily ]]
gitdir=$(git rev-parse --absolute-git-dir)
exec 9>"$gitdir/iris-cron-sync.lock"
flock -w 30 9
# daily.py holds this same lock while writing and renaming its draft.
exec 8<"$owner/daily"
flock -w 30 8
for state in rebase-merge rebase-apply MERGE_HEAD CHERRY_PICK_HEAD REVERT_HEAD; do
  [[ ! -e $gitdir/$state ]] || { echo "Unfinished Git operation: $state" >&2; exit 1; }
done
git diff --cached --quiet || { echo 'Index already staged, refusing automatic commit.' >&2; exit 1; }
scope=":(glob)$owner/**/*.md"
changes=$(git status --porcelain --untracked-files=all -- "$scope")
if [[ -n $changes ]]; then
  git add -A -- "$scope"
  git commit --quiet --only -m "Sync $owner notes $(date -u +%FT%TZ)" -- "$scope"
fi
git diff --quiet || { echo 'Tracked edits outside sync scope.' >&2; exit 1; }
for attempt in 1 2 3; do
  git fetch --quiet origin refs/heads/master:refs/remotes/origin/master
  base=$(git merge-base HEAD origin/master)
  # Check every outgoing commit, including commits left over after an interrupted push.
  revisions=$(git rev-list "$base"..HEAD)
  for rev in $revisions; do
    git diff --quiet "$rev^" "$rev" -- . ":(exclude,glob)$owner/**/*.md" ||
      { echo "Outgoing commit outside $owner: $rev" >&2; exit 1; }
  done
  if ! git rebase --quiet --no-autostash origin/master; then
    if [[ -d $gitdir/rebase-merge || -d $gitdir/rebase-apply ]]; then
      git rebase --abort
    fi
    echo 'Could not rebase. Review both histories manually.' >&2
    exit 1
  fi
  head=$(git rev-parse HEAD)
  if [[ $head != "$(git rev-parse origin/master)" ]]; then
    git push --quiet origin HEAD:refs/heads/master || { sleep "$attempt"; continue; }
  fi
  remote=$(git ls-remote --exit-code origin refs/heads/master)
  if [[ ${remote%%[[:space:]]*} == "$head" ]]; then
    echo "$owner master verified: $head"
    exit 0
  fi
done
echo 'Remote master not confirmed after three attempts.' >&2
exit 1
