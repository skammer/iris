#!/usr/bin/env bash
# Linux, local bare remote only. Keep the fixture on failure for diagnosis.
set -euo pipefail
sync=$(realpath "$1")
tmp=$(mktemp -d)
echo "Fixture: $tmp"
cd "$tmp"
export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_NOSYSTEM=1
export GIT_AUTHOR_NAME=Test GIT_AUTHOR_EMAIL=test@example.org GIT_COMMITTER_NAME=Test GIT_COMMITTER_EMAIL=test@example.org
git init -q --bare -b master remote
git init -q -b master a
mkdir -p a/{agent,miniagent}/daily
touch a/{agent,miniagent}/daily/seed.md
git -C a add .
git -C a commit -qm seed
git -C a remote add origin "$tmp/remote"
git -C a push -qu origin master
git clone -q remote b
echo one >a/agent/daily/new.md
echo two >b/miniagent/daily/new.md
echo private >a/secret.txt
echo skip >a/miniagent/daily/untracked.md
bash "$sync" a agent &
pid=$!
bash "$sync" b miniagent
wait "$pid"
bash "$sync" a agent
bash "$sync" b miniagent
test "$(git -C a rev-parse HEAD)" = "$(git -C b rev-parse HEAD)"
test "$(cat a/miniagent/daily/new.md)" = two
test "$(cat b/agent/daily/new.md)" = one
test ! -e b/secret.txt
test ! -e b/miniagent/daily/untracked.md
git -C a add secret.txt
if bash "$sync" a agent; then exit 1; fi
git -C a restore --staged secret.txt
echo ours > a/agent/daily/seed.md
echo theirs > b/agent/daily/seed.md
git -C b commit -qam collision
git -C b push -q
if bash "$sync" a agent; then exit 1; fi
test "$(cat a/agent/daily/seed.md)" = ours
test "$(git -C a branch --show-current)" = master
test "$(git -C remote show master:agent/daily/seed.md)" = theirs
echo x > b/foreign
git -C b add foreign
git -C b commit -qm unrelated
if bash "$sync" b miniagent; then exit 1; fi
test "$(git -C remote rev-list --count master)" = 4
echo PASS
