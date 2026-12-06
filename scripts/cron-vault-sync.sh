#!/usr/bin/env bash
set -euo pipefail

vault="${1:?Usage: cron-vault-sync.sh /absolute/path/to/vault}"
cd -- "$vault"
[[ "$(git rev-parse --show-toplevel)" == "$(pwd -P)" ]]
[[ "$(git branch --show-current)" == master ]] || {
  printf 'Vault sync requires the master branch.\n' >&2
  exit 1
}

git_dir="$(git rev-parse --absolute-git-dir)"
exec 9>"$git_dir/iris-cron-sync.lock"
flock -w 30 9

changes="$(git status --porcelain)"
if [[ -n "$changes" ]]; then
  git add -A
  git commit --quiet -m "auto: vault sync $(date +'%Y-%m-%d %H:%M')"
fi

ahead="$(git rev-list --count refs/remotes/origin/master..refs/heads/master)"
if [[ "$ahead" == 0 ]]; then
  printf 'Vault: изменений для отправки нет.\n'
else
  git push --quiet origin refs/heads/master:refs/heads/master
  printf 'Vault: отправлено коммитов — %s.\n' "$ahead"
fi
